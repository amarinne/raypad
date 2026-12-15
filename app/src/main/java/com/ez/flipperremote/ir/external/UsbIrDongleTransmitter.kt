package com.ez.flipperremote.ir.external

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.ez.flipperremote.ir.IrBurst
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

enum class UsbIrDongleKind(val label: String) {
    ELKSMART("ElkSmart"),
    TIQIAA("Tiqiaa"),
}

data class DetectedUsbIrDongle(
    val device: UsbDevice,
    val kind: UsbIrDongleKind,
    val displayName: String,
)

/**
 * USB-C OTG bulk transmitter for ElkSmart/Ocrustar (`045C:*`) and Tiqiaa/ZaZaRemote
 * (`10C4:8468` / `045E:8468`) infrared blasters. No root required.
 */
class UsbIrDongleTransmitter(context: Context) {
    private val appContext = context.applicationContext
    private val packetCounter = AtomicInteger(1)
    private val usbManager: UsbManager?
        get() = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun findDongle(): DetectedUsbIrDongle? {
        val manager = usbManager ?: return null
        for (dev in manager.deviceList.values) {
            val kind = classifyDevice(dev.vendorId, dev.productId) ?: continue
            val name = dev.productName?.takeIf { it.isNotBlank() } ?: "${kind.label} USB-C IR"
            return DetectedUsbIrDongle(dev, kind, name)
        }
        return null
    }

    fun hasPermission(dongle: DetectedUsbIrDongle? = findDongle()): Boolean {
        val dev = dongle?.device ?: return false
        return usbManager?.hasPermission(dev) == true
    }

    suspend fun transmit(burst: IrBurst): Result<Unit> = withContext(Dispatchers.IO) {
        val manager = usbManager
            ?: return@withContext Result.failure(IllegalStateException("Android USB Host unavailable"))
        val dongle = findDongle()
            ?: return@withContext Result.failure(IllegalStateException("No supported USB-C IR dongle detected"))
        if (!manager.hasPermission(dongle.device)) {
            return@withContext Result.failure(IllegalStateException("USB permission required for ${dongle.displayName}"))
        }

        val (iface, outEp, inEp) = findBulkEndpoints(dongle.device)
            ?: return@withContext Result.failure(IllegalStateException("USB-C IR bulk endpoint not found"))

        val (initReport, frames) = runCatching {
            when (dongle.kind) {
                UsbIrDongleKind.ELKSMART ->
                    null to ElkSmartIrCodec.encodeFrames(burst.frequencyHz, burst.patternUs)
                UsbIrDongleKind.TIQIAA ->
                    TiqiaaIrCodec.buildSessionReports(
                        frequencyHz = burst.frequencyHz,
                        patternUs = burst.patternUs,
                        allocatePacketId = { ((packetCounter.getAndIncrement() and 0x7FFFFFFF) % 0x7F) + 1 },
                    )
            }
        }.getOrElse { err ->
            return@withContext Result.failure(err)
        }

        val conn = manager.openDevice(dongle.device)
            ?: return@withContext Result.failure(IllegalStateException("Could not open ${dongle.displayName}"))
        if (!conn.claimInterface(iface, true)) {
            conn.close()
            return@withContext Result.failure(IllegalStateException("Could not claim ${dongle.displayName} interface"))
        }
        try {
            if (initReport != null) {
                val initSent = conn.bulkTransfer(outEp, initReport, initReport.size, TRANSFER_TIMEOUT_MS)
                if (initSent != initReport.size) {
                    return@withContext Result.failure(
                        IllegalStateException("${dongle.displayName} USB init write failed ($initSent/${initReport.size} bytes)")
                    )
                }
                if (inEp != null) {
                    val ack = ByteArray(64)
                    conn.bulkTransfer(inEp, ack, ack.size, ACK_TIMEOUT_MS)
                }
            }
            for (frame in frames) {
                val sent = conn.bulkTransfer(outEp, frame, frame.size, TRANSFER_TIMEOUT_MS)
                if (sent != frame.size) {
                    return@withContext Result.failure(
                        IllegalStateException("${dongle.displayName} USB write failed ($sent/${frame.size} bytes)")
                    )
                }
            }
            if (inEp != null) {
                val ack = ByteArray(64)
                conn.bulkTransfer(inEp, ack, ack.size, ACK_TIMEOUT_MS)
            }
            Result.success(Unit)
        } finally {
            runCatching { conn.releaseInterface(iface) }
            runCatching { conn.close() }
        }
    }

