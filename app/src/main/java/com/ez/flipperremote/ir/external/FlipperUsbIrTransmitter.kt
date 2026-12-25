package com.ez.flipperremote.ir.external

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * USB-C OTG CDC-ACM IR transmitter for Flipper Zero (`ir tx` / `ir tx raw`).
 * Sends parsed CLI commands when supported by Flipper firmware and falls back to `ir tx raw`
 * for raw captures and stateful AC frames.
 */
class FlipperUsbIrTransmitter(context: Context) {
    private val appContext = context.applicationContext
    private val usbManager: UsbManager?
        get() = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun findDevice(): UsbDevice? {
        val manager = usbManager ?: return null
        val devices = manager.deviceList.values
        return devices.firstOrNull { dev ->
            isFlipperDevice(
                vendorId = dev.vendorId,
                productId = dev.productId,
                productName = runCatching { dev.productName }.getOrNull(),
                manufacturerName = runCatching { dev.manufacturerName }.getOrNull(),
            )
        }
    }

    fun hasPermission(device: UsbDevice? = findDevice()): Boolean {
        val dev = device ?: return false
        return usbManager?.hasPermission(dev) == true
    }

    fun deviceLabel(device: UsbDevice? = findDevice()): String? {
        val dev = device ?: return null
        return dev.productName?.takeIf { it.isNotBlank() } ?: "Flipper Zero"
    }

    suspend fun transmit(burst: IrBurst, signal: IrSignal? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val manager = usbManager
            ?: return@withContext Result.failure(IllegalStateException("Android USB Host unavailable"))
        val device = findDevice()
            ?: return@withContext Result.failure(IllegalStateException("Flipper Zero not connected on USB-C"))
        if (!manager.hasPermission(device)) {
            return@withContext Result.failure(IllegalStateException("USB permission required for Flipper Zero"))
        }
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        val commIface = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
        val dataIface = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            ?: return@withContext Result.failure(IllegalStateException("Flipper USB CDC data interface not found"))

        var outEp: UsbEndpoint? = null
        var inEp: UsbEndpoint? = null
        for (i in 0 until dataIface.endpointCount) {
            val ep = dataIface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep else inEp = ep
            }
        }
        val txEp = outEp
            ?: return@withContext Result.failure(IllegalStateException("Flipper USB TX endpoint unavailable"))

        val sent = fitRawLimit(burst)
        val command = formatCliCommand(sent, signal)
        val validationError = validateCliCommand(command, sent)
        if (validationError != null) {
            return@withContext Result.failure(IllegalArgumentException(validationError))
        }
        val payload = ("\r\n$command\r\n").toByteArray(StandardCharsets.US_ASCII)

