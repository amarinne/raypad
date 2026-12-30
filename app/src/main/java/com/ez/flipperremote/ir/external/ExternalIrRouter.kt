package com.ez.flipperremote.ir.external

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.ConsumerIrManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified auto-detecting router across all IR transports:
 * 1. Built-in phone IR (`ConsumerIrManager`)
 * 2. Flipper Zero Bluetooth (BLE Serial Protobuf RPC — prioritized over Flipper USB)
 * 3. Flipper Zero USB-C OTG (`ir tx` / `ir tx RAW`)
 * 4. USB-C IR dongles (ElkSmart / Tiqiaa bulk OUT)
 * 5. Local Wi-Fi IR hubs (BroadLink RM4 UDP / Tasmota HTTP / ESPHome HTTP)
 * 6. Passive audio-jack / USB-C DAC IR LED dongle (opt-in only, never auto-picked)
 */
class ExternalIrRouter(context: Context) : IrOutputBackend, Closeable {
    private val appContext = context.applicationContext
    private val actionUsbIrPermission = "${appContext.packageName}.ACTION_USB_IR_PERMISSION"
    private val prefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val builtInAvailable: Boolean by lazy {
        val mgr = appContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        runCatching { mgr?.hasIrEmitter() == true }.getOrDefault(false)
    }

    private val flipperBle = FlipperBleIrTransmitter(appContext)
    private val flipperUsb = FlipperUsbIrTransmitter(appContext)
    private val usbDongle = UsbIrDongleTransmitter(appContext)
    private val wifiHub = WifiIrHubTransmitter()
    private val audioIr = AudioIrTransmitter(appContext)

