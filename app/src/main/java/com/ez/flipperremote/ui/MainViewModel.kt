package com.ez.flipperremote.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.HapticCue
import com.ez.flipperremote.VibrationConfig
import com.ez.flipperremote.VibrationStyle
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.catalog.ButtonRole
import com.ez.flipperremote.catalog.ButtonSignalQuery
import com.ez.flipperremote.catalog.CatalogBrandSummary
import com.ez.flipperremote.catalog.CatalogDisplayItem
import com.ez.flipperremote.catalog.CatalogSource
import com.ez.flipperremote.catalog.IrdbCategorySummary
import com.ez.flipperremote.catalog.IrdbPackProgress
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.MatchReport
import com.ez.flipperremote.catalog.ParsedCatalogQuery
import com.ez.flipperremote.catalog.SignalPivotReport
import com.ez.flipperremote.flipper.OfficialFlipperStatus
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.external.IrOutputMode
import com.ez.flipperremote.ir.external.IrTransportStatus
import com.ez.flipperremote.ir.external.WifiHubConfig
import com.ez.flipperremote.ir.external.WifiHubType
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.recovery.DraftButton
import com.ez.flipperremote.recovery.IrScanProtocol
import com.ez.flipperremote.storage.openTruncatingOutputStream
import com.ez.flipperremote.storage.reportingStorageFailures
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import com.ez.flipperremote.subghz.SubGhzTemplateSlot
import com.ez.flipperremote.tile.HyperOsLockScreenShortcut
import com.ez.flipperremote.tile.LockScreenShortcutStatus
import com.ez.flipperremote.tile.QuickSettingsTileHelper
import com.ez.flipperremote.ui.theme.AppThemeMode
import com.ez.flipperremote.widget.HomeLauncherFamily
import com.ez.flipperremote.widget.HomeScreenWidgetPinHelper
import com.ez.flipperremote.widget.MiuiShortcutPermissionState
import com.ez.flipperremote.widget.QuickIrWidgetProvider
import com.ez.flipperremote.widget.RemotePadWidgetProvider
import com.ez.flipperremote.widget.WidgetPinOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class ShortcutPermissionPrompt(
    val targetLabel: String,
)

enum class RecoverySection(val label: String) {
    SIBLINGS("Similar"),
    SCANNER("Try codes"),
    COMPOSER("Kept"),
}

@Immutable
data class ActionFeedback(
    val message: String,
    val isSuccess: Boolean = true,
)

@Immutable
data class ActiveRemoteDetail(
    val item: SavedItem,
    val signals: List<IrSignal>,
    val showRawList: Boolean = false,
    val acFamily: AcProtocolFamily? = null,
    val acState: AcState = AcState(),
    val acTxCount: Int = 0,
)

@Immutable
data class HomeCatalogSuggestion(
    val query: String = "",
    val items: List<CatalogDisplayItem> = emptyList(),
    val totalMatchedCount: Int = 0,
)

@Immutable
data class IrdbUiState(
    val loading: Boolean = false,
    val totalCount: Int = 0,
    val sources: List<CatalogSource> = emptyList(),
    val selectedSourceId: Int? = null,
    val categories: List<IrdbCategorySummary> = emptyList(),
    val selectedCategory: String? = null,
    val selectedCategoryGroup: Set<String>? = null,
    val selectedCategoryLabel: String? = null,
    val selectedBrand: String? = null,
    val brands: List<CatalogBrandSummary> = emptyList(),
    val protocolFilter: String? = null,
    val rawOnlyFilter: Boolean = false,
    val includeConverted: Boolean = false,
    val cachedOnlyFilter: Boolean = false,
    val dedupMirrors: Boolean = true,
    val cachedUniqueKeys: Set<String> = emptySet(),
    val quickBlastingKey: String? = null,
    val query: String = "",
    val parsedQuery: ParsedCatalogQuery = ParsedCatalogQuery(),
    val results: List<CatalogDisplayItem> = emptyList(),
    val totalMatchedCount: Int = 0,
    val excludedConvertedCount: Int = 0,
    val previewEntry: IrdbRemoteEntry? = null,
    val previewIndex: Int = -1,
    val previewSignals: List<IrSignal> = emptyList(),
    val previewRawContent: String? = null,
    val previewLoading: Boolean = false,
    val previewAcState: AcState = AcState(),
    val previewShowCodes: Boolean = false,
    val previewConfirmedWorkingKeys: Set<String> = emptySet(),
    val previewIrPulseTick: Int = 0,
    val packProgress: IrdbPackProgress? = null,
)

@Immutable
data class MatchUiState(
    val sourceLabel: String = "No capture loaded",
    val capturedSignals: List<IrSignal> = emptyList(),
    val sourceFilter: Int? = null,
    val sources: List<CatalogSource> = emptyList(),
    val catalogTotalCount: Int = 0,
    val matching: Boolean = false,
    val report: MatchReport = MatchReport(),
    val pivotMode: Boolean = false,
    val pivotQueries: List<ButtonSignalQuery> = emptyList(),
    val pivotSourceSignals: List<IrSignal> = emptyList(),
    val pivotExcludeUniqueKey: String? = null,
    val pivotSourceSavedItemId: String? = null,
    val pivotSourceSavedTitle: String? = null,
    val pivotCategoryFilter: String? = null,
    val pivotRoleFilter: ButtonRole? = null,
    val pivotReport: SignalPivotReport = SignalPivotReport(),
    val previewEntry: IrdbRemoteEntry? = null,
    val previewIndex: Int = -1,
    val previewSignals: List<IrSignal> = emptyList(),
    val previewRawContent: String? = null,
    val previewLoading: Boolean = false,
    val previewMatchedNames: Map<String, List<String>> = emptyMap(),
)

@Immutable
data class SubGhzTemplateRequest(
    val initialTemplateId: String = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID,
    val suggestedName: String = "",
    val clonedSlots: List<SubGhzTemplateSlot> = emptyList(),
    val clonedLabel: String? = null,
)

