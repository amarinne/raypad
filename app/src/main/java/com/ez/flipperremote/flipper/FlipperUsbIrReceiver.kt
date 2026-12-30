package com.ez.flipperremote.flipper

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.external.FlipperUsbIrTransmitter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

sealed interface UsbCaptureState {
    data object Idle : UsbCaptureState
    data object RequestingPermission : UsbCaptureState
    data class Listening(val deviceName: String) : UsbCaptureState
    data class Error(val message: String) : UsbCaptureState
}

/**
 * Pure-Android USB-C OTG CDC-ACM live IR receiver for Flipper Zero (`ir rx`).
 *
 * Plug Flipper Zero into the phone via USB-C cable, start listening, and press buttons on any
 * physical remote pointed at Flipper — parsed and raw IR signals stream directly into the app.
 */
class FlipperUsbIrReceiver(context: Context) {
    private val appContext = context.applicationContext
    private val actionUsbPermission = "${appContext.packageName}.ACTION_USB_PERMISSION"
    private val usbManager: UsbManager? = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _state = MutableStateFlow<UsbCaptureState>(UsbCaptureState.Idle)
    val state: StateFlow<UsbCaptureState> = _state.asStateFlow()

    private val receiverLock = Any()
    private var readJob: Job? = null
    private var lastStoppedJob: Job? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionCleanupHandle: DisposableHandle? = null
    private var permissionTimeoutJob: Job? = null
    private val signalCounter = AtomicInteger(0)

    fun findFlipperUsbDevice(): UsbDevice? {
        val manager = usbManager ?: return null
        return manager.deviceList.values.firstOrNull { dev ->
            FlipperUsbIrTransmitter.isFlipperDevice(
                vendorId = dev.vendorId,
                productId = dev.productId,
                productName = runCatching { dev.productName }.getOrNull(),
                manufacturerName = runCatching { dev.manufacturerName }.getOrNull(),
            )
        }
    }

