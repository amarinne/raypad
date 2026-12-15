package com.ez.flipperremote.ir.external

import com.ez.flipperremote.ir.IrBurst
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

data class DiscoveredBroadLinkHub(
    val host: String,
    val macHex: String,
    val deviceType: Int,
    val isRm4: Boolean,
) {
    val deviceTypeHex: String
        get() = String.format(Locale.ROOT, "0x%04X", deviceType and 0xFFFF)

    val name: String
        get() = if (isRm4) "BroadLink RM4 ($deviceTypeHex)" else "BroadLink RM ($deviceTypeHex)"
}

/**
 * Local LAN Wi-Fi IR hub transmitter supporting:
 * - BroadLink RM4 Mini / RM4 Pro / RM Mini 3 (local UDP port 80, AES-128-CBC, zero cloud)
 * - Tasmota (`GET /cm?cmnd=IRSend%20<frequency>,<timings...>`)
 * - ESPHome (`POST /esphome/ir_tx` or full URL with JSON `{"frequency":..., "raw":[...]}`)
 */
class WifiIrHubTransmitter internal constructor(
    private val udpExchange: suspend (host: String, packet: ByteArray, timeoutMs: Int) -> ByteArray,
) {
    constructor() : this(::defaultSendUdpAndAwaitReply)

    private val broadLinkCounter = AtomicInteger(1)
    private val sessionMutex = Mutex()

    @Volatile
    private var cachedSession: BroadLinkSession? = null

    private data class BroadLinkSession(
        val host: String,
        val macKey: String,
        val macBytes: ByteArray,
        val deviceType: Int,
        val deviceId: ByteArray,
        val sessionKey: ByteArray,
    )

    fun invalidateSession() {
        cachedSession = null
    }

    suspend fun discoverBroadLink(timeoutMs: Int = 1_500): Result<List<DiscoveredBroadLinkHub>> =
        withContext(Dispatchers.IO) {
            try {
                val boundedTimeoutMs = timeoutMs.coerceIn(400, 4_000)
                val found = LinkedHashMap<String, DiscoveredBroadLinkHub>()
                DatagramSocket().use { socket ->
                    val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) runCatching { socket.close() }
                    }
                    try {
                        socket.broadcast = true
                        val localAddr = resolveLocalIpv4Address()
                        val localPort = socket.localPort
                        val probe = BroadLinkProtocol.buildDiscoveryPacket(
                            localIp4 = if (localAddr.size == 4) localAddr else byteArrayOf(0, 0, 0, 0),
                            localPort = localPort,
                        )
                        val target = InetAddress.getByName("255.255.255.255")
                        socket.send(DatagramPacket(probe, probe.size, target, BroadLinkProtocol.UDP_PORT))

                        val rxBuf = ByteArray(1024)
                        val deadline = System.currentTimeMillis() + boundedTimeoutMs
                        while (isActive) {
                            val remaining = deadline - System.currentTimeMillis()
                            if (remaining <= 0L) break
                            socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                            val packet = DatagramPacket(rxBuf, rxBuf.size)
                            try {
                                socket.receive(packet)
                                val parsed = BroadLinkProtocol.parseDiscoveryResponse(
                                    packet.address.hostAddress ?: continue,
                                    rxBuf,
                                    packet.length,
                                ) ?: continue
                                found[parsed.host] = parsed
                            } catch (_: java.net.SocketTimeoutException) {
                                break
                            } catch (e: SocketException) {
                                if (!isActive) throw CancellationException("BroadLink discovery cancelled", e)
                                throw e
                            }
                        }
                    } finally {
                        cancelHandle?.dispose()
                    }
                }
                Result.success(found.values.toList())
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    suspend fun transmit(config: WifiHubConfig, burst: IrBurst): Result<Unit> = withContext(Dispatchers.IO) {
        val host = config.host.trim()
        if (host.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Wi-Fi hub IP not set"))
        }
        when (config.type) {
            WifiHubType.BROADLINK -> transmitBroadLink(config, burst)
            WifiHubType.TASMOTA -> transmitTasmota(host, burst)
            WifiHubType.ESPHOME -> transmitEspHome(host, burst)
        }
    }

    private suspend fun transmitBroadLink(config: WifiHubConfig, burst: IrBurst): Result<Unit> =
        sessionMutex.withLock {
            val host = extractBroadLinkHost(config.host)
            try {
                if (host.isEmpty()) {
                    return@withLock Result.failure(IllegalArgumentException("Wi-Fi hub IP not set"))
                }
                val macBytes = BroadLinkProtocol.parseMacHex(config.macHex)
                    ?: return@withLock Result.failure(IllegalArgumentException("BroadLink MAC address required"))
                val macKey = formatMacKey(macBytes)
                val devType = config.deviceTypeHex.removePrefix("0x").removePrefix("0X").toIntOrNull(16)
                    ?: BroadLinkProtocol.DEFAULT_RM4_DEVICE_TYPE

                val existing = cachedSession?.takeIf {
                    it.host == host && it.macKey == macKey && it.deviceType == devType
                }
                val reusedCachedSession = existing != null
                var session = existing
                    ?: authenticateBroadLink(host, macKey, macBytes, devType).also { cachedSession = it }

                val irPayload = BroadLinkProtocol.encodeIrData(burst.patternUs)
                val innerPayload = BroadLinkProtocol.wrapSendCommand(
                    irData = irPayload,
                    isRm4 = BroadLinkProtocol.isRm4DeviceType(session.deviceType),
                )

                var reply = sendBroadLinkData(host, session, innerPayload)
                var errCode = BroadLinkProtocol.parseReplyErrorCode(reply)
                if (errCode != 0) {
                    cachedSession = null
                    if (reusedCachedSession) {
                        session = authenticateBroadLink(host, macKey, macBytes, devType).also { cachedSession = it }
                        reply = sendBroadLinkData(host, session, innerPayload)
                        errCode = BroadLinkProtocol.parseReplyErrorCode(reply)
                    }
                }
                if (errCode == null) {
                    cachedSession = null
                    error("BroadLink reply truncated (${reply.size} bytes) from $host")
                }
                if (errCode != 0) {
                    cachedSession = null
                    error(String.format(Locale.ROOT, "BroadLink command error 0x%04X from %s", errCode, host))
                }
                Result.success(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // Clear cached session key so the next tap re-authenticates cleanly.
                cachedSession = null
                Result.failure(wrapNetworkError("BroadLink", host, t))
            }
        }

    private suspend fun sendBroadLinkData(host: String, session: BroadLinkSession, innerPayload: ByteArray): ByteArray {
        val packet = BroadLinkProtocol.buildCommandPacket(
            command = BroadLinkProtocol.CMD_DATA,
            deviceType = session.deviceType,
            packetCount = broadLinkCounter.getAndIncrement() and 0xFFFF,
            macBytes = session.macBytes,
            deviceId = session.deviceId,
            key = session.sessionKey,
            plainPayload = innerPayload,
        )
        return udpExchange(host, packet, 1_500)
    }

    private suspend fun authenticateBroadLink(
        host: String,
        macKey: String,
        macBytes: ByteArray,
        deviceType: Int,
    ): BroadLinkSession {
        val authPayload = BroadLinkProtocol.buildAuthPayload()
        val authPacket = BroadLinkProtocol.buildCommandPacket(
            command = BroadLinkProtocol.CMD_AUTH,
            deviceType = deviceType,
            packetCount = broadLinkCounter.getAndIncrement() and 0xFFFF,
            macBytes = macBytes,
            deviceId = ByteArray(4),
            key = BroadLinkProtocol.INITIAL_AES_KEY,
            plainPayload = authPayload,
        )
        val reply = udpExchange(host, authPacket, 2_000)
        val (deviceId, sessionKey) = BroadLinkProtocol.parseAuthResponse(reply)
            ?: error("BroadLink auth failed (check local lock / IP $host)")
        return BroadLinkSession(
            host = host,
            macKey = macKey,
            macBytes = macBytes,
            deviceType = deviceType,
            deviceId = deviceId,
            sessionKey = sessionKey,
        )
    }

    private suspend fun transmitTasmota(host: String, burst: IrBurst): Result<Unit> {
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        return try {
            val url = URL(buildTasmotaRawUrl(host, burst))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
            }
            cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { conn.disconnect() }
            }
            try {
                val code = conn.responseCode
                val body = readAndCloseResponse(conn, code in 200..299)
                if (code !in 200..299) {
                    error("Tasmota HTTP $code from $host")
                }
                val tasmotaErr = parseTasmotaError(body)
                if (tasmotaErr != null) {
                    error("Tasmota error from $host: $tasmotaErr")
                }
                Result.success(Unit)
            } finally {
                cancelHandle?.dispose()
                conn.disconnect()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!coroutineContext.isActive) throw CancellationException("Tasmota transmit cancelled", t)
            Result.failure(wrapNetworkError("Tasmota", host, t))
        }
    }

    private suspend fun transmitEspHome(host: String, burst: IrBurst): Result<Unit> {
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        return try {
            val url = URL(buildEspHomeUrl(host))
            val body = buildEspHomeJsonBody(burst).toByteArray(StandardCharsets.UTF_8)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                instanceFollowRedirects = false
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(body.size)
            }
            cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { conn.disconnect() }
            }
            try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                readAndCloseResponse(conn, code in 200..299)
                if (code !in 200..299) {
                    error("ESPHome HTTP $code from $host")
                }
                Result.success(Unit)
            } finally {
                cancelHandle?.dispose()
                conn.disconnect()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!coroutineContext.isActive) throw CancellationException("ESPHome transmit cancelled", t)
            Result.failure(wrapNetworkError("ESPHome", host, t))
        }
    }

    private fun readAndCloseResponse(conn: HttpURLConnection, success: Boolean): String {
        val stream = if (success) {
            runCatching { conn.inputStream }.getOrNull()
        } else {
            conn.errorStream ?: runCatching { conn.inputStream }.getOrNull()
        } ?: return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(2048)
            var total = 0
            while (total < MAX_HTTP_RESPONSE_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_HTTP_RESPONSE_BYTES - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(StandardCharsets.UTF_8.name())
        }
    }

    companion object {
        private const val HTTP_TIMEOUT_MS = 2_500
        private const val MAX_HTTP_RESPONSE_BYTES = 64 * 1024
        private val TASMOTA_ERROR_REGEX = Regex(
            pattern = """"Command"\s*:\s*"(Error|Unknown)"|"IRSend"\s*:\s*"(Error|Invalid[^"]*)"|"Error"\s*:\s*("([^"]*)"|[^,}\]]+)""",
            option = RegexOption.IGNORE_CASE,
        )
        private val TASMOTA_IRSEND_VALUE_REGEX = Regex(
            pattern = """"IRSend"\s*:\s*"([^"]*)"""",
            option = RegexOption.IGNORE_CASE,
        )

        private suspend fun defaultSendUdpAndAwaitReply(host: String, packet: ByteArray, timeoutMs: Int): ByteArray {
            DatagramSocket().use { socket ->
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { socket.close() }
                }
                try {
                    socket.soTimeout = timeoutMs
                    val addr = InetAddress.getByName(host)
                    socket.send(DatagramPacket(packet, packet.size, addr, BroadLinkProtocol.UDP_PORT))
                    val rx = ByteArray(1024)
                    val resp = DatagramPacket(rx, rx.size)
                    socket.receive(resp)
                    return rx.copyOf(resp.length)
                } catch (e: SocketException) {
                    if (!coroutineContext.isActive) throw CancellationException("BroadLink UDP cancelled", e)
                    throw e
                } finally {
                    cancelHandle?.dispose()
                }
            }
        }

        private fun wrapNetworkError(hubLabel: String, host: String, err: Throwable): Throwable {
            if (err is IllegalStateException || err is IllegalArgumentException) return err
            val causeText = when (err) {
                is java.net.SocketTimeoutException -> "timed out"
                is java.net.UnknownHostException -> "host not found"
                is java.net.ConnectException -> "connection refused"
                else -> err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
            }
            return IllegalStateException("$hubLabel unreachable at $host: $causeText", err)
        }

        internal fun extractBroadLinkHost(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val withScheme = if (trimmed.contains("://")) trimmed else "http://${bracketBareIpv6(trimmed)}"
            val parsedHost = runCatching { URI(withScheme).host }.getOrNull()
            return parsedHost?.removePrefix("[")?.removeSuffix("]") ?: trimmed
        }

        private fun formatMacKey(macBytes: ByteArray): String =
            macBytes.joinToString(":") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }

        internal fun resolveLocalIpv4Address(): ByteArray {
            val candidates = ArrayList<InetAddress>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val active = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
                    if (!active) continue
                    val addrs = runCatching { iface.inetAddresses }.getOrNull() ?: continue
                    while (addrs.hasMoreElements()) {
                        candidates.add(addrs.nextElement())
                    }
                }
            }
            return selectLocalIpv4Address(candidates)
        }

        internal fun selectLocalIpv4Address(candidates: Iterable<InetAddress>): ByteArray {
            var fallback: Inet4Address? = null
            for (addr in candidates) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                if (addr.isSiteLocalAddress) return addr.address
                if (fallback == null && !addr.isLinkLocalAddress) {
                    fallback = addr
                }
            }
            return fallback?.address ?: byteArrayOf(0, 0, 0, 0)
        }

        internal fun parseTasmotaError(body: String): String? {
            if (body.isBlank()) return null
            TASMOTA_ERROR_REGEX.find(body)?.let { match ->
                val detail = listOf(4, 2, 1)
                    .mapNotNull { idx -> match.groups[idx]?.value?.trim()?.takeIf { it.isNotEmpty() } }
                    .firstOrNull()
                return detail ?: match.value.trim()
            }
            val irSendVal = TASMOTA_IRSEND_VALUE_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()
            if (irSendVal != null && !irSendVal.equals("Done", ignoreCase = true)) {
                return irSendVal
            }
            return null
        }

        fun buildTasmotaRawUrl(host: String, burst: IrBurst): String {
            val base = normalizeHttpBase(host).removeSuffix("/cm")
            // Tasmota IRSend raw format: IRSend <frequency>,<mark1>,<space1>,<mark2>,...
            val freq = burst.frequencyHz.coerceAtLeast(0)
            val rawArgs = burst.patternUs.joinToString(",") { it.coerceAtLeast(1).toString() }
            val cmd = URLEncoder.encode("IRSend $freq,$rawArgs", "UTF-8")
            return "$base/cm?cmnd=$cmd"
        }

        fun buildEspHomeUrl(host: String): String {
            val base = normalizeHttpBase(host)
            val path = runCatching { URI(base).path }.getOrNull().orEmpty()
            return if (path.isEmpty() || path == "/") "$base/esphome/ir_tx" else base
        }

        fun buildEspHomeJsonBody(burst: IrBurst): String {
            // Alternating signed timings (+mark, -space) + frequency for ESPHome raw transmitter endpoint.
            val signed = burst.patternUs.mapIndexed { idx, us ->
                val v = us.coerceAtLeast(1)
                if ((idx and 1) == 0) v else -v
            }.joinToString(",")
            return """{"frequency":${burst.frequencyHz},"raw":[$signed]}"""
        }

        private fun bracketBareIpv6(authorityOrHost: String): String {
            if (authorityOrHost.startsWith("[")) return authorityOrHost
            val slashIdx = authorityOrHost.indexOf('/')
            val hostPart = if (slashIdx >= 0) authorityOrHost.substring(0, slashIdx) else authorityOrHost
            val pathPart = if (slashIdx >= 0) authorityOrHost.substring(slashIdx) else ""
            return if (hostPart.count { it == ':' } >= 2) {
                "[$hostPart]$pathPart"
            } else {
                authorityOrHost
            }
        }

        private fun normalizeHttpBase(host: String): String {
            val trimmed = host.trim().trimEnd('/')
            return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                val schemeEnd = trimmed.indexOf("://") + 3
                trimmed.substring(0, schemeEnd) + bracketBareIpv6(trimmed.substring(schemeEnd))
            } else {
                "http://${bracketBareIpv6(trimmed)}"
            }
        }
    }
}

