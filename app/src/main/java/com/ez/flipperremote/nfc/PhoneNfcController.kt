package com.ez.flipperremote.nfc

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.provider.Settings
import android.util.Log
import com.ez.flipperremote.FlipperRemoteApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

private const val TAG = "PhoneNfcController"
private const val NFC_RESTART_TIMEOUT_MS = 6_000L
private const val NFC_RESTART_POLL_MS = 150L

/**
 * Serializes broadcast notification state reads and notifier updates under one lock so a late HCE tap
 * or refresh cannot read an active state, stall while Stop clears the notification, and repost it.
 */
internal class BroadcastNotificationCoordinator(
    private val resolveSpec: (stopping: Boolean) -> NfcBroadcastNotificationSpec?,
    private val applySpec: (NfcBroadcastNotificationSpec?, repostIfActive: Boolean) -> Unit,
) {
    private val lock = Any()
    private var stopping: Boolean = false

    fun sync(stopping: Boolean? = null, repostIfActive: Boolean = false) {
        synchronized(lock) {
            if (stopping != null) this.stopping = stopping
            val spec = resolveSpec(this.stopping)
            applySpec(spec, repostIfActive)
        }
    }

    fun clearStopping() {
        synchronized(lock) {
            stopping = false
        }
    }

    fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }
}