    fun startListening(
        scope: CoroutineScope,
        onSignalCaptured: (IrSignal) -> Unit,
    ) {
        stopListening()
        if (!scope.isActive) return
        val manager = usbManager
        if (manager == null) {
            _state.value = UsbCaptureState.Error("Android USB Host is unavailable on this phone")
            return
        }
        val device = findFlipperUsbDevice()
        if (device == null) {
            _state.value = UsbCaptureState.Error("Flipper Zero not connected on USB-C")
            return
        }
        if (manager.hasPermission(device)) {
            openAndStream(scope, manager, device, onSignalCaptured)
        } else {
            _state.value = UsbCaptureState.RequestingPermission
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != actionUsbPermission) return
                    val active = permissionReceiver === this
                    unregisterPermissionReceiver()
                    if (!active || !scope.isActive) return
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        openAndStream(scope, manager, device, onSignalCaptured)
                    } else {
                        _state.value = UsbCaptureState.Error("USB permission denied for Flipper Zero")
                    }
                }
            }
            synchronized(receiverLock) {
                permissionReceiver = receiver
            }
            val filter = IntentFilter(actionUsbPermission)
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            val cleanupHandle = scope.coroutineContext[Job]?.invokeOnCompletion {
                unregisterPermissionReceiver()
            }
            val timeoutJob = scope.launch {
                delay(PERMISSION_TIMEOUT_MS)
                val stillWaiting = synchronized(receiverLock) { permissionReceiver === receiver }
                if (stillWaiting) {
                    unregisterPermissionReceiver()
                    if (_state.value is UsbCaptureState.RequestingPermission) {
                        _state.value = UsbCaptureState.Error("USB permission request timed out")
                    }
                }
            }
            synchronized(receiverLock) {
                if (permissionReceiver === receiver) {
                    permissionCleanupHandle = cleanupHandle
                    permissionTimeoutJob = timeoutJob
                } else {
                    cleanupHandle?.dispose()
                    timeoutJob.cancel()
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                appContext,
                0,
                Intent(actionUsbPermission).setPackage(appContext.packageName),
                flags,
            )
            manager.requestPermission(device, pi)
        }
    }

    fun stopListening() {
        unregisterPermissionReceiver()
        val job = readJob
        readJob = null
        if (job != null) {
            lastStoppedJob = job
            job.cancel()
        }
        _state.value = UsbCaptureState.Idle
    }

    private fun openAndStream(
        scope: CoroutineScope,
        manager: UsbManager,
        device: UsbDevice,
        onSignalCaptured: (IrSignal) -> Unit,
    ) {
        if (!scope.isActive) return
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        val dataIface = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
        val commIface = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
        if (dataIface == null) {
            _state.value = UsbCaptureState.Error("Flipper USB CDC data interface not found")
            return
        }
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until dataIface.endpointCount) {
            val ep = dataIface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
            }
        }
        if (inEp == null || outEp == null) {
            _state.value = UsbCaptureState.Error("Flipper USB serial endpoints unavailable")
            return
        }
        val prevJob = lastStoppedJob
        lastStoppedJob = null
        val label = device.productName?.takeIf { it.isNotBlank() } ?: "Flipper Zero"

        readJob = launchReaderSequentially(scope, Dispatchers.IO, prevJob) {
            val conn = manager.openDevice(device)
            if (conn == null || !conn.claimInterface(dataIface, true)) {
                conn?.close()
                if (isActive) {
                    _state.value = UsbCaptureState.Error("Could not claim Flipper Zero USB interface")
                }
                return@launchReaderSequentially
            }
            val commClaimed = commIface?.let { conn.claimInterface(it, true) } == true
            var disconnected = false
            var startedRx = false
            try {
                // Assert DTR + RTS on CDC control interface so Flipper starts CLI output
                val commIndex = commIface?.id ?: 0
                conn.controlTransfer(0x21, 0x22, 0x03, commIndex, null, 0, 500)
                if (!isActive) return@launchReaderSequentially
                val parser = FlipperCliIrParser()
                val startCmd = "\u0003\r\nir rx\r\n".toByteArray(StandardCharsets.US_ASCII)
                val written = conn.bulkTransfer(outEp, startCmd, startCmd.size, 500)
                if (written < startCmd.size) {
                    if (isActive) {
                        _state.value = UsbCaptureState.Error("Failed to start Flipper Zero IR receiver")
                    }
                    return@launchReaderSequentially
                }
                startedRx = true
                if (!isActive) return@launchReaderSequentially
                _state.value = UsbCaptureState.Listening(label)

                val buf = ByteArray(1024)
                val lineBuf = StringBuilder()
                var lineOverflow = false
                var consecutiveFastErrors = 0
                while (isActive) {
                    val startNs = System.nanoTime()
                    val n = conn.bulkTransfer(inEp, buf, buf.size, READ_TIMEOUT_MS)
                    if (n < 0) {
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        val stillAttached = manager.deviceList.values.any { it.deviceId == device.deviceId }
                        if (!stillAttached) {
                            disconnected = true
                            break
                        }
                        if (elapsedMs < FAST_ERROR_THRESHOLD_MS) {
                            consecutiveFastErrors++
                            if (consecutiveFastErrors >= MAX_CONSECUTIVE_FAST_ERRORS) {
                                disconnected = true
                                break
                            }
                            delay(ERROR_BACKOFF_STEP_MS * consecutiveFastErrors)
                        } else {
                            consecutiveFastErrors = 0
                        }
                        continue
                    }
                    consecutiveFastErrors = 0
                    if (n == 0) continue
                    val chunk = String(buf, 0, n, StandardCharsets.UTF_8)
                    for (ch in chunk) {
                        if (ch == '\n' || ch == '\r') {
                            if (!lineOverflow) {
                                val line = lineBuf.toString().trim()
                                if (line.isNotEmpty()) {
                                    parser.feedLine(line)?.let { sig ->
                                        val count = signalCounter.incrementAndGet()
                                        val named = sig.renamed("Btn_$count")
                                        onSignalCaptured(named)
                                    }
                                }
                            }
                            lineBuf.setLength(0)
                            lineOverflow = false
                        } else if (!lineOverflow) {
                            if (lineBuf.length < MAX_LINE_BUF_CHARS) {
                                lineBuf.append(ch)
                            } else {
                                lineBuf.setLength(0)
                                lineOverflow = true
                            }
                        }
                    }
                }
            } finally {
                if (startedRx && !disconnected) {
                    runCatching {
                        // Send Ctrl+C so Flipper CLI cleanly exits `ir rx`
                        conn.bulkTransfer(outEp, byteArrayOf(0x03, 0x0D, 0x0A), 3, 250)
                    }
                }
                if (commClaimed) {
                    runCatching { conn.releaseInterface(commIface) }
                }
                runCatching { conn.releaseInterface(dataIface) }
                runCatching { conn.close() }
                if (disconnected && isActive) {
                    _state.value = UsbCaptureState.Error("Flipper Zero USB disconnected")
                }
            }
        }
    }

    private fun unregisterPermissionReceiver() {
        val toUnregister: BroadcastReceiver?
        val handle: DisposableHandle?
        val timeout: Job?
        synchronized(receiverLock) {
            toUnregister = permissionReceiver
            permissionReceiver = null
            handle = permissionCleanupHandle
            permissionCleanupHandle = null
            timeout = permissionTimeoutJob
            permissionTimeoutJob = null
        }
        timeout?.cancel()
        handle?.dispose()
        toUnregister?.let { r -> runCatching { appContext.unregisterReceiver(r) } }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 300
        private const val FAST_ERROR_THRESHOLD_MS = 50L
        private const val ERROR_BACKOFF_STEP_MS = 25L
        private const val MAX_CONSECUTIVE_FAST_ERRORS = 5
        private const val MAX_LINE_BUF_CHARS = 65_536
        private const val PERMISSION_TIMEOUT_MS = 30_000L

        /**
         * Launches a reader job with [CoroutineStart.ATOMIC] so even a cancel before [dispatcher]
         * runs still enters [NonCancellable] to finish cancelling and joining [prevJob] before
         * exiting, preserving exclusive USB interface ownership across rapid stop/start cycles.
         */
        @OptIn(DelicateCoroutinesApi::class)
        internal fun launchReaderSequentially(
            scope: CoroutineScope,
            dispatcher: CoroutineDispatcher,
            prevJob: Job?,
            block: suspend CoroutineScope.() -> Unit,
        ): Job = scope.launch(dispatcher, start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { prevJob?.cancelAndJoin() }
            if (!isActive) return@launch
            block()
        }
    }
}