    private val routerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val statusLock = Any()
    private val initialRefreshReady = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val refreshQueued = AtomicBoolean(false)
    private val refreshRunning = AtomicBoolean(false)
    private val usbReceiverRegistered = AtomicBoolean(false)
    private val usbEventsReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            val btDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            val hasBtPerm = flipperBle.hasBluetoothPermission()
            val btDeviceName = if (hasBtPerm && btDevice != null) {
                runCatching { btDevice.name }.getOrNull()
            } else {
                null
            }
            val btDeviceAddress = btDevice?.address
            val reaction = classifyBroadcastIntent(
                action = intent.action,
                expectedUsbPermissionAction = actionUsbIrPermission,
                bluetoothState = btState,
                bluetoothDeviceName = btDeviceName,
                bluetoothDeviceAddress = btDeviceAddress,
                trackedFlipperAddress = _status.value.flipperBleAddress,
                hasBluetoothPermission = hasBtPerm,
            )
            when (reaction) {
                BroadcastReaction.IGNORE -> return
                BroadcastReaction.RELEASE_BLE_AND_REFRESH -> {
                    flipperBle.releaseSessionAsync()
                    refreshStatusAsync()
                }
                BroadcastReaction.REFRESH -> refreshStatusAsync()
            }
        }
    }

    private val _status = MutableStateFlow(initialLoadingStatus())
    val status: StateFlow<IrTransportStatus> = _status.asStateFlow()

    init {
        registerUsbReceiver()
        refreshStatusAsync()
    }

    override suspend fun awaitReady() {
        if (initialRefreshReady.isCompleted || closed.get()) return
        refreshStatusAsync()
        withTimeoutOrNull(INITIAL_READY_TIMEOUT_MS) {
            initialRefreshReady.await()
        }
    }

    override val isExternalAvailable: Boolean
        get() {
            val st = _status.value
            return st.resolvedMode != null && st.resolvedMode != IrOutputMode.BUILT_IN
        }

    override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean {
        val st = _status.value
        return when (st.selectedMode) {
            IrOutputMode.BUILT_IN -> false
            IrOutputMode.AUTO -> st.resolvedMode != null && st.resolvedMode != IrOutputMode.BUILT_IN
            else -> true
        }
    }

    override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
        val st = refreshStatus()
        val target = when (st.selectedMode) {
            IrOutputMode.AUTO -> st.resolvedMode
            else -> st.selectedMode
        }
        if (target == IrOutputMode.FLIPPER_BLE) {
            val bleResult = flipperBle.transmit(burst, signal)
            if (bleResult.isSuccess) {
                refreshStatus()
                return bleResult
            }
            if (st.selectedMode == IrOutputMode.AUTO) {
                val fallback = resolveAutoFallbackAfterBleFailure(st)
                if (fallback != null) {
                    return transmitDirectTarget(fallback, st, burst, signal)
                }
            }
            return bleResult
        }
        return transmitDirectTarget(target, st, burst, signal)
    }

    override suspend fun transmitRepeat(burst: IrBurst, fullCodeSignal: IrSignal?): Result<Unit> =
        transmit(burst, fullCodeSignal)

    private suspend fun transmitDirectTarget(
        target: IrOutputMode?,
        st: IrTransportStatus,
        burst: IrBurst,
        signal: IrSignal?,
    ): Result<Unit> = when (target) {
        IrOutputMode.FLIPPER_BLE -> flipperBle.transmit(burst, signal)
        IrOutputMode.FLIPPER_USB -> {
            if (st.flipperUsbName != null && !st.flipperUsbHasPermission && requestUsbPermission()) {
                Result.failure(IllegalStateException("USB permission required for ${st.flipperUsbName}"))
            } else {
                flipperUsb.transmit(burst, signal)
            }
        }
        IrOutputMode.USB_DONGLE -> {
            if (st.usbDongleName != null && !st.usbDongleHasPermission && requestUsbPermission()) {
                Result.failure(IllegalStateException("USB permission required for ${st.usbDongleName}"))
            } else {
                usbDongle.transmit(burst)
            }
        }
        IrOutputMode.WIFI_HUB -> wifiHub.transmit(st.wifiHub, burst)
        IrOutputMode.AUDIO_JACK -> audioIr.transmit(burst)
        IrOutputMode.BUILT_IN -> Result.failure(IllegalStateException("No built-in IR blaster"))
        IrOutputMode.AUTO, null -> Result.failure(
            IllegalStateException("No IR output available")
        )
    }

    fun refreshStatus(): IrTransportStatus = synchronized(statusLock) {
        val st = buildStatus()
        _status.value = st
        initialRefreshReady.complete(Unit)
        st
    }

    fun refreshStatusAsync() {
        if (closed.get()) {
            initialRefreshReady.complete(Unit)
            return
        }
        refreshQueued.set(true)
        if (!refreshRunning.compareAndSet(false, true)) return
        routerScope.launch {
            try {
                while (!closed.get() && refreshQueued.getAndSet(false)) {
                    runCatching { refreshStatus() }
                }
            } finally {
                initialRefreshReady.complete(Unit)
                refreshRunning.set(false)
                if (!closed.get() && refreshQueued.get()) {
                    refreshStatusAsync()
                }
            }
        }
    }

    fun setOutputMode(mode: IrOutputMode): IrTransportStatus {
        prefs.edit().putString(KEY_MODE, mode.id).apply()
        return refreshStatus()
    }

    fun setWifiHubConfig(config: WifiHubConfig): IrTransportStatus {
        prefs.edit()
            .putString(KEY_WIFI_TYPE, config.type.id)
            .putString(KEY_WIFI_HOST, config.host.trim())
            .putString(KEY_WIFI_MAC, config.macHex.trim())
            .putString(KEY_WIFI_DEV_TYPE, config.deviceTypeHex.trim())
            .apply()
        wifiHub.invalidateSession()
        return refreshStatus()
    }

    suspend fun discoverBroadLinkHubs(): Result<List<DiscoveredBroadLinkHub>> =
        wifiHub.discoverBroadLink()

    fun requestUsbPermission(): Boolean {
        val manager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val target: UsbDevice = selectUsbPermissionTarget(
            selected = _status.value.selectedMode,
            flipperUsb = flipperUsb.findDevice(),
            usbDongle = usbDongle.findDongle()?.device,
            hasPermission = manager::hasPermission,
        ) ?: return false
        if (manager.hasPermission(target)) {
            refreshStatus()
            return true
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(actionUsbIrPermission).setPackage(appContext.packageName)
        val pi = PendingIntent.getBroadcast(appContext, 1042, intent, flags)
        manager.requestPermission(target, pi)
        return true
    }

    fun onAppBackgrounded() {
        flipperBle.releaseSessionAsync()
    }

    override fun close() {
        closed.set(true)
        initialRefreshReady.complete(Unit)
        routerScope.cancel()
        flipperBle.close()
        if (!usbReceiverRegistered.compareAndSet(true, false)) return
        runCatching { appContext.unregisterReceiver(usbEventsReceiver) }
    }

    private fun loadSavedSelection(): Pair<IrOutputMode, WifiHubConfig> {
        val selected = IrOutputMode.fromId(prefs.getString(KEY_MODE, IrOutputMode.AUTO.id))
        val hubCfg = WifiHubConfig(
            type = WifiHubType.fromId(prefs.getString(KEY_WIFI_TYPE, WifiHubType.BROADLINK.id)),
            host = prefs.getString(KEY_WIFI_HOST, "").orEmpty(),
            macHex = prefs.getString(KEY_WIFI_MAC, "").orEmpty(),
            deviceTypeHex = prefs.getString(KEY_WIFI_DEV_TYPE, "").orEmpty(),
        )
        return selected to hubCfg
    }

    private fun initialLoadingStatus(): IrTransportStatus {
        val (selected, hubCfg) = loadSavedSelection()
        return createInitialLoadingStatus(selected, hubCfg)
    }

    private fun buildStatus(): IrTransportStatus {
        val (selected, hubCfg) = loadSavedSelection()
        val btPerm = flipperBle.hasBluetoothPermission()
        val btEnabled = flipperBle.isBluetoothEnabled()
        val fBle = flipperBle.findFlipperDevice()

        val fUsb = flipperUsb.findDevice()
        val fUsbName = flipperUsb.deviceLabel(fUsb)
        val fUsbPerm = flipperUsb.hasPermission(fUsb)

        val dongle = usbDongle.findDongle()
        val donglePerm = usbDongle.hasPermission(dongle)

        val wiredAudio = audioIr.hasWiredAudioOutput()

        val resolved = resolveActiveMode(
            selected = selected,
            builtInAvailable = builtInAvailable,
            flipperBleAvailable = fBle != null,
            flipperUsbConnected = fUsb != null,
            usbDongleConnected = dongle != null,
            wifiHubConfigured = hubCfg.isConfigured,
            wiredAudioReady = wiredAudio,
            flipperUsbPermitted = fUsbPerm,
            usbDonglePermitted = donglePerm,
        )

        return IrTransportStatus(
            selectedMode = selected,
            resolvedMode = resolved,
            builtInAvailable = builtInAvailable,
            flipperBleName = fBle?.name,
            flipperBleAddress = fBle?.address,
            flipperBleConnected = fBle?.isConnected == true,
            flipperBleHasPermission = btPerm,
            bluetoothEnabled = btEnabled,
            flipperUsbName = fUsbName,
            flipperUsbHasPermission = fUsbPerm,
            usbDongleName = dongle?.displayName,
            usbDongleKind = dongle?.kind?.label,
            usbDongleHasPermission = donglePerm,
            wifiHub = hubCfg,
            wiredAudioReady = wiredAudio,
        )
    }

    private fun registerUsbReceiver() {
        if (!usbReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(actionUsbIrPermission)
        }
        // Bluetooth broadcasts come from the Bluetooth app's UID, which a non-exported receiver never hears.
        // They are protected, so no other app can send them to this exported receiver.
        val bluetoothFilter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        var usbRegistered = false
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                usbEventsReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            usbRegistered = true
            ContextCompat.registerReceiver(
                appContext,
                usbEventsReceiver,
                bluetoothFilter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure {
            if (usbRegistered) {
                runCatching { appContext.unregisterReceiver(usbEventsReceiver) }
            }
            usbReceiverRegistered.set(false)
        }
    }

    internal enum class BroadcastReaction {
        IGNORE,
        REFRESH,
        RELEASE_BLE_AND_REFRESH,
    }

    companion object {
        private const val INITIAL_READY_TIMEOUT_MS = 2_000L
        private const val PREFS_NAME = "flipper_remote_ir_output"
        private const val KEY_MODE = "mode"
        private const val KEY_WIFI_TYPE = "wifi_type"
        private const val KEY_WIFI_HOST = "wifi_host"
        private const val KEY_WIFI_MAC = "wifi_mac"
        private const val KEY_WIFI_DEV_TYPE = "wifi_dev_type"

        internal fun classifyBroadcastIntent(
            action: String?,
            expectedUsbPermissionAction: String,
            bluetoothState: Int = BluetoothAdapter.ERROR,
            bluetoothDeviceName: String? = null,
            bluetoothDeviceAddress: String? = null,
            trackedFlipperAddress: String? = null,
            hasBluetoothPermission: Boolean = true,
        ): BroadcastReaction = when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED,
            UsbManager.ACTION_USB_DEVICE_DETACHED,
            expectedUsbPermissionAction,
            -> BroadcastReaction.REFRESH

            BluetoothAdapter.ACTION_STATE_CHANGED -> when (bluetoothState) {
                BluetoothAdapter.STATE_OFF,
                BluetoothAdapter.STATE_TURNING_OFF,
                -> BroadcastReaction.RELEASE_BLE_AND_REFRESH

                BluetoothAdapter.STATE_ON -> BroadcastReaction.REFRESH
                else -> BroadcastReaction.IGNORE
            }

            BluetoothDevice.ACTION_ACL_CONNECTED,
            BluetoothDevice.ACTION_ACL_DISCONNECTED,
            BluetoothDevice.ACTION_BOND_STATE_CHANGED,
            -> when {
                !hasBluetoothPermission -> BroadcastReaction.IGNORE
                trackedFlipperAddress != null &&
                    bluetoothDeviceAddress != null &&
                    bluetoothDeviceAddress.equals(trackedFlipperAddress, ignoreCase = true) ->
                    BroadcastReaction.REFRESH
                bluetoothDeviceName.isNullOrBlank() -> BroadcastReaction.REFRESH
                FlipperBleIrTransmitter.isFlipperDeviceName(bluetoothDeviceName) -> BroadcastReaction.REFRESH
                else -> BroadcastReaction.IGNORE
            }

            else -> BroadcastReaction.IGNORE
        }

        internal fun createInitialLoadingStatus(
            selectedMode: IrOutputMode,
            wifiHub: WifiHubConfig,
        ): IrTransportStatus = IrTransportStatus(
            selectedMode = selectedMode,
            wifiHub = wifiHub,
            isLoaded = false,
        )

        internal fun <T> selectUsbPermissionTarget(
            selected: IrOutputMode,
            flipperUsb: T?,
            usbDongle: T?,
            hasPermission: (T) -> Boolean,
        ): T? {
            val ordered = when (selected) {
                IrOutputMode.USB_DONGLE -> listOfNotNull(usbDongle, flipperUsb)
                else -> listOfNotNull(flipperUsb, usbDongle)
            }
            return ordered.firstOrNull { !hasPermission(it) } ?: ordered.firstOrNull()
        }

        /**
         * Pure resolution priority for [IrOutputMode.AUTO]:
         * Built-in Phone IR -> Flipper Bluetooth -> Permitted Flipper USB-C
         * -> Permitted USB-C IR Dongle -> Wi-Fi Hub
         * -> unpermitted USB fallback only when no other transport is ready.
         * Passive Audio IR is opt-in only (never auto-selected) to prevent unintended speaker tones.
         */
        fun resolveActiveMode(
            selected: IrOutputMode,
            builtInAvailable: Boolean,
            flipperBleAvailable: Boolean = false,
            flipperUsbConnected: Boolean,
            usbDongleConnected: Boolean,
            wifiHubConfigured: Boolean,
            wiredAudioReady: Boolean,
            flipperUsbPermitted: Boolean = true,
            usbDonglePermitted: Boolean = true,
        ): IrOutputMode? = when (selected) {
            IrOutputMode.AUTO -> when {
                builtInAvailable -> IrOutputMode.BUILT_IN
                flipperBleAvailable -> IrOutputMode.FLIPPER_BLE
                flipperUsbConnected && flipperUsbPermitted -> IrOutputMode.FLIPPER_USB
                usbDongleConnected && usbDonglePermitted -> IrOutputMode.USB_DONGLE
                wifiHubConfigured -> IrOutputMode.WIFI_HUB
                flipperUsbConnected -> IrOutputMode.FLIPPER_USB
                usbDongleConnected -> IrOutputMode.USB_DONGLE
                else -> null
            }

            IrOutputMode.BUILT_IN -> if (builtInAvailable) IrOutputMode.BUILT_IN else null
            IrOutputMode.FLIPPER_BLE -> if (flipperBleAvailable) IrOutputMode.FLIPPER_BLE else null
            IrOutputMode.FLIPPER_USB -> if (flipperUsbConnected) IrOutputMode.FLIPPER_USB else null
            IrOutputMode.USB_DONGLE -> if (usbDongleConnected) IrOutputMode.USB_DONGLE else null
            IrOutputMode.WIFI_HUB -> if (wifiHubConfigured) IrOutputMode.WIFI_HUB else null
            IrOutputMode.AUDIO_JACK -> if (wiredAudioReady) IrOutputMode.AUDIO_JACK else null
        }

        internal fun resolveAutoFallbackAfterBleFailure(status: IrTransportStatus): IrOutputMode? = when {
            status.flipperUsbName != null && status.flipperUsbHasPermission -> IrOutputMode.FLIPPER_USB
            status.usbDongleName != null && status.usbDongleHasPermission -> IrOutputMode.USB_DONGLE
            status.wifiHub.isConfigured -> IrOutputMode.WIFI_HUB
            status.flipperUsbName != null -> IrOutputMode.FLIPPER_USB
            status.usbDongleName != null -> IrOutputMode.USB_DONGLE
            else -> null
        }
    }
}