    private fun findBulkEndpoints(device: UsbDevice): Triple<android.hardware.usb.UsbInterface, UsbEndpoint, UsbEndpoint?>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            var outEp: UsbEndpoint? = null
            var inEp: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK || ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                    if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                    if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                }
            }
            if (outEp != null) return Triple(iface, outEp, inEp)
        }
        return null
    }

    companion object {
        const val ELKSMART_VID = 0x045C
        const val TIQIAA_VID_SILABS = 0x10C4
        const val TIQIAA_VID_ALT = 0x045E
        const val TIQIAA_PID = 0x8468
        private const val TRANSFER_TIMEOUT_MS = 500
        private const val ACK_TIMEOUT_MS = 80

        fun classifyDevice(vendorId: Int, productId: Int): UsbIrDongleKind? = when {
            vendorId == ELKSMART_VID -> UsbIrDongleKind.ELKSMART
            (vendorId == TIQIAA_VID_SILABS || vendorId == TIQIAA_VID_ALT) && productId == TIQIAA_PID ->
                UsbIrDongleKind.TIQIAA
            else -> null
        }
    }
}

/**
 * ElkSmart/Ocrustar (`045C:*`) packet encoder:
 * - `[0xFF, 0xFF, 0xFF, 0xFF]` sync preamble
 * - 3-byte mangled frequency + 2-byte mangled payload length
 * - 16 µs pulse-unit stream (`0xFF` overflow carry = 4080 µs, `0xFF` data escaped as `0xFE`)
 * - 62-byte chunking with trailing 1-byte mangled checksum (`63 B` frames; final partial chunk omits checksum)
 */
object ElkSmartIrCodec {
    private const val CHUNK_DATA_BYTES = 62
    private const val TICK_US = 16
    private const val OVERFLOW_US = 255 * TICK_US
    const val MAX_PAYLOAD_BYTES = 0xFFFF

    fun mangleByte(value: Int): Int {
        var v = value and 0xFF
        var rev = 0
        repeat(8) {
            rev = (rev shl 1) or (v and 1)
            v = v ushr 1
        }
        return rev.inv() and 0xFF
    }

    fun chunkChecksum(chunk: ByteArray, offset: Int, length: Int): Byte {
        var sum = 0
        for (i in offset until offset + length) {
            sum += chunk[i].toInt() and 0xFF
        }
        val folded = (sum and 0xF0) or ((sum ushr 8) and 0x0F)
        return mangleByte(folded).toByte()
    }

    fun encodeTimings(patternUs: IntArray): ByteArray {
        val out = ByteArrayOutputStream(patternUs.size * 2)
        for (rawUs in patternUs) {
            var remaining = rawUs.coerceAtLeast(TICK_US)
            while (remaining >= OVERFLOW_US) {
                out.write(0xFF)
                remaining -= OVERFLOW_US
            }
            val units = ((remaining + TICK_US / 2) / TICK_US).coerceIn(1, 0xFE)
            out.write(units)
        }
        return out.toByteArray()
    }

    fun encodeFrames(frequencyHz: Int, patternUs: IntArray): List<ByteArray> {
        require(patternUs.isNotEmpty()) { "ElkSmart IR pattern is empty" }
        val freq = frequencyHz.coerceIn(15_000, 100_000)
        val timingPayload = encodeTimings(patternUs)
        require(timingPayload.size <= MAX_PAYLOAD_BYTES) {
            "ElkSmart IR payload exceeds maximum $MAX_PAYLOAD_BYTES bytes (${timingPayload.size} bytes)"
        }
        val packet = ByteArrayOutputStream(9 + timingPayload.size)
        repeat(4) { packet.write(0xFF) }
        // Carrier frequency encoded with bit-reversal + inversion (3 bytes, low-to-high scaled)
        val freqEncoded = freq + 0x7FFFF
        packet.write(mangleByte((freqEncoded ushr 8) and 0xFF))
        packet.write(mangleByte((freqEncoded ushr 16) and 0xFF))
        packet.write(mangleByte(freqEncoded and 0xFF))
        val len = timingPayload.size
        packet.write(mangleByte(len and 0xFF))
        packet.write(mangleByte((len ushr 8) and 0xFF))
        packet.write(timingPayload)

        val full = packet.toByteArray()
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < full.size) {
            val remaining = full.size - offset
            if (remaining >= CHUNK_DATA_BYTES) {
                val frame = ByteArray(CHUNK_DATA_BYTES + 1)
                full.copyInto(frame, destinationOffset = 0, startIndex = offset, endIndex = offset + CHUNK_DATA_BYTES)
                frame[CHUNK_DATA_BYTES] = chunkChecksum(full, offset, CHUNK_DATA_BYTES)
                frames.add(frame)
                offset += CHUNK_DATA_BYTES
            } else {
                frames.add(full.copyOfRange(offset, full.size))
                offset = full.size
            }
        }
        return frames
    }
}

/**
 * Tiqiaa/ZaZaRemote (`10C4:8468`) report encoder:
 * - `ST` (`53 54`) + packet ID + `'D'` + carrier frequency byte + 16 µs RLE pulses (`MSB=1` mark, `MSB=0` space, 7-bit ticks) + `EN` (`45 4E`)
 * - Fragmented into <=61-byte USB reports prefixed with `[reportId=0x02, fragmentSize, packetId, fragIndex]`
 */