@Immutable
data class RecoveryUiState(
    val sourceItemId: String? = null,
    val sourceLabel: String = "Blank recovery session",
    val section: RecoverySection = RecoverySection.SIBLINGS,
    val protocol: IrScanProtocol = IrScanProtocol.NEC,
    val addressInput: String = IrScanProtocol.NEC.defaultAddress,
    val currentCommand: Int = 0x00,
    val isAutoScanning: Boolean = false,
    val siblings: List<IrdbRemoteEntry> = emptyList(),
    val selectedSibling: IrdbRemoteEntry? = null,
    val siblingSignals: List<IrSignal> = emptyList(),
    val loadingSibling: Boolean = false,
    val draftButtons: List<DraftButton> = emptyList(),
    val saveName: String = "Recovered_Remote",
    val saveRoom: String? = null,
)

@Stable
class MainViewModel(
    private val app: FlipperRemoteApp,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private data class LibrarySnapshot(
        val items: List<SavedItem>,
        val shells: List<SubGhzRemoteShell>,
        val templates: List<SubGhzRemoteTemplate>,
        val initialLoaded: Boolean,
    )

    private val library get() = app.libraryRepository
    private val haptics get() = app.haptics
    private val ir get() = app.irTransmitter
    private val externalIr get() = app.externalIrRouter
    private val irdb get() = app.irdbRepository
    private val nfc get() = app.nfcController
    private val bridge get() = app.officialFlipperBridge
    private val miRemote get() = app.miRemoteImporter

    private val appIconMutex = Mutex()
    private val appIconGen = AtomicLong(0L)
    private var refreshEnvJob: Job? = null

    private var lastWidgetSignature: String? = null
    private var lastWidgetNfcSignature: String? = null
    private var pendingOpenItemId: String? = null
    private var pendingOpenFobKey: String? = null
    private var pendingHandoffItemId: String? = null

    val hasPhoneIr: Boolean get() = ir.hasIrEmitter
    val irTxPulseCount: StateFlow<Long> get() = ir.txPulseCount
    val themeMode: StateFlow<AppThemeMode> get() = app.themePreferences.mode
    val vibrationConfig: StateFlow<VibrationConfig> get() = haptics.config
    val irTransportStatus: StateFlow<IrTransportStatus> get() = externalIr.status
    private val _irHubDiscoverBusy = MutableStateFlow(false)
    val irHubDiscoverBusy: StateFlow<Boolean> = _irHubDiscoverBusy.asStateFlow()
    val presetRooms: List<String> get() = library.presetRooms
    val items: StateFlow<List<SavedItem>> get() = library.items

    private val _backStack = MutableStateFlow(
        AppBackStack.fromSavedStateList(savedStateHandle.get<List<String>>(KEY_BACK_STACK)),
    )
    val backStack: StateFlow<AppBackStack> = _backStack.asStateFlow()

    private val uiPrefs by lazy {
        app.getSharedPreferences("flipper_remote_ui_prefs", Context.MODE_PRIVATE)
    }

    private val _deviceListNavMode = MutableStateFlow(
        DeviceListNavMode.fromStored(uiPrefs.getString("device_list_nav_mode", null)),
    )
    val deviceListNavMode: StateFlow<DeviceListNavMode> = _deviceListNavMode.asStateFlow()

    private val _deviceDockPosition = MutableStateFlow(
        DeviceDockPosition.fromStored(uiPrefs.getString("device_dock_position", null), default = DeviceDockPosition.TOP),
    )
    val deviceDockPosition: StateFlow<DeviceDockPosition> = _deviceDockPosition.asStateFlow()

    private val _deviceQuickNavPosition = MutableStateFlow(
        DeviceDockPosition.fromStored(uiPrefs.getString("device_quick_nav_position", null)),
    )
    val deviceQuickNavPosition: StateFlow<DeviceDockPosition> = _deviceQuickNavPosition.asStateFlow()

    private val _deviceListAnchor = MutableStateFlow(
        DeviceListAnchor.fromStored(uiPrefs.getString("device_list_anchor", null)),
    )
    val deviceListAnchor: StateFlow<DeviceListAnchor> = _deviceListAnchor.asStateFlow()

    private val _officialStatus = MutableStateFlow(OfficialFlipperStatus())
    val officialStatus: StateFlow<OfficialFlipperStatus> = _officialStatus.asStateFlow()

    private val _pullBusy = MutableStateFlow(false)
    val pullBusy: StateFlow<Boolean> = _pullBusy.asStateFlow()

    private val _miRemoteCanImport = MutableStateFlow(false)
    val miRemoteCanImport: StateFlow<Boolean> = _miRemoteCanImport.asStateFlow()

    private val _miImportBusy = MutableStateFlow(false)
    val miImportBusy: StateFlow<Boolean> = _miImportBusy.asStateFlow()

    private val _rootRequestBusy = MutableStateFlow(false)
    val rootRequestBusy: StateFlow<Boolean> = _rootRequestBusy.asStateFlow()

    private val _backupBusy = MutableStateFlow(false)
    val backupBusy: StateFlow<Boolean> = _backupBusy.asStateFlow()

    private val _activeAppIcon = MutableStateFlow(AppIconOption.REMOTE)
    val activeAppIcon: StateFlow<AppIconOption> = _activeAppIcon.asStateFlow()

    private val _lockScreenShortcut = MutableStateFlow(LockScreenShortcutStatus())
    val lockScreenShortcut: StateFlow<LockScreenShortcutStatus> = _lockScreenShortcut.asStateFlow()

    private val _lockScreenShortcutBusy = MutableStateFlow(false)
    val lockScreenShortcutBusy: StateFlow<Boolean> = _lockScreenShortcutBusy.asStateFlow()

    private val _shortcutPermissionPrompt = MutableStateFlow<ShortcutPermissionPrompt?>(null)
    val shortcutPermissionPrompt: StateFlow<ShortcutPermissionPrompt?> = _shortcutPermissionPrompt.asStateFlow()

    private val pinLabelsByToken = ConcurrentHashMap<String, String>()
    private var pendingShortcutPinAction: ((suppressPermissionDialog: Boolean) -> Unit)? = null
    private var awaitingShortcutPermissionReturn = false

    private val _messages = MutableSharedFlow<ActionFeedback>(extraBufferCapacity = 16)
    val messages: SharedFlow<ActionFeedback> = _messages.asSharedFlow()

    private val _initialLibraryLoaded = MutableStateFlow(false)
    val initialLibraryLoaded: StateFlow<Boolean> = _initialLibraryLoaded.asStateFlow()

    private val editScope = viewModelScope.reportingStorageFailures { emitError("Could not save changes") }

    val devices: DeviceSessionCoordinator = DeviceSessionCoordinator(
        app = app,
        scope = editScope,
        hasOfficialSu = { _officialStatus.value.hasSuBinary },
        pushRoute = ::pushRouteInternal,
        finishSetupTo = ::finishSetupToInternal,
        removeRoutesMatching = ::removeRoutesMatchingInternal,
        replaceFobRouteKey = ::replaceFobRouteKey,
        sendItemToOfficialFlipper = ::sendItemToOfficialFlipper,
        emit = ::emit,
        emitError = ::emitError,
    )

    val catalog: CatalogCoordinator = CatalogCoordinator(
        app = app,
        scope = editScope,
        pushRoute = ::pushRouteInternal,
        finishSetupTo = ::finishSetupToInternal,
        onSavedRemote = { saved, seededAc, sendToFlipper ->
            if (seededAc != null) devices.seedAcState(saved.id, seededAc)
            devices.loadRemoteDetail(saved)
            if (sendToFlipper) sendItemToOfficialFlipper(saved)
        },
        emit = ::emit,
        emitError = ::emitError,
    )

    val matchRecovery: MatchRecoveryCoordinator = MatchRecoveryCoordinator(
        app = app,
        scope = editScope,
        pullBusyFlow = _pullBusy,
        catalogState = { catalog.irdbUi.value },
        pushRoute = ::pushRouteInternal,
        popRoute = ::popRouteInternal,
        finishSetupTo = ::finishSetupToInternal,
        popToOrFinishTo = ::popToOrFinishToInternal,
        onRemoteSavedOrUpdated = { saved, sendToFlipper ->
            devices.loadRemoteDetail(saved)
            if (sendToFlipper) sendItemToOfficialFlipper(saved)
        },
        emit = ::emit,
        emitError = ::emitError,
    )

    init {
        viewModelScope.launch {
            HomeScreenWidgetPinHelper.lateConfirmations.collect { event ->
                val label = event.token?.let { pinLabelsByToken.remove(it) } ?: return@collect
                emit("Added $label to Home screen")
            }
        }
        viewModelScope.launch {
            combine(
                library.items,
                library.subGhzShells,
                library.subGhzTemplates,
                _initialLibraryLoaded,
            ) { list, shells, templates, loaded ->
                LibrarySnapshot(list, shells, templates, loaded)
            }.collect { (list, shells, templates, loaded) ->
                if (!loaded && list.isEmpty() && shells.isEmpty()) return@collect
                val (groups, _) = devices.onLibraryStateChanged(list, shells, templates)
                pendingOpenItemId?.let { targetId ->
                    val match = list.firstOrNull { it.id == targetId }
                    if (match != null) {
                        pendingOpenItemId = null
                        openItemFromExternal(match)
                    } else if (loaded) {
                        pendingOpenItemId = null
                    }
                }
                pendingOpenFobKey?.let { targetKey ->
                    if (groups.any { it.groupKey == targetKey }) {
                        pendingOpenFobKey = null
                        finishSetupToInternal(AppRoute.Fob(targetKey))
                    } else if (loaded) {
                        pendingOpenFobKey = null
                    }
                }
                pendingHandoffItemId?.let { targetId ->
                    val match = list.firstOrNull { it.id == targetId }
                    if (match != null) {
                        pendingHandoffItemId = null
                        sendItemToOfficialFlipper(match)
                    } else if (loaded) {
                        pendingHandoffItemId = null
                    }
                }
                if (loaded) {
                    syncRouteStateIfNeeded(_backStack.value.current)
                }
                withContext(Dispatchers.IO) {
                    val widgetSig = list
                        .asSequence()
                        .map {
                            "${it.id}:${it.title}:${it.isPinned}:${it.room}:${it.category}:${it.subGhzGroup}:" +
                                "${it.imagePath}:${it.buttonCount}:${it.hasPowerSignal}:${it.acFamily}:${it.subtitleDetail}:" +
                                "${it.lastAcState?.power}:${it.lastAcState?.tempC}:${it.lastAcState?.tempHalf}:${it.lastAcState?.mode}"
                        }
                        .joinToString("|") + "||" + shells.joinToString("|") { "${it.name}:${it.pinned}:${it.imageFileName}" }
                    if (widgetSig != lastWidgetSignature) {
                        val hadPrev = lastWidgetSignature != null
                        lastWidgetSignature = widgetSig
                        if (hadPrev || list.isNotEmpty() || shells.isNotEmpty()) {
                            QuickIrWidgetProvider.requestUpdate(app)
                            RemotePadWidgetProvider.requestUpdate(app)
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            nfc.state.collect { state ->
                val nfcSig = when (state) {
                    is PhoneNfcState.EmulatingHce -> "hce:${state.card.id}"
                    is PhoneNfcState.EmulatingRootUid -> "root:${state.card.id}"
                    else -> "idle"
                }
                if (nfcSig != lastWidgetNfcSignature) {
                    val hadPrev = lastWidgetNfcSignature != null
                    lastWidgetNfcSignature = nfcSig
                    if (hadPrev) {
                        withContext(Dispatchers.IO) {
                            QuickIrWidgetProvider.requestUpdate(app)
                            RemotePadWidgetProvider.requestUpdate(app)
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            val migrated = bridge.migrateLegacyForkDatabaseIfPresent(library)
            library.reload()
            devices.syncSubGhzGroups(
                library.items.value,
                library.subGhzShells.value,
                library.subGhzTemplates.value,
            )
            _initialLibraryLoaded.value = true
            if (migrated > 0) {
                emit("Migrated $migrated synced Flipper key${if (migrated == 1) "" else "s"} from previous build")
            }
        }
        syncRouteStateIfNeeded(_backStack.value.current)
    }

    fun onAppBackgrounded() {
        ir.stopContinuous()
        catalog.onAppBackgrounded()
        matchRecovery.stopAutoScan()
        externalIr.onAppBackgrounded()
    }

    fun onAppStopped() {
        matchRecovery.stopUsbCaptureIfListening()
    }

    override fun onCleared() {
        ir.stopContinuous()
        matchRecovery.stopUsbCapture()
        matchRecovery.stopAutoScan()
        catalog.cancelIrdbPackDownload()
        nfc.stopScanning()
        devices.close()
        super.onCleared()
    }

    fun refreshEnvironment() {
        maybeRetryPendingShortcutPin()
        val iconGenBefore = appIconGen.get()
        refreshEnvJob?.cancel()
        refreshEnvJob = viewModelScope.launch(Dispatchers.IO) {
            delay(150L)
            if (!isActive) return@launch
            val status = bridge.getStatus()
            _officialStatus.value = status
            _miRemoteCanImport.value = miRemote.isMiRemoteInstalled()
            appIconMutex.withLock {
                if (appIconGen.get() == iconGenBefore) {
                    val active = AppIconManager.getActiveIcon(app)
                    if (appIconGen.get() == iconGenBefore) {
                        _activeAppIcon.value = active
                    }
                }
            }
            _lockScreenShortcut.value = HyperOsLockScreenShortcut.readStatus(app, hasRoot = status.hasSuBinary)
            nfc.refreshCapabilitiesAsync()
            externalIr.refreshStatus()
        }
    }

    fun refreshIrTransportStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            externalIr.refreshStatus()
        }
    }

    fun setIrOutputMode(mode: IrOutputMode) {
        viewModelScope.launch(Dispatchers.IO) {
            val st = externalIr.setOutputMode(mode)
            emit("IR output: ${st.activeSummary}")
        }
    }

    fun setWifiHubConfig(config: WifiHubConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val st = externalIr.setWifiHubConfig(config)
            if (config.isConfigured) {
                emit("Saved ${config.type.label} hub (${config.host.trim()})")
            } else {
                emit("Cleared Wi-Fi IR hub")
            }
            if (st.selectedMode != IrOutputMode.WIFI_HUB && st.resolvedMode == IrOutputMode.WIFI_HUB) {
                emit("Active IR: ${st.activeSummary}")
            }
        }
    }

    fun discoverBroadLinkHub() {
        if (_irHubDiscoverBusy.value) return
        viewModelScope.launch {
            _irHubDiscoverBusy.value = true
            try {
                externalIr.discoverBroadLinkHubs().fold(
                    onSuccess = { hubs ->
                        val first = hubs.firstOrNull()
                        if (first == null) {
                            emitError("No BroadLink hub found on local Wi-Fi")
                        } else {
                            val cfg = WifiHubConfig(
                                type = WifiHubType.BROADLINK,
                                host = first.host,
                                macHex = first.macHex,
                                deviceTypeHex = first.deviceTypeHex,
                            )
                            externalIr.setWifiHubConfig(cfg)
                            emit("Found ${first.name} at ${first.host}")
                        }
                    },
                    onFailure = { err -> emitError(err.message ?: "BroadLink LAN scan failed") },
                )
            } finally {
                _irHubDiscoverBusy.value = false
            }
        }
    }

    fun requestUsbIrPermission() {
        val requested = externalIr.requestUsbPermission()
        if (!requested) {
            emitError("No Flipper or USB-C IR dongle attached")
        }
    }

    fun onBluetoothPermissionResult(granted: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val st = externalIr.refreshStatus()
            if (granted) {
                emit("IR output: ${st.activeSummary}")
            } else {
                emitError("Bluetooth permission denied")
            }
        }
    }

    fun testIrOutput() {
        viewModelScope.launch(Dispatchers.IO) {
            val testSignal = IrSignal.Parsed(
                name = "Test",
                protocol = "NEC",
                address = "00 00 00 00",
                command = "00 00 00 00",
            )
            ir.transmitOnce(testSignal, haptic = true).fold(
                onSuccess = { emit("Sent test IR pulse via ${externalIr.status.value.activeSummary}") },
                onFailure = { err -> emitError(err.message ?: "IR transmit failed") },
            )
        }
    }

    // --- Navigation ---

    private fun updateBackStack(transform: (AppBackStack) -> AppBackStack): AppBackStack {
        var next = _backStack.value
        _backStack.update { cur ->
            next = transform(cur)
            next
        }
        savedStateHandle[KEY_BACK_STACK] = next.toSavedStateList()
        return next
    }

    private fun syncRouteStateIfNeeded(route: AppRoute) {
        when (route) {
            is AppRoute.Remote -> devices.syncActiveRemoteForRoute(route.itemId)
            AppRoute.FindRemote -> catalog.ensureIndexLoaded()
            AppRoute.IdentifyRemote -> matchRecovery.ensureIdentifyCatalogLoaded()
            AppRoute.Repair -> matchRecovery.ensureRecoveryInitialized()
            else -> Unit
        }
    }

    internal fun syncActiveRemoteForRoute(itemId: String) {
        val current = _backStack.value.current
        if (current is AppRoute.Remote && current.itemId == itemId) {
            devices.syncActiveRemoteForRoute(itemId)
        }
    }

    fun navigateBack() {
        val current = _backStack.value.current
        if (current == AppRoute.FindRemote && catalog.irdbUi.value.previewEntry != null) {
            catalog.closeIrdbPreview()
            return
        }
        if (current == AppRoute.IdentifyRemote && matchRecovery.matchUi.value.previewEntry != null) {
            matchRecovery.closeMatchPreview()
            return
        }
        if (current == AppRoute.IdentifyRemote && matchRecovery.consumePivotBackOnIdentify()) {
            return
        }
        catalog.cancelPendingOpenEntry()
        matchRecovery.cancelPendingRecoveryOpen()
        stopHardwareForRoute(current)
        val nextStack = updateBackStack { it.pop() }
        syncRouteStateIfNeeded(nextStack.current)
    }

    internal fun pruneOrphanedRoute(route: AppRoute) {
        removeRoutesMatchingInternal { it == route }
    }

    private fun stopHardwareForRoute(route: AppRoute) {
        ir.stopContinuous()
        when (route) {
            AppRoute.FindRemote -> catalog.onLeaveFindRemote()
            AppRoute.Repair -> matchRecovery.onLeaveRepair()
            AppRoute.IdentifyRemote -> matchRecovery.onLeaveIdentifyRemote()
            AppRoute.ScanCard -> nfc.stopScanning()
            is AppRoute.Fob -> devices.clearPendingSubGhzSlotImport()
            else -> Unit
        }
    }

    private fun pushRouteInternal(route: AppRoute) {
        val prev = _backStack.value.current
        if (route != AppRoute.FindRemote) catalog.cancelPendingOpenEntry()
        if (route != AppRoute.Repair) matchRecovery.cancelPendingRecoveryOpen()
        if (prev != route) stopHardwareForRoute(prev)
        updateBackStack { it.push(route) }
    }

    private fun pushOrPopToInternal(route: AppRoute) {
        val prev = _backStack.value.current
        if (route != AppRoute.FindRemote) catalog.cancelPendingOpenEntry()
        if (route != AppRoute.Repair) matchRecovery.cancelPendingRecoveryOpen()
        if (prev != route) stopHardwareForRoute(prev)
        val nextStack = updateBackStack { it.pushOrPopTo(route) }
        syncRouteStateIfNeeded(nextStack.current)
    }

    private fun popRouteInternal() {
        val prev = _backStack.value.current
        stopHardwareForRoute(prev)
        val nextStack = updateBackStack { it.pop() }
        syncRouteStateIfNeeded(nextStack.current)
    }

    private fun finishSetupToInternal(route: AppRoute) {
        val prev = _backStack.value.current
        if (route != AppRoute.FindRemote) catalog.cancelPendingOpenEntry()
        if (route != AppRoute.Repair) matchRecovery.cancelPendingRecoveryOpen()
        if (prev != route) stopHardwareForRoute(prev)
        val nextStack = updateBackStack { it.finishSetupTo(route) }
        syncRouteStateIfNeeded(nextStack.current)
    }

    private fun popToOrFinishToInternal(route: AppRoute) {
        val prev = _backStack.value.current
        if (route != AppRoute.FindRemote) catalog.cancelPendingOpenEntry()
        if (route != AppRoute.Repair) matchRecovery.cancelPendingRecoveryOpen()
        if (prev != route) stopHardwareForRoute(prev)
        val nextStack = updateBackStack { it.popToOrFinishTo(route) }
        syncRouteStateIfNeeded(nextStack.current)
    }

    private fun removeRoutesMatchingInternal(pred: (AppRoute) -> Boolean) {
        val prev = _backStack.value.current
        val nextStack = updateBackStack { it.removeAll(pred) }
        if (nextStack.current != prev) {
            stopHardwareForRoute(prev)
            syncRouteStateIfNeeded(nextStack.current)
        }
    }

    fun openSettings() {
        pushOrPopToInternal(AppRoute.Settings)
    }

    fun openCardById(cardId: String) {
        pushOrPopToInternal(AppRoute.Card(cardId))
    }

    fun openItemById(id: String) {
        pendingOpenFobKey = null
        pendingHandoffItemId = null
        val match = library.items.value.firstOrNull { it.id == id }
        if (match != null) {
            pendingOpenItemId = null
            openItemFromExternal(match)
        } else if (!_initialLibraryLoaded.value) {
            pendingOpenItemId = id
        } else {
            pendingOpenItemId = null
        }
    }

    private fun openItemFromExternal(item: SavedItem) {
        val target = when (item.kind) {
            ItemKind.IR -> AppRoute.Remote(item.id)
            ItemKind.NFC -> AppRoute.Card(item.id)
            ItemKind.RFID -> AppRoute.RfidKey(item.id)
            ItemKind.SUB_GHZ, ItemKind.I_BUTTON -> AppRoute.FlipperKey(item.id)
        }
        finishSetupToInternal(target)
    }

    fun handoffItemById(id: String) {
        pendingOpenItemId = null
        pendingOpenFobKey = null
        val match = library.items.value.firstOrNull { it.id == id }
        if (match != null) {
            pendingHandoffItemId = null
            sendItemToOfficialFlipper(match)
        } else if (!_initialLibraryLoaded.value) {
            pendingHandoffItemId = id
        } else {
            pendingHandoffItemId = null
        }
    }

    fun openItem(item: SavedItem) {
        when (item.kind) {
            ItemKind.IR -> {
                devices.loadRemoteDetail(item)
                pushRouteInternal(AppRoute.Remote(item.id))
            }

            ItemKind.NFC -> pushRouteInternal(AppRoute.Card(item.id))
            ItemKind.RFID -> pushRouteInternal(AppRoute.RfidKey(item.id))
            ItemKind.SUB_GHZ, ItemKind.I_BUTTON -> pushRouteInternal(AppRoute.FlipperKey(item.id))
        }
    }

    fun openSubGhzGroup(group: SubGhzRemoteGroup) {
        pushRouteInternal(AppRoute.Fob(group.groupKey))
    }

    fun openSubGhzGroupByKey(groupKey: String) {
        pendingOpenItemId = null
        pendingHandoffItemId = null
        val (groups, _) = devices.syncSubGhzGroups(
            library.items.value,
            library.subGhzShells.value,
            library.subGhzTemplates.value,
        )
        if (groups.any { it.groupKey == groupKey }) {
            pendingOpenFobKey = null
            finishSetupToInternal(AppRoute.Fob(groupKey))
        } else if (!_initialLibraryLoaded.value) {
            pendingOpenFobKey = groupKey
        } else {
            pendingOpenFobKey = null
        }
    }

    private fun replaceFobRouteKey(oldKey: String, newKey: String) {
        updateBackStack { stack ->
            stack.copy(
                entries = stack.entries.map { route ->
                    if (route is AppRoute.Fob && route.groupKey == oldKey) AppRoute.Fob(newKey) else route
                },
            )
        }
    }

    // --- App Preferences, Widgets, Tiles, & Icons ---

    fun setThemeMode(mode: AppThemeMode) {
        app.themePreferences.setMode(mode)
    }

    fun setDeviceListNavMode(mode: DeviceListNavMode) {
        _deviceListNavMode.value = mode
        uiPrefs.edit().putString("device_list_nav_mode", mode.name).apply()
    }

    fun setDeviceDockPosition(position: DeviceDockPosition) {
        _deviceDockPosition.value = position
        uiPrefs.edit().putString("device_dock_position", position.name).apply()
    }

    fun setDeviceQuickNavPosition(position: DeviceDockPosition) {
        _deviceQuickNavPosition.value = position
        uiPrefs.edit().putString("device_quick_nav_position", position.name).apply()
    }

    fun setDeviceListAnchor(anchor: DeviceListAnchor) {
        _deviceListAnchor.value = anchor
        uiPrefs.edit().putString("device_list_anchor", anchor.name).apply()
    }

    fun setVibrationEnabled(enabled: Boolean) {
        haptics.setEnabled(enabled, preview = true)
    }

    fun setVibrationStyle(style: VibrationStyle) {
        haptics.setStyle(style, preview = true)
    }

    fun setVibrationDurationMs(durationMs: Int, preview: Boolean = false) {
        haptics.setCustomDurationMs(durationMs, preview = preview)
    }

    fun setVibrationAmplitude(amplitude: Int, preview: Boolean = false) {
        haptics.setCustomAmplitude(amplitude, preview = preview)
    }

    fun testVibration() {
        haptics.testCurrent()
    }

    fun selectAppIcon(option: AppIconOption) {
        if (_activeAppIcon.value == option && !appIconMutex.isLocked) return
        val reqGen = appIconGen.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) {
            appIconMutex.withLock {
                if (appIconGen.get() != reqGen) return@withLock
                if (_activeAppIcon.value == option) return@withLock
                AppIconManager.setActiveIcon(app, option).fold(
                    onSuccess = { selected ->
                        _activeAppIcon.value = selected
                        _lockScreenShortcut.value = HyperOsLockScreenShortcut.syncActiveIconIfPinnedRoot(
                            context = app,
                            activeIcon = selected,
                            hasRoot = _officialStatus.value.hasSuBinary,
                        )
                        emit("App icon set to ${selected.label}")
                    },
                    onFailure = { err ->
                        emitError(err.message ?: "Could not switch app icon")
                    },
                )
            }
        }
    }

    fun requestAddQuickSettingsTile() {
        QuickSettingsTileHelper.requestAddTile(app) { outcome ->
            if (outcome.isSuccess) emit(outcome.message) else emitError(outcome.message)
        }
    }

    fun requestPinHomeWidget() = requestPinHomeWidgetInternal(suppressPermissionDialog = false)

    private fun requestPinHomeWidgetInternal(suppressPermissionDialog: Boolean) {
        executePinWidgetRequest(
            label = "Pinned widget",
            fallbackMessage = "Long-press home screen → Widgets → RayPad",
            suppressPermissionDialog = suppressPermissionDialog,
            retryAction = { suppress -> requestPinHomeWidgetInternal(suppress) },
        ) { onTokenIssued ->
            QuickIrWidgetProvider.requestPinWidget(app, onTokenIssued = onTokenIssued)
        }
    }

    fun requestPinRemotePadWidget() = requestPinRemotePadWidgetInternal(suppressPermissionDialog = false)

    private fun requestPinRemotePadWidgetInternal(suppressPermissionDialog: Boolean) {
        executePinWidgetRequest(
            label = "Remote Pad",
            fallbackMessage = "Long-press home screen → Widgets → Remote Pad",
            suppressPermissionDialog = suppressPermissionDialog,
            retryAction = { suppress -> requestPinRemotePadWidgetInternal(suppress) },
        ) { onTokenIssued ->
            RemotePadWidgetProvider.requestPinWidget(app, onTokenIssued = onTokenIssued)
        }
    }

    fun requestPinItemWidget(item: SavedItem) =
        requestPinItemWidgetInternal(item, suppressPermissionDialog = false)

    private fun requestPinItemWidgetInternal(item: SavedItem, suppressPermissionDialog: Boolean) {
        val label = RemoteDisplayFormat.displayTitle(item.title, item.category)
        executePinWidgetRequest(
            label = label,
            fallbackMessage = "Long-press home screen → Widgets → Remote Pad",
            suppressPermissionDialog = suppressPermissionDialog,
            retryAction = { suppress -> requestPinItemWidgetInternal(item, suppress) },
        ) { onTokenIssued ->
            RemotePadWidgetProvider.requestPinWidgetForItem(app, item, onTokenIssued = onTokenIssued)
        }
    }

    fun requestPinSubGhzGroupWidget(group: SubGhzRemoteGroup) =
        requestPinSubGhzGroupWidgetInternal(group, suppressPermissionDialog = false)

    private fun requestPinSubGhzGroupWidgetInternal(
        group: SubGhzRemoteGroup,
        suppressPermissionDialog: Boolean,
    ) {
        val label = RemoteDisplayFormat.displayTitle(group.displayName, group.category)
        executePinWidgetRequest(
            label = label,
            fallbackMessage = "Long-press home screen → Widgets → Remote Pad",
            suppressPermissionDialog = suppressPermissionDialog,
            retryAction = { suppress -> requestPinSubGhzGroupWidgetInternal(group, suppress) },
        ) { onTokenIssued ->
            RemotePadWidgetProvider.requestPinWidgetForSubGhzGroup(app, group, onTokenIssued = onTokenIssued)
        }
    }

    fun dismissShortcutPermissionPrompt() {
        awaitingShortcutPermissionReturn = false
        pendingShortcutPinAction = null
        _shortcutPermissionPrompt.value = null
    }

    fun onOpeningShortcutPermissions() {
        awaitingShortcutPermissionReturn = true
        _shortcutPermissionPrompt.value = null
    }

    private fun maybeRetryPendingShortcutPin() {
        if (!awaitingShortcutPermissionReturn) return
        awaitingShortcutPermissionReturn = false
        val retry = pendingShortcutPinAction
        pendingShortcutPinAction = null
        if (retry == null) return
        viewModelScope.launch {
            val shouldRetry = withContext(Dispatchers.IO) {
                when (HomeScreenWidgetPinHelper.detectLauncherFamily(app)) {
                    HomeLauncherFamily.HYPEROS_MIUI ->
                        HomeScreenWidgetPinHelper.checkMiuiShortcutPermission(app) == MiuiShortcutPermissionState.ALLOWED
                    else -> true
                }
            }
            if (shouldRetry) {
                retry(true)
            }
        }
    }

    private fun executePinWidgetRequest(
        label: String,
        fallbackMessage: String,
        suppressPermissionDialog: Boolean,
        retryAction: (suppressPermissionDialog: Boolean) -> Unit,
        perform: suspend (onTokenIssued: (String) -> Unit) -> WidgetPinOutcome,
    ) {
        viewModelScope.launch {
            var issuedToken: String? = null
            val outcome = runCatching {
                perform { token ->
                    issuedToken = token
                    if (pinLabelsByToken.size > 16) pinLabelsByToken.clear()
                    pinLabelsByToken[token] = label
                }
            }.getOrDefault(WidgetPinOutcome.UNSUPPORTED)
            when (outcome) {
                WidgetPinOutcome.CONFIRMED -> {
                    issuedToken?.let { pinLabelsByToken.remove(it) }
                    emit("Added $label to Home screen")
                }
                WidgetPinOutcome.LAUNCHED -> Unit
                WidgetPinOutcome.PERMISSION_REQUIRED -> {
                    issuedToken?.let { pinLabelsByToken.remove(it) }
                    if (suppressPermissionDialog) {
                        emit(fallbackMessage)
                    } else {
                        pendingShortcutPinAction = retryAction
                        _shortcutPermissionPrompt.value = ShortcutPermissionPrompt(targetLabel = label)
                    }
                }
                WidgetPinOutcome.UNSUPPORTED -> {
                    issuedToken?.let { pinLabelsByToken.remove(it) }
                    emit(fallbackMessage)
                }
            }
        }
    }

    fun setLockScreenShortcutPinned(pin: Boolean) {
        if (_lockScreenShortcutBusy.value) return
        _lockScreenShortcutBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                HyperOsLockScreenShortcut.setPinnedRoot(app, pin = pin, activeIcon = _activeAppIcon.value).fold(
                    onSuccess = { updated ->
                        _lockScreenShortcut.value = updated
                        refreshEnvironment()
                        emit(
                            if (pin) {
                                "Pinned RayPad to lock screen left panel"
                            } else {
                                "Removed RayPad from lock screen left panel"
                            },
                        )
                    },
                    onFailure = { err ->
                        emitError(err.message ?: "Could not update lock screen panel")
                    },
                )
            } finally {
                _lockScreenShortcutBusy.value = false
            }
        }
    }

    fun copyLockScreenShortcutAdbCommand() {
        val raw = runCatching {
            android.provider.Settings.System.getString(app.contentResolver, HyperOsLockScreenShortcut.SETTING_KEY)
        }.getOrNull()
        val isPinned = _lockScreenShortcut.value.isPinned
        val cmd = if (isPinned) {
            HyperOsLockScreenShortcut.buildAdbRemoveCommand(
                raw = raw,
                packageName = app.packageName,
            )
        } else {
            HyperOsLockScreenShortcut.buildAdbCommand(
                raw = raw,
                packageName = app.packageName,
                className = _activeAppIcon.value.aliasClassName,
            )
        }
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Lock screen shortcut ADB", cmd))
        emit(if (isPinned) "Copied ADB unpin command" else "Copied ADB command to clipboard")
    }

    // --- Official Flipper App Bridge & External Imports ---

    fun openOfficialFlipper() {
        bridge.openOfficialFlipper().fold(::emit) { emitError(it.message ?: "Failed to open Flipper") }
    }

    fun sendItemToOfficialFlipper(item: SavedItem) {
        bridge.sendFileToOfficialFlipper(library.getFile(item)).fold(
            onSuccess = { msg ->
                haptics.perform(HapticCue.PRIMARY_KEY)
                emit(msg)
            },
            onFailure = { emitError(it.message ?: "Could not hand off ${item.fileName}") },
        )
    }

    fun openOfficialMfKey32() {
        bridge.openMfKey32().fold(::emit) { emitError(it.message ?: "Could not open MFKey32") }
    }

    fun openOfficialUpdate() {
        bridge.openFirmwareUpdate().fold(::emit) { emitError(it.message ?: "Could not open Flipper Update") }
    }

    fun openOfficialFapHub() {
        bridge.openFapHub().fold(::emit) { emitError(it.message ?: "Could not open Flipper Apps Hub") }
    }

    fun openPlayStoreFlipper() {
        bridge.openPlayStore().fold(::emit) { emitError(it.message ?: "Could not open Play Store") }
    }

    fun importExternalUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            importExternalUri(uris.first())
            return
        }
        viewModelScope.launch {
            var imported = 0
            var failed = 0
            var firstError: String? = null
            for (uri in uris) {
                bridge.importFromUri(uri, library).fold(
                    onSuccess = { imported++ },
                    onFailure = { err ->
                        failed++
                        if (firstError == null) firstError = err.message
                    },
                )
            }
            when {
                imported == 0 -> emitError(
                    firstError ?: "Import failed ($failed file${if (failed == 1) "" else "s"})",
                )
                failed > 0 -> emit("Imported $imported files · $failed skipped")
                else -> emit("Imported $imported files")
            }
        }
    }

    fun importExternalUri(uri: Uri) {
        importUriInternal(uri, pendingSlot = null)
    }

    fun importUriForSubGhzSlot(uri: Uri) {
        val pendingSlot = devices.consumePendingSubGhzSlotImport()
        importUriInternal(uri, pendingSlot = pendingSlot)
    }

    private fun importUriInternal(uri: Uri, pendingSlot: Pair<String, String>?) {
        editScope.launch {
            bridge.importFromUri(uri, library).fold(
                onSuccess = { saved ->
                    if (pendingSlot != null && saved.kind == ItemKind.SUB_GHZ) {
                        library.assignItemToSubGhzSlot(saved.id, pendingSlot.first, pendingSlot.second)
                        emit("Imported ${saved.title} → ${pendingSlot.first} (${pendingSlot.second})")
                    } else if (pendingSlot != null) {
                        emitError("Imported ${saved.title} · only .sub files can be assigned to a fob slot")
                    } else {
                        emit("Imported ${saved.title} (${saved.kind.label})")
                    }
                    if (saved.kind == ItemKind.IR && _backStack.value.current == AppRoute.IdentifyRemote) {
                        matchRecovery.matchSavedItem(saved)
                    } else if (pendingSlot == null) {
                        if (saved.kind == ItemKind.IR) {
                            devices.loadRemoteDetail(saved)
                        }
                        openItemFromExternal(saved)
                    }
                },
                onFailure = { err -> emitError(err.message ?: "Import failed") },
            )
        }
    }

    fun pullKeysFromOfficialFlipperRoot() {
        if (_pullBusy.value) return
        viewModelScope.launch {
            _pullBusy.value = true
            try {
                bridge.pullSyncedKeysViaRoot(library).fold(
                    onSuccess = { count ->
                        refreshEnvironment()
                        if (count == 0) {
                            emitError("No synced Flipper keys found")
                        } else {
                            emit("Imported $count key${if (count == 1) "" else "s"} from Flipper")
                        }
                    },
                    onFailure = { err -> emitError(err.message ?: "Root pull failed") },
                )
            } finally {
                _pullBusy.value = false
            }
        }
    }

    fun importMiRemotePresetsRoot() {
        if (_miImportBusy.value) return
        viewModelScope.launch {
            _miImportBusy.value = true
            try {
                miRemote.importSavedPresetsViaRoot(library, irdb).fold(
                    onSuccess = { summary ->
                        refreshEnvironment()
                        val skippedNote = if (summary.skippedNames.isEmpty()) {
                            ""
                        } else {
                            " · skipped ${summary.skippedNames.size}"
                        }
                        emit(
                            "Imported ${summary.totalImported} Mi Remote presets " +
                                "(${summary.importedAcs} ACs, ${summary.importedRemotes} remotes)$skippedNote"
                        )
                    },
                    onFailure = { err -> emitError(err.message ?: "Mi Remote import failed") },
                )
            } finally {
                _miImportBusy.value = false
            }
        }
    }

    fun requestRootAccess() {
        if (_rootRequestBusy.value) return
        _rootRequestBusy.value = true
        viewModelScope.launch {
            try {
                nfc.requestRootAccess().fold(
                    onSuccess = {
                        refreshEnvironment()
                        emit("Root access granted")
                    },
                    onFailure = { err ->
                        emitError(err.message ?: "Root access unavailable")
                    },
                )
            } finally {
                _rootRequestBusy.value = false
            }
        }
    }

    fun exportBackupToUri(uri: Uri) {
        if (_backupBusy.value) return
        _backupBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val summary = openTruncatingOutputStream { mode ->
                    app.contentResolver.openOutputStream(uri, mode)
                }?.use { out ->
                    library.exportBackupZip(out).getOrThrow()
                } ?: error("Could not open backup destination")
                val imgPart = if (summary.imagesCount > 0) " · ${summary.imagesCount} photos" else ""
                emit("Exported ${summary.filesCount} items$imgPart")
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                emitError(err.message ?: "Backup export failed")
            } finally {
                _backupBusy.value = false
            }
        }
    }

    fun restoreBackupFromUri(uri: Uri) {
        if (_backupBusy.value) return
        _backupBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val summary = app.contentResolver.openInputStream(uri)?.use { input ->
                    library.restoreBackupZip(input).getOrThrow()
                } ?: error("Could not open backup file")
                val parts = buildList {
                    add("${summary.filesCount} files")
                    if (summary.imagesCount > 0) add("${summary.imagesCount} photos")
                    if (summary.shellsCount > 0) add("${summary.shellsCount} fobs")
                }.joinToString(" · ")
                emit("Restored $parts")
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                emitError(err.message ?: "Backup restore failed")
            } finally {
                _backupBusy.value = false
            }
        }
    }

    fun notifyCopied(label: String) {
        emit("Copied $label")
    }

    fun notifyError(message: String) {
        emitError(message)
    }

    private fun emit(text: String) {
        _messages.tryEmit(ActionFeedback(text, isSuccess = true))
    }

    private fun emitError(text: String) {
        _messages.tryEmit(ActionFeedback(text, isSuccess = false))
    }

    companion object {
        internal const val KEY_BACK_STACK = "app_back_stack"

        fun factory(app: FlipperRemoteApp): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                    "Unknown ViewModel class: ${modelClass.name}"
                }
                val handle = extras.createSavedStateHandle()
                return modelClass.cast(MainViewModel(app, handle))
                    ?: error("Failed to cast MainViewModel to ${modelClass.name}")
            }

            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                    "Unknown ViewModel class: ${modelClass.name}"
                }
                return modelClass.cast(MainViewModel(app, SavedStateHandle()))
                    ?: error("Failed to cast MainViewModel to ${modelClass.name}")
            }
        }
    }
}