/**
 * Pure-Kotlin parser for Flipper Zero `ir rx` / `ir rx raw` CLI output lines.
 * Supports both single-line Flipper CLI format (`NECext, A:0x0400, C:0x08` and
 * `RAW, F:38000, DC:33%, 9000 4500 ...`) and multi-line key-value output.
 */
class FlipperCliIrParser {
    private var pendingProto: String? = null
    private var pendingAddr: String? = null
    private var pendingRawFreq: String = DEFAULT_RAW_FREQ
    private var pendingRawDuty: String = DEFAULT_RAW_DUTY

    fun feedLine(rawLine: String): IrSignal? {
        val line = rawLine.replace(ANSI_ESCAPE_REGEX, "").trim()
        if (line.isEmpty() || line.startsWith(">:") || line.startsWith("Receiving") || line.startsWith("Press Ctrl")) {
            return null
        }

        // Ignore repeat frames when matching buttons
        if (line.endsWith(" R") || line.contains(", R")) return null

        // Single-line Flipper firmware format: "NECext, A:0x0400, C:0x08" or "NEC, A:0x04, C:0x08"
        SINGLE_PARSED_REGEX.matchEntire(line)?.let { m ->
            val proto = m.groupValues[1].trim()
            val addr = formatLittleEndian4Bytes(m.groupValues[2].trim())
            val cmd = formatLittleEndian4Bytes(m.groupValues[3].trim())
            return IrSignal.Parsed(name = "Capture", protocol = proto, address = addr, command = cmd)
        }

        // Single-line RAW format: "RAW, F:38000, DC:33%, 9000 4500 560 ..." or "RAW, F:38000, DC:33%" followed by data
        SINGLE_RAW_REGEX.matchEntire(line)?.let { m ->
            val freq = normalizeFrequency(m.groupValues[1].trim())
            val dc = normalizeDutyCyclePercent(m.groupValues[2].trim())
            val data = m.groupValues[3].trim()
            val timings = parsePositiveTimings(data)
            if (timings.size >= 12) {
                resetPendingRaw()
                return IrSignal.Raw(name = "Capture", frequency = freq, dutyCycle = dc, data = timings.joinToString(" "))
            }
            pendingRawFreq = freq
            pendingRawDuty = dc
            return null
        }

        // Multi-line format: Protocol: / Address: / Command: or data:
        val colon = line.indexOf(':')
        if (colon > 0) {
            val k = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val v = line.substring(colon + 1).trim()
            when (k) {
                "protocol" -> {
                    pendingProto = v
                    pendingAddr = null
                }
                "address" -> pendingAddr = formatLittleEndian4Bytes(v)
                "command" -> {
                    val p = pendingProto
                    val a = pendingAddr
                    pendingProto = null
                    pendingAddr = null
                    if (p != null && a != null) {
                        return IrSignal.Parsed("Capture", p, a, formatLittleEndian4Bytes(v))
                    }
                }

                "frequency" -> pendingRawFreq = normalizeFrequency(v)
                "duty_cycle" -> pendingRawDuty = normalizeDutyCycleValue(v)
                "data" -> {
                    val timings = parsePositiveTimings(v)
                    if (timings.size >= 12) {
                        val sig = IrSignal.Raw("Capture", pendingRawFreq, pendingRawDuty, timings.joinToString(" "))
                        resetPendingRaw()
                        return sig
                    }
                }
            }
        }

        // Pure timing line following "RAW, F:38000, DC:33%" header
        val nums = parsePositiveTimings(line)
        if (nums.size >= 16) {
            val sig = IrSignal.Raw("Capture", pendingRawFreq, pendingRawDuty, nums.joinToString(" "))
            resetPendingRaw()
            return sig
        }
        return null
    }