/**
 * BroadLink RM4 / RM3 local UDP protocol encoder & crypto helper.
 */
object BroadLinkProtocol {
    const val UDP_PORT = 80
    const val CMD_AUTH = 0x0065
    const val CMD_DATA = 0x006A
    const val DEFAULT_RM4_DEVICE_TYPE = 0x51DA
    private const val HEADER_LEN = 56
    private const val CHECKSUM_INIT = 0xBEAF
    private const val TICK_NUMERATOR = 269.0
    private const val TICK_DENOMINATOR = 8192.0

    val INITIAL_AES_KEY: ByteArray = hexToBytes("097628343fe99e23765c1513accf8b02")
    val AES_IV: ByteArray = hexToBytes("562e17996d093d28ddb3ba695a2e6f58")

    private val RM4_DEVICE_TYPES = setOf(
        0x51DA, 0x5F36, 0x6026, 0x6070, 0x610E, 0x610F,
        0x62BC, 0x62BE, 0x6364, 0x648D, 0x649B, 0x6539, 0x653A,
        0x520B, 0x520C, 0x520D, 0x5211, 0x5212, 0x5213, 0x5216, 0x521C,
    )

    fun isRm4DeviceType(deviceType: Int): Boolean =
        deviceType in RM4_DEVICE_TYPES || (deviceType and 0xFF00) in setOf(0x5100, 0x5200, 0x5F00, 0x6000, 0x6100, 0x6200, 0x6300, 0x6400, 0x6500)