object TiqiaaIrCodec {
    private const val TICK_US = 16.0
    private const val MAX_TICKS_PER_BYTE = 0x7F
    private const val MAX_FRAGMENT_PAYLOAD = 56
    const val MAX_TOTAL_FRAGMENTS = 255

    private val FREQ_TABLE = intArrayOf(
        38_000, 37_900, 37_917, 36_000, 40_000, 39_700, 35_750, 36_400,
        36_700, 37_000, 37_700, 38_380, 38_400, 38_462, 38_740, 39_200,
        42_000, 43_600, 44_000, 33_000, 33_500, 34_000, 34_500, 35_000,
        40_500, 41_000, 41_500, 42_500, 43_000, 45_000, 56_000,
    )

    fun frequencyIndex(frequencyHz: Int): Int {
        var bestIdx = 0
        var bestDelta = Int.MAX_VALUE
        for (i in FREQ_TABLE.indices) {
            val d = kotlin.math.abs(FREQ_TABLE[i] - frequencyHz)
            if (d < bestDelta) {
                bestDelta = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun encodePulses(patternUs: IntArray): ByteArray {
        val out = ByteArrayOutputStream(patternUs.size * 2)
        for (i in patternUs.indices) {
            val isMark = (i and 1) == 0
            val flag = if (isMark) 0x80 else 0x00
            var ticks = (patternUs[i].coerceAtLeast(16) / TICK_US).roundToInt().coerceAtLeast(1)
            while (ticks > 0) {
                val step = minOf(ticks, MAX_TICKS_PER_BYTE)
                out.write(flag or step)
                ticks -= step
            }
        }
        return out.toByteArray()
    }

    fun buildModeReport(modeChar: Char, packetId: Int): ByteArray {
        val body = byteArrayOf(
            'S'.code.toByte(), 'T'.code.toByte(),
            (packetId and 0xFF).toByte(),
            modeChar.code.toByte(),
            'E'.code.toByte(), 'N'.code.toByte(),
        )
        return wrapFragment(body, packetId = packetId, fragmentIndex = 1, totalFragments = 1)
    }

    internal fun buildSessionReports(
        frequencyHz: Int,
        patternUs: IntArray,
        allocatePacketId: () -> Int,
    ): Pair<ByteArray, List<ByteArray>> {
        val initPacketId = allocatePacketId()
        val dataPacketId = allocatePacketId()
        val initReport = buildModeReport(modeChar = 'S', packetId = initPacketId)
        val dataReports = encodeReports(frequencyHz = frequencyHz, patternUs = patternUs, packetId = dataPacketId)
        return initReport to dataReports
    }

    fun encodeReports(frequencyHz: Int, patternUs: IntArray, packetId: Int = 1): List<ByteArray> {
        require(patternUs.isNotEmpty()) { "Tiqiaa IR pattern is empty" }
        val pulses = encodePulses(patternUs)
        val cmd = ByteArrayOutputStream(7 + pulses.size)
        cmd.write('S'.code)
        cmd.write('T'.code)
        cmd.write(packetId and 0xFF)
        cmd.write('D'.code)
        cmd.write(frequencyIndex(frequencyHz) and 0xFF)
        cmd.write(pulses)
        cmd.write('E'.code)
        cmd.write('N'.code)

        val full = cmd.toByteArray()
        val total = ((full.size + MAX_FRAGMENT_PAYLOAD - 1) / MAX_FRAGMENT_PAYLOAD).coerceAtLeast(1)
        require(total <= MAX_TOTAL_FRAGMENTS) {
            "Tiqiaa IR payload requires $total fragments (maximum $MAX_TOTAL_FRAGMENTS)"
        }
        val reports = ArrayList<ByteArray>(total)
        var offset = 0
        for (fragIdx in 1..total) {
            val end = minOf(offset + MAX_FRAGMENT_PAYLOAD, full.size)
            val slice = full.copyOfRange(offset, end)
            reports.add(wrapFragment(slice, packetId = packetId, fragmentIndex = fragIdx, totalFragments = total))
            offset = end
        }
        return reports
    }

    private fun wrapFragment(payload: ByteArray, packetId: Int, fragmentIndex: Int, totalFragments: Int): ByteArray {
        val report = ByteArray(5 + payload.size)
        report[0] = 0x02
        report[1] = (payload.size + 3).toByte()
        report[2] = (packetId and 0xFF).toByte()
        report[3] = (totalFragments and 0xFF).toByte()
        report[4] = (fragmentIndex and 0xFF).toByte()
        payload.copyInto(report, destinationOffset = 5)
        return report
    }
}