    private fun resetPendingRaw() {
        pendingRawFreq = DEFAULT_RAW_FREQ
        pendingRawDuty = DEFAULT_RAW_DUTY
    }

    private fun parsePositiveTimings(raw: String): List<Int> {
        if (raw.isBlank()) return emptyList()
        return raw.split(WHITESPACE_REGEX).mapNotNull { it.toIntOrNull() }.filter { it > 0 }
    }

    private fun normalizeFrequency(raw: String): String {
        val hz = raw.trim().toIntOrNull()
        return if (hz != null && hz in MIN_IR_FREQ_HZ..MAX_IR_FREQ_HZ) hz.toString() else DEFAULT_RAW_FREQ
    }

    private fun normalizeDutyCyclePercent(raw: String): String {
        val pct = raw.trim().removeSuffix("%").toIntOrNull()?.coerceIn(1, 99) ?: DEFAULT_RAW_DUTY_PCT
        return String.format(Locale.ROOT, "%.6f", pct / 100.0)
    }

    private fun normalizeDutyCycleValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.endsWith("%")) return normalizeDutyCyclePercent(trimmed)
        val fraction = trimmed.toDoubleOrNull()
        return if (fraction != null && fraction > 0.0 && fraction <= 1.0) {
            String.format(Locale.ROOT, "%.6f", fraction)
        } else {
            DEFAULT_RAW_DUTY
        }
    }

    private fun formatLittleEndian4Bytes(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return "00 00 00 00"
        val parts = cleaned.split(HEX_SEP_REGEX).filter { it.isNotEmpty() }
        if (parts.size > 1) {
            // Space/delimiter-separated bytes are already in Flipper LSB-first byte order (e.g. "07 00 00 00").
            val b = IntArray(4)
            parts.take(4).forEachIndexed { i, part ->
                val hex = part.removePrefix("0x").removePrefix("0X")
                b[i] = (hex.toIntOrNull(16) ?: 0) and 0xFF
            }
            return String.format(Locale.ROOT, "%02X %02X %02X %02X", b[0], b[1], b[2], b[3])
        }
        // Single hex scalar (with or without 0x prefix, e.g. "0x0400" or "0400") -> little-endian 4 bytes.
        val scalarHex = parts.first().removePrefix("0x").removePrefix("0X")
        val v = scalarHex.toLongOrNull(16) ?: 0L
        return String.format(
            Locale.ROOT,
            "%02X %02X %02X %02X",
            (v and 0xFF).toInt(),
            ((v ushr 8) and 0xFF).toInt(),
            ((v ushr 16) and 0xFF).toInt(),
            ((v ushr 24) and 0xFF).toInt(),
        )
    }

    companion object {
        private const val DEFAULT_RAW_FREQ = "38000"
        private const val DEFAULT_RAW_DUTY = "0.330000"
        private const val DEFAULT_RAW_DUTY_PCT = 33
        private const val MIN_IR_FREQ_HZ = 1_000
        private const val MAX_IR_FREQ_HZ = 1_000_000
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val HEX_SEP_REGEX = Regex("[\\s,:-]+")
        private val ANSI_ESCAPE_REGEX = Regex("\\u001B\\[[;\\d]*[ -/]*[@-~]")
        private val SINGLE_PARSED_REGEX = Regex(
            """^([A-Za-z0-9_]+)\s*,\s*A:\s*(0x[0-9A-Fa-f]+|[0-9A-Fa-f ]+)\s*,\s*C:\s*(0x[0-9A-Fa-f]+|[0-9A-Fa-f ]+)$"""
        )
        private val SINGLE_RAW_REGEX = Regex(
            """^RAW\s*,\s*F:\s*(\d+)\s*,\s*DC:\s*(\d+)%?\s*,?\s*(.*)$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