    fun checksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var sum = CHECKSUM_INIT
        for (i in offset until offset + length) {
            sum = (sum + (data[i].toInt() and 0xFF)) and 0xFFFF
        }
        return sum
    }

    /**
     * Converts alternating mark/space microsecond durations to BroadLink IR payload:
     * `[0x26, repeat=0x00, lenLo, lenHi, <ticks...>, 0x0D, 0x05]`.
     */
    fun encodeIrData(patternUs: IntArray, repeatCount: Int = 0): ByteArray {
        val ticks = ByteArrayOutputStream(patternUs.size * 2 + 2)
        for (rawUs in patternUs) {
            val units = (rawUs.coerceAtLeast(30) * TICK_NUMERATOR / TICK_DENOMINATOR)
                .roundToInt()
                .coerceIn(1, 0xFFFF)
            if (units <= 0xFF) {
                ticks.write(units)
            } else {
                ticks.write(0x00)
                ticks.write((units ushr 8) and 0xFF)
                ticks.write(units and 0xFF)
            }
        }
        ticks.write(0x0D)
        ticks.write(0x05)
        val body = ticks.toByteArray()
        val out = ByteArray(4 + body.size)
        out[0] = 0x26
        out[1] = (repeatCount and 0xFF).toByte()
        out[2] = (body.size and 0xFF).toByte()
        out[3] = ((body.size ushr 8) and 0xFF).toByte()
        body.copyInto(out, destinationOffset = 4)
        return out
    }

    /** Wraps BroadLink IR data into the inner `0x02` send command (with RM4 2-byte length header when RM4). */
    fun wrapSendCommand(irData: ByteArray, isRm4: Boolean): ByteArray {
        val innerLen = 4 + irData.size
        return if (isRm4) {
            val out = ByteArray(2 + innerLen)
            out[0] = (innerLen and 0xFF).toByte()
            out[1] = ((innerLen ushr 8) and 0xFF).toByte()
            out[2] = 0x02
            irData.copyInto(out, destinationOffset = 6)
            out
        } else {
            val out = ByteArray(innerLen)
            out[0] = 0x02
            irData.copyInto(out, destinationOffset = 4)
            out
        }
    }

    fun buildAuthPayload(): ByteArray {
        val payload = ByteArray(0x50)
        // Standard 15-byte client ID + name
        for (i in 0x04 until 0x13) payload[i] = 0x31
        payload[0x1E] = 0x01
        payload[0x2D] = 0x01
        val name = "RayPad".toByteArray(StandardCharsets.US_ASCII)
        name.copyInto(payload, destinationOffset = 0x30)
        return payload
    }

    fun buildDiscoveryPacket(localIp4: ByteArray, localPort: Int): ByteArray {
        val pkt = ByteArray(0x30)
        // Local IP (little-endian) at 0x18..0x1B, local port (LE) at 0x1C..0x1D, cmd 0x06 at 0x26
        pkt[0x18] = localIp4[3]
        pkt[0x19] = localIp4[2]
        pkt[0x1A] = localIp4[1]
        pkt[0x1B] = localIp4[0]
        pkt[0x1C] = (localPort and 0xFF).toByte()
        pkt[0x1D] = ((localPort ushr 8) and 0xFF).toByte()
        pkt[0x26] = 0x06
        val csum = checksum(pkt)
        pkt[0x20] = (csum and 0xFF).toByte()
        pkt[0x21] = ((csum ushr 8) and 0xFF).toByte()
        return pkt
    }

    fun parseDiscoveryResponse(host: String, data: ByteArray, length: Int): DiscoveredBroadLinkHub? {
        if (length < 0x40) return null
        if ((data[0x26].toInt() and 0xFF) != 0x07) return null
        val devType = (data[0x34].toInt() and 0xFF) or ((data[0x35].toInt() and 0xFF) shl 8)
        // MAC bytes in discovery reply are reversed at 0x3A..0x3F
        val mac = (0..5).map { idx -> data[0x3F - idx].toInt() and 0xFF }
        val macHex = mac.joinToString(":") { String.format(Locale.ROOT, "%02X", it) }
        return DiscoveredBroadLinkHub(
            host = host,
            macHex = macHex,
            deviceType = devType,
            isRm4 = isRm4DeviceType(devType),
        )
    }

    fun buildCommandPacket(
        command: Int,
        deviceType: Int,
        packetCount: Int,
        macBytes: ByteArray,
        deviceId: ByteArray,
        key: ByteArray,
        plainPayload: ByteArray,
    ): ByteArray {
        val paddedLen = ((plainPayload.size + 15) / 16) * 16
        val padded = plainPayload.copyOf(paddedLen.coerceAtLeast(16))
        val payloadCsum = checksum(padded)
        val encrypted = aesCbc(padded, key, encrypt = true)

        val packet = ByteArray(HEADER_LEN + encrypted.size)
        // Magic bytes 0x00..0x07
        val magic = byteArrayOf(0x5A, 0xA5.toByte(), 0xAA.toByte(), 0x55, 0x5A, 0xA5.toByte(), 0xAA.toByte(), 0x55)
        magic.copyInto(packet, destinationOffset = 0)
        // Device type at 0x24..0x25, command at 0x26..0x27, packet counter at 0x28..0x29
        packet[0x24] = (deviceType and 0xFF).toByte()
        packet[0x25] = ((deviceType ushr 8) and 0xFF).toByte()
        packet[0x26] = (command and 0xFF).toByte()
        packet[0x27] = ((command ushr 8) and 0xFF).toByte()
        packet[0x28] = (packetCount and 0xFF).toByte()
        packet[0x29] = ((packetCount ushr 8) and 0xFF).toByte()
        // Reversed MAC at 0x2A..0x2F
        if (macBytes.size >= 6) {
            for (i in 0..5) packet[0x2A + i] = macBytes[5 - i]
        }
        // Device ID at 0x30..0x33
        deviceId.copyInto(packet, destinationOffset = 0x30, endIndex = minOf(4, deviceId.size))
        // Unencrypted payload checksum at 0x34..0x35
        packet[0x34] = (payloadCsum and 0xFF).toByte()
        packet[0x35] = ((payloadCsum ushr 8) and 0xFF).toByte()
        // Encrypted payload at 0x38+
        encrypted.copyInto(packet, destinationOffset = HEADER_LEN)
        // Full packet checksum at 0x20..0x21
        val fullCsum = checksum(packet)
        packet[0x20] = (fullCsum and 0xFF).toByte()
        packet[0x21] = ((fullCsum ushr 8) and 0xFF).toByte()
        return packet
    }

    fun parseReplyErrorCode(reply: ByteArray): Int? {
        if (reply.size < 0x24) return null
        return (reply[0x22].toInt() and 0xFF) or ((reply[0x23].toInt() and 0xFF) shl 8)
    }

    fun parseAuthResponse(response: ByteArray): Pair<ByteArray, ByteArray>? {
        if (response.size < HEADER_LEN + 32) return null
        val err = parseReplyErrorCode(response) ?: return null
        if (err != 0) return null
        val encLen = ((response.size - HEADER_LEN) / 16) * 16
        if (encLen < 32) return null
        val plain = aesCbc(response.copyOfRange(HEADER_LEN, HEADER_LEN + encLen), INITIAL_AES_KEY, encrypt = false)
        val deviceId = plain.copyOfRange(0x00, 0x04)
        val sessionKey = plain.copyOfRange(0x04, 0x14)
        return deviceId to sessionKey
    }

    fun aesCbc(data: ByteArray, key: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val mode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(AES_IV))
        return cipher.doFinal(data)
    }

    fun parseMacHex(raw: String): ByteArray? {
        val tokens = Regex("[0-9A-Fa-f]{2}").findAll(raw).map { it.value.toInt(16).toByte() }.toList()
        return if (tokens.size == 6) tokens.toByteArray() else null
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