        val conn = manager.openDevice(device)
            ?: return@withContext Result.failure(IllegalStateException("Could not open Flipper Zero USB device"))
        var commClaimed = false
        var dataClaimed = false
        try {
            if (commIface != null) {
                commClaimed = conn.claimInterface(commIface, true)
                if (!commClaimed) {
                    return@withContext Result.failure(IllegalStateException("Could not claim Flipper Zero USB control interface"))
                }
            }
            dataClaimed = conn.claimInterface(dataIface, true)
            if (!dataClaimed) {
                return@withContext Result.failure(IllegalStateException("Could not claim Flipper Zero USB interface"))
            }
            // Assert DTR + RTS on CDC ACM control interface so Flipper CLI reads immediately.
            val controlIndex = commIface?.id ?: 0
            conn.controlTransfer(0x21, 0x22, 0x03, controlIndex, null, 0, TRANSFER_TIMEOUT_MS)
            // Flush any stale unread bytes from previous CLI interactions before writing.
            if (inEp != null) {
                val flushBuf = ByteArray(512)
                repeat(4) {
                    val flushed = conn.bulkTransfer(inEp, flushBuf, flushBuf.size, 15)
                    if (flushed <= 0) return@repeat
                }
            }
            var offset = 0
            val maxChunk = txEp.maxPacketSize.coerceIn(64, 512)
            while (offset < payload.size) {
                val chunkLen = minOf(maxChunk, payload.size - offset)
                val chunk = payload.copyOfRange(offset, offset + chunkLen)
                val written = conn.bulkTransfer(txEp, chunk, chunkLen, TRANSFER_TIMEOUT_MS)
                if (written <= 0) {
                    return@withContext Result.failure(IllegalStateException("Flipper USB write failed ($written bytes)"))
                }
                offset += written
            }
            // Drain CLI echo/response until prompt or deadline so post-echo CLI errors are caught.
            if (inEp != null) {
                val drainBuf = ByteArray(512)
                val replyBuilder = StringBuilder()
                val deadline = System.currentTimeMillis() + DRAIN_DEADLINE_MS
                while (System.currentTimeMillis() < deadline && replyBuilder.length < 4096) {
                    val remaining = (deadline - System.currentTimeMillis()).toInt().coerceIn(20, DRAIN_TIMEOUT_MS)
                    val read = conn.bulkTransfer(inEp, drainBuf, drainBuf.size, remaining)
                    if (read <= 0) break
                    replyBuilder.append(String(drainBuf, 0, read, StandardCharsets.US_ASCII))
                    if (replyBuilder.contains(">:") && replyBuilder.length > command.length) break
                }
                if (replyBuilder.isNotEmpty()) {
                    val cliError = detectCliError(replyBuilder.toString())
                    if (cliError != null) {
                        return@withContext Result.failure(IllegalStateException("Flipper CLI rejected IR transmit: $cliError"))
                    }
                }
            }
            Result.success(Unit)
        } finally {
            if (dataClaimed) runCatching { conn.releaseInterface(dataIface) }
            if (commClaimed && commIface != null) runCatching { conn.releaseInterface(commIface) }
            runCatching { conn.close() }
        }
    }

    companion object {
        const val FLIPPER_VID = 0x0483
        const val FLIPPER_PID = 0x5740
        const val MAX_RAW_TIMING_SAMPLES = 512
        private const val TRANSFER_TIMEOUT_MS = 600
        private const val DRAIN_TIMEOUT_MS = 80
        private const val DRAIN_DEADLINE_MS = 320L

        internal fun isFlipperDevice(
            vendorId: Int,
            productId: Int,
            productName: String?,
            manufacturerName: String?,
        ): Boolean {
            if (vendorId != FLIPPER_VID || productId != FLIPPER_PID) return false
            val prod = productName?.trim().orEmpty()
            val mfg = manufacturerName?.trim().orEmpty()
            return prod.contains("flipper", ignoreCase = true) ||
                mfg.contains("flipper", ignoreCase = true)
        }

        /**
         * AC frames often go out twice for reliability. When that exceeds the CLI limit, one copy is still a
         * complete command, so an exact repeat is sent once.
         */
        internal fun fitRawLimit(burst: IrBurst): IrBurst {
            val p = burst.patternUs
            if (p.size <= MAX_RAW_TIMING_SAMPLES || p.size % 4 != 0) return burst
            val half = p.size / 2
            // The last gap differs between the copies, so it is not compared.
            for (i in 0 until half - 1) if (p[i] != p[half + i]) return burst
            return IrBurst(burst.frequencyHz, p.copyOf(half), burst.repeatPatternUs, burst.repeatPeriodMs)
        }

        internal fun validateCliCommand(command: String, burst: IrBurst): String? {
            if (command.startsWith("ir tx raw ")) {
                if (burst.patternUs.isEmpty()) {
                    return "Raw IR burst is empty"
                }
                if (burst.patternUs.size > MAX_RAW_TIMING_SAMPLES) {
                    return "Raw IR burst has ${burst.patternUs.size} samples (Flipper USB CLI raw limit is $MAX_RAW_TIMING_SAMPLES)"
                }
            }
            return null
        }

        internal fun detectCliError(cliOutput: String): String? {
            for (rawLine in cliOutput.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val lower = line.lowercase(Locale.ROOT)
                if (lower.contains("usage:") || lower.contains("error") || lower.contains("failed")) {
                    return line
                }
            }
            return null
        }

        private val FLIPPER_CLI_PROTOCOLS = setOf(
            "NEC", "NECext", "NEC42", "NEC42ext",
            "Samsung32", "RC6", "RC5", "RC5X",
            "SIRC", "SIRC15", "SIRC20",
            "Kaseikyo", "RCA", "Pioneer",
        )

        /**
         * Formats a Flipper Zero CLI `ir tx` command. Uses `ir tx <proto> <addr> <cmd>` for
         * native parsed protocols, or `ir tx raw F:<hz> DC:0.33 <samples>` for raw/AC bursts.
         */
        fun formatCliCommand(burst: IrBurst, signal: IrSignal? = null): String {
            if (signal is IrSignal.Parsed) {
                val matchedProto = FLIPPER_CLI_PROTOCOLS.firstOrNull {
                    it.equals(signal.protocol.trim(), ignoreCase = true)
                }
                if (matchedProto != null) {
                    val addr = flipLittleEndianToHex(signal.address)
                    val cmd = flipLittleEndianToHex(signal.command)
                    if (addr != null && cmd != null) {
                        return "ir tx $matchedProto $addr $cmd"
                    }
                }
            }
            val freq = burst.frequencyHz.coerceIn(10_000, 100_000)
            val duty = (signal as? IrSignal.Raw)?.dutyCycle?.toDoubleOrNull()
                ?.takeIf { it > 0.05 && it < 0.95 }
                ?.let { String.format(Locale.ROOT, "%.2f", it) }
                ?: "0.33"
            val timings = burst.patternUs.joinToString(" ") { it.coerceAtLeast(1).toString() }
            return "ir tx raw F:$freq DC:$duty $timings"
        }

        internal fun flipLittleEndianToHex(spacedBytes: String): String? {
            val value = IrProtocolEncoder.parseFlipperHex(spacedBytes) ?: return null
            return String.format(Locale.ROOT, "0x%X", value)
        }
    }
}
