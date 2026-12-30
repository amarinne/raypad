package com.ez.flipperremote.ir.external

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.monotonicDeadlineNs
import com.ez.flipperremote.remainingMonotonicMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToInt

/**
 * USB-C OTG CDC-ACM IR transmitter for Flipper Zero (`ir tx` / `ir tx RAW`).
 * Sends parsed CLI commands when supported by Flipper firmware and falls back to `ir tx RAW`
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
        // Flipper CLI executes on CR ('\r') and ignores (or bells on) LF ('\n').
        val payload = ("\r$command\r").toByteArray(StandardCharsets.US_ASCII)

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
                flushStaleInput { conn.bulkTransfer(inEp, flushBuf, flushBuf.size, FLUSH_TIMEOUT_MS) }
            }
            val echoBuf = ByteArray(512)
            val writeResult = writeDrainingEcho(
                payload = payload,
                maxChunk = txEp.maxPacketSize.coerceIn(64, 512),
                write = { chunk -> conn.bulkTransfer(txEp, chunk, chunk.size, TRANSFER_TIMEOUT_MS) },
                drainEcho = {
                    inEp?.let { ep -> conn.bulkTransfer(ep, echoBuf, echoBuf.size, ECHO_DRAIN_TIMEOUT_MS) } ?: 0
                },
            )
            if (writeResult.writtenBytes < payload.size) {
                return@withContext Result.failure(
                    IllegalStateException("Flipper USB write failed (${writeResult.writtenBytes}/${payload.size} bytes)"),
                )
            }
            // Drain CLI echo/response until prompt or deadline so post-echo CLI errors are caught.
            if (inEp != null) {
                val drainBuf = ByteArray(512)
                val replyBuilder = StringBuilder()
                val deadlineNs = monotonicDeadlineNs(DRAIN_DEADLINE_MS)
                while (replyBuilder.length < 4096) {
                    val remainingMs = remainingMonotonicMs(deadlineNs)
                    if (remainingMs <= 0L) break
                    val remaining = remainingMs.coerceIn(20L, DRAIN_TIMEOUT_MS.toLong()).toInt()
                    val read = conn.bulkTransfer(inEp, drainBuf, drainBuf.size, remaining)
                    if (read <= 0) break
                    replyBuilder.append(String(drainBuf, 0, read, StandardCharsets.US_ASCII))
                    if (isReplyComplete(replyBuilder, writeResult.drainedBytes, command.length)) break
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
        private const val ECHO_DRAIN_TIMEOUT_MS = 5
        private const val FLUSH_TIMEOUT_MS = 15
        private const val MAX_FLUSH_READS = 4
        private const val DRAIN_DEADLINE_MS = 320L
        private const val MAX_ECHO_READS_PER_CHUNK = 8
        private const val RAW_COMMAND_PREFIX = "ir tx RAW "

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

        /** Reads leftover CLI output until a read comes back empty, which on an idle port is the first one. */
        internal fun flushStaleInput(read: () -> Int) {
            var reads = 0
            while (reads < MAX_FLUSH_READS && read() > 0) reads++
        }

        internal data class WriteEchoResult(
            val writtenBytes: Int,
            val drainedBytes: Int,
        )

        /**
         * Writes [payload] and reads echoed bytes after each non-final chunk. The Flipper shell echoes each
         * character through a 192-byte pipe and stops reading once that pipe is full, so a longer command stalls
         * when nothing reads it. Stops draining once the trailing CR/LF command terminator has been sent so
         * immediate CLI error replies are left intact for the caller.
         */
        internal fun writeDrainingEcho(
            payload: ByteArray,
            maxChunk: Int,
            write: (ByteArray) -> Int,
            drainEcho: () -> Int,
        ): WriteEchoResult {
            var drainStopAt = payload.size
            while (
                drainStopAt > 0 &&
                (payload[drainStopAt - 1] == '\r'.code.toByte() || payload[drainStopAt - 1] == '\n'.code.toByte())
            ) {
                drainStopAt--
            }
            var offset = 0
            var totalDrained = 0
            while (offset < payload.size) {
                val written = write(payload.copyOfRange(offset, minOf(offset + maxChunk, payload.size)))
                if (written <= 0) break
                offset += written
                if (offset < drainStopAt) {
                    var reads = 0
                    var drainedInChunk = 0
                    while (reads < MAX_ECHO_READS_PER_CHUNK && drainedInChunk < written) {
                        val drained = drainEcho()
                        if (drained <= 0) break
                        drainedInChunk += drained
                        totalDrained += drained
                        reads++
                    }
                }
            }
            return WriteEchoResult(writtenBytes = offset, drainedBytes = totalDrained)
        }

        internal fun isReplyComplete(
            reply: CharSequence,
            drainedEchoBytes: Int,
            commandLength: Int,
        ): Boolean =
            drainedEchoBytes + reply.length > commandLength &&
                reply.trimEnd().endsWith(">:")

        internal fun validateCliCommand(command: String, burst: IrBurst): String? {
            if (command.startsWith(RAW_COMMAND_PREFIX)) {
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
                if (
                    lower.contains("wrong arguments") ||
                    lower.contains("usage:") ||
                    lower.contains("is busy") ||
                    lower.contains("other application is running") ||
                    lower.contains("error") ||
                    lower.contains("failed")
                ) {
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
         * native parsed protocols, or `ir tx RAW F:<hz> DC:33 <samples>` for raw/AC bursts. The firmware matches
         * `RAW` case-sensitively and reads the duty cycle as a whole percentage.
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
                ?.let { (it * 100).roundToInt() }
                ?: 33
            val timings = burst.patternUs.joinToString(" ") { it.coerceAtLeast(1).toString() }
            return "${RAW_COMMAND_PREFIX}F:$freq DC:$duty $timings"
        }

        internal fun flipLittleEndianToHex(spacedBytes: String): String? {
            val value = IrProtocolEncoder.parseFlipperHex(spacedBytes) ?: return null
            return String.format(Locale.ROOT, "0x%X", value)
        }
    }
}