class PhoneNfcController(private val context: Context) {
    private val rootController = RootNfcUidController(context)
    private val broadcastNotifier = NfcBroadcastNotifier(context)
    private val tagScanner = PhoneNfcTagScanner()
    private val serviceComponent = ComponentName(context, FlipperHostApduService::class.java)
    private val transitionMutex = Mutex()
    private val hardwareScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationCoordinator = BroadcastNotificationCoordinator(
        resolveSpec = { stopping ->
            val current = _state.value
            val rootActive = _capabilities.value.rootOverrideActive || current is PhoneNfcState.EmulatingRootUid
            val persisted = if (current !is PhoneNfcState.EmulatingRootUid && rootActive) {
                rootController.peekActiveOverrideCard()
            } else {
                null
            }
            resolveBroadcastNotificationSpec(
                nfcState = current,
                rootOverrideActive = rootActive,
                stopping = stopping,
                persistedCard = persisted,
            )
        },
        applySpec = { spec, repostIfActive ->
            broadcastNotifier.sync(spec)
            if (repostIfActive && spec != null) {
                broadcastNotifier.repostIfActive()
            }
        },
    )

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    private val _state = MutableStateFlow<PhoneNfcState>(PhoneNfcState.Idle())
    val state: StateFlow<PhoneNfcState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(PhoneNfcCapabilities(isLoaded = false))
    val capabilities: StateFlow<PhoneNfcCapabilities> = _capabilities.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _transitionStage = MutableStateFlow<String?>(null)
    val transitionStage: StateFlow<String?> = _transitionStage.asStateFlow()

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
        if (PhoneNfcRuntimeBridge.activeProcessor != null) {
            setPreferredHceService(enable = true)
        }
    }

    fun detachActivity(activity: Activity) {
        if (_isScanning.value) {
            tagScanner.stopScanning(activity)
            _isScanning.value = false
        }
        if (activityRef?.get() === activity) {
            setPreferredHceService(enable = false)
            activityRef = null
        }
    }

    suspend fun requestRootAccess(): Result<Unit> {
        val result = rootController.requestRootAccess()
        refreshCapabilitiesAsync()
        return result
    }

    suspend fun refreshCapabilitiesAsync(): PhoneNfcCapabilities = withContext(Dispatchers.IO) {
        transitionMutex.withLock {
            val caps = readCapabilities()
            _capabilities.value = caps
            if (caps.rootOverrideActive && _state.value is PhoneNfcState.Idle) {
                recoverRootOverrideStateLocked(caps)
            } else if (!caps.rootOverrideActive && _state.value is PhoneNfcState.Idle) {
                _state.value = PhoneNfcState.Idle(capabilities = caps)
            }
            syncBroadcastNotification(stopping = false)
            caps
        }
    }

    private suspend fun recoverRootOverrideStateLocked(caps: PhoneNfcCapabilities) {
        val persisted = rootController.readActiveOverrideCard() ?: return
        val app = context.applicationContext as? FlipperRemoteApp
        val recoveredProfile = if (app != null && persisted.id.isNotBlank()) {
            runCatching {
                val repo = app.libraryRepository
                val item = repo.items.value.firstOrNull { it.id == persisted.id }
                    ?: run {
                        repo.reload()
                        repo.items.value.firstOrNull { it.id == persisted.id }
                    }
                item?.let { repo.readContent(it) }?.let { raw ->
                    FlipperNfcCardParser.parse(id = persisted.id, title = item.title, content = raw)
                }
            }.getOrNull()
        } else {
            null
        } ?: NfcCardProfile(
            id = persisted.id,
            title = persisted.title.ifBlank { "NFC Card" },
            deviceType = "Static UID",
            uidHex = "",
        )
        if (persisted.keepIsoDepSak && recoveredProfile.uidHex.isNotBlank()) {
            PhoneNfcRuntimeBridge.onApduProcessed = null
            PhoneNfcRuntimeBridge.resetSessionTap()
            PhoneNfcRuntimeBridge.activeProcessor = Type4NdefApduProcessor.forCardProfile(recoveredProfile)
            setPreferredHceService(enable = true)
        }
        _state.value = PhoneNfcState.EmulatingRootUid(
            card = recoveredProfile,
            keepIsoDepSak = persisted.keepIsoDepSak,
            targetConfigPath = persisted.targetConfigPath,
        )
    }

    fun activeRootOverrideCardId(): String? {
        val current = _state.value
        if (current is PhoneNfcState.EmulatingRootUid) return current.card.id
        return rootController.peekActiveOverrideCard()?.id?.takeIf { it.isNotBlank() }
    }

    fun currentBroadcastNotificationSpec(): NfcBroadcastNotificationSpec? =
        broadcastNotifier.currentSpec()

    fun broadcastStartedAtMs(): Long =
        broadcastNotifier.currentStartedAtMs()

    internal fun currentBroadcastSessionGeneration(): Long =
        broadcastNotifier.currentSessionGeneration()

    fun refreshBroadcastNotification() {
        syncBroadcastNotification(stopping = null, repostIfActive = true)
    }

    fun peekOrphanBroadcastNotificationSpec(): NfcBroadcastNotificationSpec? =
        notificationCoordinator.withLock {
            val persisted = rootController.peekActiveOverrideCard() ?: return@withLock null
            val spec = resolveBroadcastNotificationSpec(
                nfcState = _state.value,
                rootOverrideActive = true,
                stopping = false,
                persistedCard = persisted,
            ) ?: return@withLock null
            broadcastNotifier.recordRecoveredSpec(spec)
            spec
        }

    fun recoverOrphanBroadcastNotificationSpec(): NfcBroadcastNotificationSpec? {
        if (!rootController.isOverrideActive()) return null
        val persisted = rootController.readActiveOverrideCard()
        return notificationCoordinator.withLock {
            val spec = resolveBroadcastNotificationSpec(
                nfcState = _state.value,
                rootOverrideActive = true,
                stopping = false,
                persistedCard = persisted,
            ) ?: return@withLock null
            broadcastNotifier.recordRecoveredSpec(spec)
            spec
        }
    }

    fun clearError() {
        _state.update { current ->
            if (current is PhoneNfcState.Error) {
                PhoneNfcState.Idle(capabilities = _capabilities.value)
            } else {
                current
            }
        }
    }

    fun startScanning(
        onScanned: (ScannedNfcCard) -> Unit,
        onError: (String) -> Unit,
    ) {
        val activity = activityRef?.get()
        if (activity == null) {
            onError("Bring RayPad to foreground to scan NFC")
            return
        }
        if (!transitionMutex.tryLock()) {
            onError("NFC state is changing; try again in a moment")
            return
        }
        try {
            if (_state.value is PhoneNfcState.EmulatingHce) {
                clearHceBridge()
                _state.value = PhoneNfcState.Idle(capabilities = _capabilities.value)
                syncBroadcastNotification(stopping = false)
            }
            val started = tagScanner.startScanning(
                activity = activity,
                onScanned = { card ->
                    tagScanner.stopScanning(activity)
                    _isScanning.value = false
                    onScanned(card)
                },
                onError = { err ->
                    tagScanner.stopScanning(activity)
                    _isScanning.value = false
                    onError(err)
                },
            )
            _isScanning.value = started
        } finally {
            transitionMutex.unlock()
        }
    }

    fun stopScanning() {
        tagScanner.stopScanning(activityRef?.get())
        _isScanning.value = false
    }

    suspend fun startHceEmulation(card: NfcCardProfile): Result<Unit> =
        hardwareScope.async { startHceEmulationInternal(card) }.await()

    private suspend fun startHceEmulationInternal(card: NfcCardProfile): Result<Unit> = transitionMutex.withLock {
        try {
            stopScanning()
            val hadRootOverride = _state.value is PhoneNfcState.EmulatingRootUid ||
                withContext(Dispatchers.IO) { rootController.isOverrideActive() }
            if (hadRootOverride) {
                val restored = restartingNfc(actionStage = "Restoring NFC") { rootController.restoreStockConfig() }
                if (restored.isFailure) {
                    return@withLock failWith(
                        restored.exceptionOrNull()?.message ?: "Could not restore stock NFC before starting HCE"
                    )
                }
            }
            _transitionStage.value = "Starting HCE"
            val caps = withContext(Dispatchers.IO) { readCapabilities() }
            if (!caps.hasNfcHardware || !caps.hasHceSupport) {
                return@withLock failWith("This phone does not support NFC Host Card Emulation")
            }
            if (!caps.isNfcEnabled) {
                return@withLock failWith("NFC is turned off")
            }
            val processor = Type4NdefApduProcessor.forCardProfile(card)
            PhoneNfcRuntimeBridge.resetSessionTap()
            PhoneNfcRuntimeBridge.activeProcessor = processor
            PhoneNfcRuntimeBridge.onApduProcessed = { apduHex, isNewSessionTap ->
                _state.update { current ->
                    if (current is PhoneNfcState.EmulatingHce && current.card.id == card.id) {
                        current.copy(
                            tapCount = if (isNewSessionTap) current.tapCount + 1 else current.tapCount,
                            lastApduHex = apduHex,
                        )
                    } else {
                        current
                    }
                }
                if (isNewSessionTap) {
                    notificationScope.launch {
                        syncBroadcastNotification()
                    }
                }
            }
            setPreferredHceService(enable = true)
            _state.value = PhoneNfcState.EmulatingHce(card = card)
            syncBroadcastNotification(stopping = false)
            Result.success(Unit)
        } finally {
            _transitionStage.value = null
        }
    }

    suspend fun startRootUidEmulation(
        card: NfcCardProfile,
        keepIsoDepSak: Boolean,
    ): Result<Unit> =
        hardwareScope.async { startRootUidEmulationInternal(card, keepIsoDepSak) }.await()

    private suspend fun startRootUidEmulationInternal(
        card: NfcCardProfile,
        keepIsoDepSak: Boolean,
    ): Result<Unit> = transitionMutex.withLock {
        try {
            stopScanning()
            val caps = withContext(Dispatchers.IO) { readCapabilities() }
            if (!caps.hasNfcHardware) {
                return@withLock failWith("NFC hardware not available on this phone")
            }
            restartingNfc(actionStage = "Patching NFC") { rootController.applyStaticUid(card, keepIsoDepSak) }.fold(
                onSuccess = { targetPath ->
                    withContext(NonCancellable) {
                        PhoneNfcRuntimeBridge.onApduProcessed = null
                        PhoneNfcRuntimeBridge.resetSessionTap()
                        if (keepIsoDepSak) {
                            PhoneNfcRuntimeBridge.activeProcessor = Type4NdefApduProcessor.forCardProfile(card)
                            setPreferredHceService(enable = true)
                        } else {
                            clearHceBridge()
                        }
                        _state.value = PhoneNfcState.EmulatingRootUid(
                            card = card,
                            keepIsoDepSak = keepIsoDepSak,
                            targetConfigPath = targetPath,
                        )
                        withContext(Dispatchers.IO) { readCapabilities() }
                        syncBroadcastNotification(stopping = false)
                    }
                    Result.success(Unit)
                },
                onFailure = { err ->
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { readCapabilities() }
                        failWith(err.message ?: "Could not broadcast card")
                    }
                },
            )
        } finally {
            _transitionStage.value = null
        }
    }

    suspend fun stopEmulation(): Result<Unit> =
        hardwareScope.async { stopEmulationInternal() }.await()

    private suspend fun stopEmulationInternal(): Result<Unit> = transitionMutex.withLock {
        try {
            val wasRoot = _state.value is PhoneNfcState.EmulatingRootUid ||
                withContext(Dispatchers.IO) { rootController.isOverrideActive() }
            if (wasRoot || _state.value is PhoneNfcState.EmulatingHce) {
                syncBroadcastNotification(stopping = true)
            }
            clearHceBridge()
            if (wasRoot) return@withLock restoreStockNfcConfigLocked()
            _state.value = PhoneNfcState.Idle(capabilities = withContext(Dispatchers.IO) { readCapabilities() })
            syncBroadcastNotification(stopping = false)
            Result.success(Unit)
        } finally {
            notificationCoordinator.clearStopping()
        }
    }

    suspend fun restoreStockNfcConfig(): Result<Unit> =
        hardwareScope.async { transitionMutex.withLock { restoreStockNfcConfigLocked() } }.await()

    private suspend fun restoreStockNfcConfigLocked(): Result<Unit> {
        try {
            syncBroadcastNotification(stopping = true)
            clearHceBridge()
            return restartingNfc(actionStage = "Restoring NFC") { rootController.restoreStockConfig() }.fold(
                onSuccess = {
                    _state.value = PhoneNfcState.Idle(
                        capabilities = withContext(Dispatchers.IO) { readCapabilities() },
                        statusMessage = "Stopped broadcasting",
                    )
                    syncBroadcastNotification(stopping = false)
                    Result.success(Unit)
                },
                onFailure = { err ->
                    withContext(Dispatchers.IO) { readCapabilities() }
                    failWith(err.message ?: "Could not stop broadcast")
                },
            )
        } finally {
            notificationCoordinator.clearStopping()
            _transitionStage.value = null
        }
    }

    private fun syncBroadcastNotification(
        stopping: Boolean? = null,
        repostIfActive: Boolean = false,
    ) {
        notificationCoordinator.sync(stopping = stopping, repostIfActive = repostIfActive)
    }

    /**
     * Root config changes kill the NFC stack. Wait until it is back on, so capabilities read
     * afterwards do not report NFC off mid-restart.
     */
    private suspend fun <T> restartingNfc(
        actionStage: String,
        block: suspend () -> T,
    ): T {
        val adapter = NfcAdapter.getDefaultAdapter(context)
        val wasEnabled = adapter?.isEnabled == true
        _transitionStage.value = actionStage
        val result = block()
        if (adapter != null && wasEnabled) {
            _transitionStage.value = "Restarting NFC"
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(NFC_RESTART_TIMEOUT_MS) {
                    while (!runCatching { adapter.isEnabled }.getOrDefault(false)) delay(NFC_RESTART_POLL_MS)
                }
            }
        }
        return result
    }

    private fun clearHceBridge() {
        PhoneNfcRuntimeBridge.activeProcessor = null
        PhoneNfcRuntimeBridge.onApduProcessed = null
        PhoneNfcRuntimeBridge.resetSessionTap()
        setPreferredHceService(enable = false)
    }

    private fun setPreferredHceService(enable: Boolean) {
        val activity = activityRef?.get() ?: return
        val adapter = NfcAdapter.getDefaultAdapter(context) ?: return
        val ce = runCatching { CardEmulation.getInstance(adapter) }.getOrNull() ?: return
        runCatching {
            val ok = if (enable) {
                ce.setPreferredService(activity, serviceComponent)
            } else {
                ce.unsetPreferredService(activity)
            }
            if (!ok) Log.w(TAG, "setPreferredService($enable) returned false")
        }
    }

    private fun readCapabilities(): PhoneNfcCapabilities {
        val pm = context.packageManager
        val adapter = NfcAdapter.getDefaultAdapter(context)
        val caps = PhoneNfcCapabilities(
            hasNfcHardware = adapter != null && pm.hasSystemFeature(PackageManager.FEATURE_NFC),
            isNfcEnabled = adapter?.isEnabled == true,
            hasHceSupport = pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION),
            hasSuBinary = rootController.hasSuBinary(),
            rootOverrideActive = rootController.isOverrideActive(),
            offHostWalletBlockingHce = detectOffHostWalletBlockingHce(),
            isLoaded = true,
        )
        _capabilities.value = caps
        return caps
    }

    private fun detectOffHostWalletBlockingHce(): String? {
        val defaultWallet = runCatching {
            Settings.Secure.getString(context.contentResolver, "nfc_payment_default_component")
        }.getOrNull().orEmpty()
        return when {
            defaultWallet.contains("ESEWalletDummyService", ignoreCase = true) -> "Mi Wallet (eSE)"
            defaultWallet.contains("SIMWalletDummyService", ignoreCase = true) -> "SIM Wallet"
            else -> null
        }
    }

    private fun failWith(message: String): Result<Unit> {
        // The error replaces the HCE card on screen, so that card must also stop answering readers.
        if (_state.value is PhoneNfcState.EmulatingHce) clearHceBridge()
        _state.value = PhoneNfcState.Error(message)
        syncBroadcastNotification(stopping = false)
        return Result.failure(IllegalStateException(message))
    }
}
