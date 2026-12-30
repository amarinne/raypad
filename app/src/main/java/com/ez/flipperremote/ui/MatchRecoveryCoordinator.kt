package com.ez.flipperremote.ui

import android.net.Uri
import androidx.compose.runtime.Stable
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.catalog.ButtonRole
import com.ez.flipperremote.catalog.ButtonSignalQuery
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.MatchReport
import com.ez.flipperremote.catalog.SignalPivotReport
import com.ez.flipperremote.flipper.UsbCaptureState
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.recovery.DraftButton
import com.ez.flipperremote.recovery.IrRecoveryEngine
import com.ez.flipperremote.recovery.IrScanProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the recovery scanner's auto-scan loop and manual command/address/protocol controls.
 * Any manual scanner interaction (protocol, address, slider/step command, or single blast)
 * stops auto-scan immediately so the automatic loop never fights or skips past the user's hand.
 */
internal class RecoveryAutoScanDriver(
    private val scope: CoroutineScope,
    private val recoveryUi: MutableStateFlow<RecoveryUiState>,
    private val transmitOnce: suspend (IrSignal, Boolean) -> Result<Unit>,
    private val onRefreshSiblings: (debounceMs: Long) -> Unit,
    private val onError: (String) -> Unit,
    private val stepDelayMs: Long = 850L,
) {
    private val autoScanSessionGen = AtomicLong(0L)
    private var autoScanJob: Job? = null

    fun setProtocol(protocol: IrScanProtocol) {
        stop()
        recoveryUi.update {
            it.copy(
                protocol = protocol,
                addressInput = protocol.defaultAddress,
                currentCommand = it.currentCommand.coerceIn(0, protocol.maxCommand),
            )
        }
        onRefreshSiblings(0L)
    }

    fun setAddress(addr: String) {
        stop()
        recoveryUi.update { it.copy(addressInput = addr) }
        onRefreshSiblings(100L)
    }

    fun setCommand(code: Int, blastNow: Boolean = false) {
        stop()
        val ui = recoveryUi.value
        val next = code.coerceIn(0, ui.protocol.maxCommand)
        recoveryUi.update { it.copy(currentCommand = next) }
        if (blastNow) blastCurrent()
    }

    fun stepCommand(delta: Int, blastNow: Boolean = true) {
        setCommand(recoveryUi.value.currentCommand + delta, blastNow = blastNow)
    }

    fun blastCurrent() {
        stop()
        val ui = recoveryUi.value
        val sig = IrRecoveryEngine.buildScanSignal(ui.protocol, ui.addressInput, ui.currentCommand)
        scope.launch {
            transmitOnce(sig, true).onFailure { onError(it.message ?: "IR transmit failed") }
        }
    }

    fun toggle() {
        if (recoveryUi.value.isAutoScanning) {
            stop()
            return
        }
        autoScanJob?.cancel()
        val sessionId = autoScanSessionGen.incrementAndGet()
        recoveryUi.update { it.copy(isAutoScanning = true) }
        autoScanJob = scope.launch {
            while (isActive && autoScanSessionGen.get() == sessionId) {
                val ui = recoveryUi.value
                if (!ui.isAutoScanning) break
                val sig = IrRecoveryEngine.buildScanSignal(ui.protocol, ui.addressInput, ui.currentCommand)
                val tx = transmitOnce(sig, false)
                if (tx.isFailure) {
                    if (autoScanSessionGen.get() == sessionId) {
                        recoveryUi.update { it.copy(isAutoScanning = false) }
                        onError(tx.exceptionOrNull()?.message ?: "IR transmit failed")
                    }
                    break
                }
                delay(stepDelayMs)
                if (!isActive || autoScanSessionGen.get() != sessionId) break
                var stopNow = false
                recoveryUi.update { cur ->
                    if (!cur.isAutoScanning) {
                        stopNow = true
                        return@update cur
                    }
                    val next = cur.currentCommand + 1
                    if (next > cur.protocol.maxCommand) {
                        stopNow = true
                        cur.copy(isAutoScanning = false)
                    } else {
                        cur.copy(currentCommand = next)
                    }
                }
                if (stopNow) break
            }
            if (autoScanSessionGen.get() == sessionId) {
                autoScanJob = null
            }
        }
    }

    fun stop() {
        autoScanSessionGen.incrementAndGet()
        autoScanJob?.cancel()
        autoScanJob = null
        recoveryUi.update { if (it.isAutoScanning) it.copy(isAutoScanning = false) else it }
    }
}

/**
 * Owns Signal Matcher ("Identify a Remote"), Button Signal Pivot, Flipper USB-C live capture,
 * and Remote Recovery (Siblings, Code Scanner + AutoScan, and Button Composer).
 */
@Stable
class MatchRecoveryCoordinator(
    private val app: FlipperRemoteApp,
    private val scope: CoroutineScope,
    private val pullBusyFlow: MutableStateFlow<Boolean>,
    private val catalogState: () -> IrdbUiState,
    private val pushRoute: (AppRoute) -> Unit,
    private val popRoute: () -> Unit,
    private val finishSetupTo: (AppRoute) -> Unit,
    private val popToOrFinishTo: (AppRoute) -> Unit = finishSetupTo,
    private val onRemoteSavedOrUpdated: (SavedItem, Boolean) -> Unit,
    private val emit: (String) -> Unit,
    private val emitError: (String) -> Unit,
) {
    private val library get() = app.libraryRepository
    private val ir get() = app.irTransmitter
    private val irdb get() = app.irdbRepository
    private val bridge get() = app.officialFlipperBridge
    private val usbIr get() = app.flipperUsbIrReceiver

    private val draftIdGen = AtomicLong(1L)
    private val matchGen = AtomicLong(0L)
    private val usbCaptureSessionGen = AtomicLong(0L)
    private val matchPreviewSeq = AtomicLong(0L)
    private val siblingLoadSeq = AtomicLong(0L)
    private val saveBusy = AtomicBoolean(false)
    private var matchJob: Job? = null
    private var identifyInitJob: Job? = null
    private var matchLoadJob: Job? = null
    private var matchPreviewJob: Job? = null
    private var openRecoveryJob: Job? = null
    private var recoverySiblingJob: Job? = null
    private var siblingLoadJob: Job? = null
    private var pivotStartedOverCapture: Boolean = false
    private var prePivotSourceLabel: String? = null

    val usbCaptureState: StateFlow<UsbCaptureState> get() = usbIr.state

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _matchUi = MutableStateFlow(MatchUiState())
    val matchUi: StateFlow<MatchUiState> = _matchUi.asStateFlow()

    private val _recoveryUi = MutableStateFlow(RecoveryUiState())
    val recoveryUi: StateFlow<RecoveryUiState> = _recoveryUi.asStateFlow()

    private val autoScanDriver = RecoveryAutoScanDriver(
        scope = scope,
        recoveryUi = _recoveryUi,
        transmitOnce = { sig, haptic -> ir.transmitOnce(sig, haptic = haptic) },
        onRefreshSiblings = ::refreshRecoverySiblings,
        onError = emitError,
    )

    internal fun stopUsbCapture() {
        usbCaptureSessionGen.incrementAndGet()
        usbIr.stopListening()
    }

    internal fun stopUsbCaptureIfListening() {
        if (shouldStopUsbCaptureOnStop(usbIr.state.value)) {
            stopUsbCapture()
        }
    }

    internal fun onLeaveIdentifyRemote() {
        ir.stopContinuous()
        stopUsbCapture()
        matchLoadJob?.cancel()
        matchLoadJob = null
        matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = null
        _matchUi.update { if (it.previewLoading) it.copy(previewLoading = false) else it }
    }

    internal fun onLeaveRepair() {
        stopAutoScan()
        openRecoveryJob?.cancel()
        openRecoveryJob = null
        recoverySiblingJob?.cancel()
        recoverySiblingJob = null
        siblingLoadSeq.incrementAndGet()
        siblingLoadJob?.cancel()
        siblingLoadJob = null
        _recoveryUi.update { if (it.loadingSibling) it.copy(loadingSibling = false) else it }
    }

    internal fun cancelPendingRecoveryOpen() {
        openRecoveryJob?.cancel()
        openRecoveryJob = null
    }

    internal fun consumePivotBackOnIdentify(): Boolean {
        if (_matchUi.value.pivotMode) {
            val stayOnIdentify = pivotStartedOverCapture && _matchUi.value.capturedSignals.isNotEmpty()
            exitPivotModeInternal()
            return stayOnIdentify
        }
        return false
    }

    private fun cancelActiveMatch() {
        matchGen.incrementAndGet()
        matchJob?.cancel()
        matchJob = null
        _matchUi.update { if (it.matching) it.copy(matching = false) else it }
    }

    // --- Navigation Entry Points ---

    internal fun ensureIdentifyCatalogLoaded() {
        if (_matchUi.value.catalogTotalCount > 0 || identifyInitJob?.isActive == true) return
        identifyInitJob = scope.launch {
            val catalog = irdb.getCatalog()
            _matchUi.update {
                it.copy(sources = catalog.sources, catalogTotalCount = catalog.entries.size)
            }
        }
    }

    internal fun ensureRecoveryInitialized() {
        if (_recoveryUi.value.siblings.isEmpty() && recoverySiblingJob?.isActive != true) {
            refreshRecoverySiblings()
        }
    }

    fun openIdentifyRemote() {
        if (_matchUi.value.pivotMode) exitPivotModeInternal()
        pushRoute(AppRoute.IdentifyRemote)
        ensureIdentifyCatalogLoaded()
    }

    fun openRecoveryBlank(preferScanner: Boolean = false) {
        stopUsbCapture()
        stopAutoScan()
        openRecoveryJob?.cancel()
        openRecoveryJob = null
        recoverySiblingJob?.cancel()
        siblingLoadSeq.incrementAndGet()
        siblingLoadJob?.cancel()
        _recoveryUi.value = RecoveryUiState(
            section = if (preferScanner) RecoverySection.SCANNER else RecoverySection.SIBLINGS,
        )
        pushRoute(AppRoute.Repair)
        refreshRecoverySiblings()
    }

    fun openRecoveryScanner(
        protocol: IrScanProtocol,
        address: String = protocol.defaultAddress,
        sourceLabel: String = "Code scan · ${protocol.flipperName}",
    ) {
        stopUsbCapture()
        stopAutoScan()
        openRecoveryJob?.cancel()
        openRecoveryJob = null
        recoverySiblingJob?.cancel()
        siblingLoadSeq.incrementAndGet()
        siblingLoadJob?.cancel()
        _recoveryUi.value = RecoveryUiState(
            sourceLabel = sourceLabel,
            section = RecoverySection.SCANNER,
            protocol = protocol,
            addressInput = address,
            currentCommand = 0x00,
        )
        pushRoute(AppRoute.Repair)
        refreshRecoverySiblings()
    }

    fun openRecoveryForItem(item: SavedItem) {
        stopAutoScan()
        openRecoveryJob?.cancel()
        openRecoveryJob = scope.launch {
            val content = library.readContent(item).orEmpty()
            if (!isActive) return@launch
            val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(content) }
            if (!isActive) return@launch
            openRecoveryWithSignals(
                sourceItemId = item.id,
                sourceLabel = item.title,
                signals = signals,
                defaultSaveName = item.title,
                room = item.room,
                preferScanner = false,
            )
        }
    }

    fun openRecoveryFromMatchedCapture() {
        stopUsbCapture()
        stopAutoScan()
        val ui = _matchUi.value
        val captured = if (ui.pivotMode) ui.pivotQueries.map { it.signal } else ui.capturedSignals
        if (captured.isEmpty()) {
            openRecoveryBlank()
            return
        }
        openRecoveryJob?.cancel()
        openRecoveryJob = scope.launch {
            val savedSource = ui.pivotSourceSavedItemId?.let { id ->
                library.items.value.firstOrNull { it.id == id }
            }
            val fullSourceSignals = savedSource?.let { item ->
                val raw = library.readContent(item).orEmpty()
                withContext(Dispatchers.Default) { IrFileCodec.parse(raw) }
            }.orEmpty()
            if (!isActive) return@launch
            // Never attach sourceItemId to a partial subset draft; seed from the complete remote or force Save Copy.
            val seedSignals = if (fullSourceSignals.isNotEmpty()) fullSourceSignals else captured
            val editableSourceId = if (fullSourceSignals.isNotEmpty()) savedSource?.id else null
            openRecoveryWithSignals(
                sourceItemId = editableSourceId,
                sourceLabel = ui.sourceLabel,
                signals = seedSignals,
                defaultSaveName = ui.pivotSourceSavedTitle ?: "Recovered_Remote",
                room = savedSource?.room,
                preferScanner = true,
            )
        }
    }

    fun openRecoveryFromCatalogContext() {
        val ui = catalogState()
        val parsed = ui.parsedQuery
        val protoStr = parsed.protocolFilter ?: ui.protocolFilter
        val resolvedProto = when {
            ui.selectedCategory == "Fans" && protoStr == null -> IrScanProtocol.FAN_PWM_12
            protoStr != null -> IrScanProtocol.fromFlipperName(protoStr) ?: IrScanProtocol.NEC
            else -> IrScanProtocol.NEC
        }
        val addr = when {
            resolvedProto == IrScanProtocol.FAN_PWM_12 -> "36"
            parsed.addressHex != null -> IrRecoveryEngine.normalizeAddressHex(parsed.addressHex)
            else -> resolvedProto.defaultAddress
        }
        openRecoveryScanner(
            protocol = resolvedProto,
            address = addr,
            sourceLabel = "Code scan · ${resolvedProto.flipperName}",
        )
    }

    private suspend fun openRecoveryWithSignals(
        sourceItemId: String?,
        sourceLabel: String,
        signals: List<IrSignal>,
        defaultSaveName: String,
        room: String?,
        preferScanner: Boolean,
    ) {
        val primary = IrRecoveryEngine.extractPrimaryProtocolAndAddress(signals)
        val fps = IrRecoveryEngine.extractFingerprints(signals)
        val siblings = if (fps.isNotEmpty()) irdb.findSiblings(fps) else emptyList()
        if (!currentCoroutineContext().isActive) return
        recoverySiblingJob?.cancel()
        siblingLoadSeq.incrementAndGet()
        siblingLoadJob?.cancel()
        val initialDraft = signals.map { sig ->
            DraftButton(id = draftIdGen.getAndIncrement(), signal = sig, sourceLabel = sourceLabel)
        }
        _recoveryUi.value = RecoveryUiState(
            sourceItemId = sourceItemId,
            sourceLabel = sourceLabel,
            section = if (!preferScanner && siblings.isNotEmpty()) RecoverySection.SIBLINGS else RecoverySection.SCANNER,
            protocol = primary?.first ?: IrScanProtocol.NEC,
            addressInput = primary?.second ?: IrScanProtocol.NEC.defaultAddress,
            siblings = siblings,
            draftButtons = initialDraft,
            saveName = defaultSaveName,
            saveRoom = room,
        )
        pushRoute(AppRoute.Repair)
    }

    // --- Signal Matcher & Button Signal Pivot ---

    fun toggleUsbIrCapture() {
        if (usbIr.state.value is UsbCaptureState.Listening || usbIr.state.value is UsbCaptureState.RequestingPermission) {
            stopUsbCapture()
            return
        }
        val sessionToken = usbCaptureSessionGen.incrementAndGet()
        usbIr.startListening(scope) { captured ->
            scope.launch {
                if (usbCaptureSessionGen.get() != sessionToken) return@launch
                var accepted = false
                _matchUi.update { cur ->
                    if (usbCaptureSessionGen.get() != sessionToken) return@update cur
                    accepted = true
                    val updated = cur.capturedSignals + captured
                    cur.copy(
                        pivotMode = false,
                        sourceLabel = "Flipper USB Live (${updated.size} signal${if (updated.size == 1) "" else "s"})",
                        capturedSignals = updated,
                        previewEntry = null,
                        previewIndex = -1,
                    )
                }
                if (accepted) {
                    pivotStartedOverCapture = false
                    prePivotSourceLabel = null
                    runSignalMatch()
                }
            }
        }
    }

    fun matchSavedItem(item: SavedItem) {
        stopUsbCapture()
        pivotStartedOverCapture = false
        prePivotSourceLabel = null
        matchLoadJob?.cancel()
        matchLoadJob = scope.launch {
            val content = library.readContent(item).orEmpty()
            if (!isActive) return@launch
            val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(content) }
            if (!isActive) return@launch
            if (signals.isEmpty()) {
                emitError("No IR signals inside ${item.title}")
                return@launch
            }
            matchPreviewSeq.incrementAndGet()
            matchPreviewJob?.cancel()
            matchPreviewJob = null
            _matchUi.update {
                it.copy(
                    pivotMode = false,
                    pivotQueries = emptyList(),
                    pivotSourceSignals = emptyList(),
                    pivotExcludeUniqueKey = null,
                    pivotSourceSavedItemId = null,
                    pivotSourceSavedTitle = null,
                    pivotCategoryFilter = null,
                    pivotRoleFilter = null,
                    pivotReport = SignalPivotReport(),
                    sourceLabel = "${item.title} (${signals.size} signal${if (signals.size == 1) "" else "s"})",
                    capturedSignals = signals,
                    previewEntry = null,
                    previewIndex = -1,
                    previewSignals = emptyList(),
                    previewRawContent = null,
                    previewLoading = false,
                    previewMatchedNames = emptyMap(),
                )
            }
            pushRoute(AppRoute.IdentifyRemote)
            runSignalMatch()
        }
    }

    fun importIrForMatching(uri: Uri) {
        scope.launch {
            bridge.importFromUri(uri, library).fold(
                onSuccess = { saved ->
                    if (saved.kind == ItemKind.IR) {
                        matchSavedItem(saved)
                    } else {
                        emit("Imported ${saved.title} (${saved.kind.label}) — select an .ir file to match")
                    }
                },
                onFailure = { err -> emitError(err.message ?: "Import failed") },
            )
        }
    }

    fun pullAndMatchFromOfficialFlipper() {
        if (pullBusyFlow.value) return
        scope.launch {
            pullBusyFlow.value = true
            try {
                bridge.pullSyncedKeysViaRoot(library).fold(
                    onSuccess = { count ->
                        if (count <= 0) {
                            emitError("No new Flipper keys found")
                            return@fold
                        }
                        val newestIr = withContext(Dispatchers.IO) {
                            library.items.value
                                .filter { it.kind == ItemKind.IR }
                                .maxByOrNull { File(it.absolutePath).lastModified() }
                        }
                        if (newestIr != null) {
                            emit("Pulled $count key(s) — matching ${newestIr.title}")
                            matchSavedItem(newestIr)
                        } else {
                            emitError("Pulled $count key(s), no .ir files found")
                        }
                    },
                    onFailure = { err -> emitError(err.message ?: "Could not pull from Flipper") },
                )
            } finally {
                pullBusyFlow.value = false
            }
        }
    }

    fun setMatchSourceFilter(sourceId: Int?) {
        _matchUi.update { it.copy(sourceFilter = sourceId) }
        if (_matchUi.value.pivotMode) runSignalPivot() else runSignalMatch()
    }

    fun pivotFromCatalogPreview(signal: IrSignal) {
        pivotFromCatalogPreviewWorking(fallbackSignal = signal)
    }

    fun pivotFromCatalogPreviewWorking(fallbackSignal: IrSignal?) {
        val irdbState = catalogState()
        val sourceEntry = irdbState.previewEntry
        val siblings = irdbState.previewSignals
        val confirmed = siblings.filter { it.name in irdbState.previewConfirmedWorkingKeys }
        val targetSignals = when {
            confirmed.isNotEmpty() -> confirmed
            fallbackSignal != null -> listOf(fallbackSignal)
            else -> return
        }
        startButtonPivot(
            signals = targetSignals,
            sourceSignals = siblings,
            sourceLabel = sourceEntry?.let { "${it.brand} · ${it.model}" } ?: targetSignals.first().name,
            initialCategory = sourceEntry?.category,
            excludeUniqueKey = sourceEntry?.uniqueKey,
            sourceSavedItemId = null,
            sourceSavedTitle = null,
            startedOverCapture = false,
        )
    }

    fun pivotFromMatchPreview(signal: IrSignal) {
        val matchState = _matchUi.value
        val sourceEntry = matchState.previewEntry
        val siblings = matchState.previewSignals
        val overCapture = matchState.capturedSignals.isNotEmpty() && (!matchState.pivotMode || pivotStartedOverCapture)
        startButtonPivot(
            signals = listOf(signal),
            sourceSignals = siblings,
            sourceLabel = sourceEntry?.let { "${it.brand} · ${it.model}" } ?: signal.name,
            initialCategory = sourceEntry?.category ?: matchState.pivotCategoryFilter,
            excludeUniqueKey = sourceEntry?.uniqueKey,
            sourceSavedItemId = matchState.pivotSourceSavedItemId,
            sourceSavedTitle = matchState.pivotSourceSavedTitle,
            startedOverCapture = overCapture,
        )
    }

    fun pivotFromSavedRemote(
        item: SavedItem,
        selectedSignals: List<IrSignal>,
        sourceSignals: List<IrSignal>,
        expectedRole: ButtonRole? = null,
    ) {
        if (selectedSignals.isEmpty()) return
        val initialCategory = when (item.category) {
            DeviceCategory.FAN -> "Fans"
            DeviceCategory.TV -> "TVs"
            DeviceCategory.AC -> "ACs"
            DeviceCategory.LIGHT -> "LED Lighting"
            DeviceCategory.AUDIO -> "Audio and Video Receivers"
            else -> null
        }
        startButtonPivot(
            signals = selectedSignals,
            sourceSignals = sourceSignals,
            sourceLabel = item.title,
            initialCategory = initialCategory,
            excludeUniqueKey = null,
            sourceSavedItemId = item.id,
            sourceSavedTitle = item.title,
            initialRoleFilter = expectedRole,
            startedOverCapture = false,
        )
    }

    private fun startButtonPivot(
        signals: List<IrSignal>,
        sourceSignals: List<IrSignal>,
        sourceLabel: String,
        initialCategory: String?,
        excludeUniqueKey: String?,
        sourceSavedItemId: String?,
        sourceSavedTitle: String?,
        initialRoleFilter: ButtonRole? = null,
        startedOverCapture: Boolean = false,
    ) {
        stopUsbCapture()
        matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = null
        val prevUi = _matchUi.value
        if (startedOverCapture && !prevUi.pivotMode) {
            prePivotSourceLabel = prevUi.sourceLabel
        } else if (!startedOverCapture) {
            prePivotSourceLabel = null
        }
        pivotStartedOverCapture = startedOverCapture
        val queries = signals.mapIndexed { idx, sig ->
            ButtonSignalQuery(
                signal = sig,
                sourceButtonName = sig.name,
                expectedRole = if (idx == 0) initialRoleFilter else null,
            )
        }
        _matchUi.update {
            it.copy(
                pivotMode = true,
                sourceLabel = sourceLabel,
                pivotQueries = queries,
                pivotSourceSignals = sourceSignals,
                pivotExcludeUniqueKey = excludeUniqueKey,
                pivotSourceSavedItemId = sourceSavedItemId,
                pivotSourceSavedTitle = sourceSavedTitle,
                pivotCategoryFilter = initialCategory,
                pivotRoleFilter = initialRoleFilter,
                pivotReport = SignalPivotReport(),
                previewEntry = null,
                previewIndex = -1,
                previewSignals = emptyList(),
                previewRawContent = null,
                previewLoading = false,
                previewMatchedNames = emptyMap(),
            )
        }
        pushRoute(AppRoute.IdentifyRemote)
        runSignalPivot(autoFallbackCategory = true)
    }

    fun addPivotButton(signal: IrSignal) {
        val cur = _matchUi.value
        if (!cur.pivotMode) return
        if (cur.pivotQueries.any { it.signal.name == signal.name }) return
        _matchUi.update {
            it.copy(
                pivotQueries = it.pivotQueries + ButtonSignalQuery(signal = signal, sourceButtonName = signal.name),
                pivotRoleFilter = null,
            )
        }
        runSignalPivot()
    }

    fun removePivotButton(index: Int) {
        val cur = _matchUi.value
        if (!cur.pivotMode || index !in cur.pivotQueries.indices) return
        val next = cur.pivotQueries.toMutableList().apply { removeAt(index) }
        if (next.isEmpty()) {
            exitPivotModeInternal()
            return
        }
        _matchUi.update { it.copy(pivotQueries = next, pivotRoleFilter = null) }
        runSignalPivot()
    }

    fun setPivotCategoryFilter(category: String?) {
        _matchUi.update { it.copy(pivotCategoryFilter = category, pivotRoleFilter = null) }
        runSignalPivot()
    }

    fun setPivotRoleFilter(role: ButtonRole?) {
        _matchUi.update { ui ->
            val nextRole = if (ui.pivotRoleFilter == role) null else role
            val updatedQueries = ui.pivotQueries.mapIndexed { idx, q ->
                if (idx == 0) q.copy(expectedRole = nextRole) else q
            }
            ui.copy(pivotRoleFilter = nextRole, pivotQueries = updatedQueries)
        }
        runSignalPivot()
    }

    fun exitPivotMode() {
        exitPivotModeInternal()
    }

    private fun exitPivotModeInternal() {
        val wasPivot = _matchUi.value.pivotMode
        val stayOnIdentify = wasPivot && pivotStartedOverCapture && _matchUi.value.capturedSignals.isNotEmpty()
        val restoredLabel = prePivotSourceLabel
        pivotStartedOverCapture = false
        prePivotSourceLabel = null
        cancelActiveMatch()
        matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = null
        _matchUi.update {
            val nextSourceLabel = when {
                stayOnIdentify && restoredLabel != null -> restoredLabel
                it.capturedSignals.isEmpty() -> "No capture loaded"
                else -> it.sourceLabel
            }
            it.copy(
                matching = false,
                pivotMode = false,
                sourceLabel = nextSourceLabel,
                pivotQueries = emptyList(),
                pivotSourceSignals = emptyList(),
                pivotExcludeUniqueKey = null,
                pivotSourceSavedItemId = null,
                pivotSourceSavedTitle = null,
                pivotCategoryFilter = null,
                pivotRoleFilter = null,
                pivotReport = SignalPivotReport(),
                previewEntry = null,
                previewIndex = -1,
                previewSignals = emptyList(),
                previewRawContent = null,
                previewLoading = false,
                previewMatchedNames = emptyMap(),
            )
        }
    }

    fun removeCapturedSignal(index: Int) {
        var removed = false
        var becameEmpty = false
        _matchUi.update { ui ->
            if (index !in ui.capturedSignals.indices) return@update ui
            removed = true
            val nextSignals = ui.capturedSignals.toMutableList().apply { removeAt(index) }
            val nextAnalyzed = if (index in ui.report.analyzedSignals.indices) {
                ui.report.analyzedSignals.toMutableList().apply { removeAt(index) }
            } else {
                ui.report.analyzedSignals
            }
            becameEmpty = nextSignals.isEmpty()
            ui.copy(
                capturedSignals = nextSignals,
                sourceLabel = updateCaptureSourceLabel(ui.sourceLabel, nextSignals.size),
                report = if (becameEmpty) MatchReport() else ui.report.copy(analyzedSignals = nextAnalyzed),
                matching = if (becameEmpty) false else ui.matching,
            )
        }
        if (!removed) return
        if (becameEmpty) {
            cancelActiveMatch()
        } else {
            runSignalMatch()
        }
    }

    fun clearCapturedSignals() {
        stopUsbCapture()
        cancelActiveMatch()
        pivotStartedOverCapture = false
        prePivotSourceLabel = null
        matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = null
        _matchUi.update {
            it.copy(
                matching = false,
                pivotMode = false,
                pivotQueries = emptyList(),
                pivotSourceSignals = emptyList(),
                pivotExcludeUniqueKey = null,
                pivotSourceSavedItemId = null,
                pivotSourceSavedTitle = null,
                pivotCategoryFilter = null,
                pivotRoleFilter = null,
                pivotReport = SignalPivotReport(),
                sourceLabel = "No capture loaded",
                capturedSignals = emptyList(),
                report = MatchReport(),
                previewEntry = null,
                previewIndex = -1,
                previewSignals = emptyList(),
                previewRawContent = null,
                previewLoading = false,
                previewMatchedNames = emptyMap(),
            )
        }
    }

    fun saveCapturedSignalsAsRemote() {
        val signals = _matchUi.value.capturedSignals
        if (signals.isEmpty()) return
        if (!saveBusy.compareAndSet(false, true)) return
        _isSaving.value = true
        scope.launch {
            try {
                val content = withContext(Dispatchers.Default) {
                    IrFileCodec.serialize(signals, "Captured via Flipper Zero")
                }
                val saved = library.saveFile(kind = ItemKind.IR, rawName = "Flipper_Capture", content = content, pin = true)
                emit("Saved ${saved.title}")
                onRemoteSavedOrUpdated(saved, false)
                finishSetupTo(AppRoute.Remote(saved.id))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emitError(t.message ?: "Save failed")
            } finally {
                saveBusy.set(false)
                _isSaving.value = false
            }
        }
    }

    fun previewMatchedEntry(entry: IrdbRemoteEntry, index: Int = -1) {
        ir.stopContinuous()
        val ui = _matchUi.value
        val activeList = if (ui.pivotMode) {
            ui.pivotReport.matches.map { it.entry }
        } else {
            ui.report.matches.map { it.entry }
        }
        val resolvedIndex = if (index >= 0) index else activeList.indexOfFirst { it.uniqueKey == entry.uniqueKey }
        val querySignals = if (ui.pivotMode) ui.pivotQueries.map { it.signal } else ui.capturedSignals

        val seq = matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = scope.launch {
            _matchUi.update {
                it.copy(
                    previewEntry = entry,
                    previewIndex = resolvedIndex,
                    previewSignals = emptyList(),
                    previewRawContent = null,
                    previewLoading = true,
                    previewMatchedNames = emptyMap(),
                )
            }
            try {
                irdb.fetchIrContent(entry).fold(
                    onSuccess = { raw ->
                        if (!isActive || matchPreviewSeq.get() != seq) return@launch
                        val (signals, matched) = withContext(Dispatchers.Default) {
                            val parsed = IrFileCodec.parse(raw)
                            parsed to IrSignalMatcher.findMatchingSignalNames(querySignals, parsed)
                        }
                        if (!isActive || matchPreviewSeq.get() != seq) return@launch
                        _matchUi.update { cur ->
                            if (matchPreviewSeq.get() != seq || cur.previewEntry?.uniqueKey != entry.uniqueKey) {
                                cur
                            } else {
                                cur.copy(
                                    previewSignals = signals,
                                    previewRawContent = raw,
                                    previewLoading = false,
                                    previewMatchedNames = matched,
                                )
                            }
                        }
                        if (resolvedIndex >= 0 && activeList.size > 1 && isActive && matchPreviewSeq.get() == seq) {
                            for (offset in 1..2) {
                                val nextEntry = activeList.getOrNull(resolvedIndex + offset) ?: continue
                                launch(Dispatchers.IO) { irdb.fetchIrContent(nextEntry) }
                            }
                        }
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val isCurrent = isActive && matchPreviewSeq.get() == seq
                        if (isCurrent && _matchUi.value.previewEntry?.uniqueKey == entry.uniqueKey) {
                            emitError(err.message ?: "Failed to download preset")
                        }
                    },
                )
            } finally {
                _matchUi.update { cur ->
                    if (cur.previewLoading && (matchPreviewSeq.get() == seq || cur.previewEntry?.uniqueKey == entry.uniqueKey)) {
                        cur.copy(previewLoading = false)
                    } else {
                        cur
                    }
                }
            }
        }
    }

    fun stepMatchPreview(delta: Int) {
        ir.stopContinuous()
        val ui = _matchUi.value
        val list = if (ui.pivotMode) {
            ui.pivotReport.matches.map { it.entry }
        } else {
            ui.report.matches.map { it.entry }
        }
        if (list.size <= 1 || ui.previewIndex < 0) return
        val nextIndex = (ui.previewIndex + delta + list.size) % list.size
        previewMatchedEntry(list[nextIndex], nextIndex)
    }

    fun closeMatchPreview() {
        ir.stopContinuous()
        matchPreviewSeq.incrementAndGet()
        matchPreviewJob?.cancel()
        matchPreviewJob = null
        _matchUi.update {
            it.copy(
                previewEntry = null,
                previewIndex = -1,
                previewSignals = emptyList(),
                previewRawContent = null,
                previewLoading = false,
                previewMatchedNames = emptyMap(),
            )
        }
    }

    fun replaceSavedRemoteFromMatchPreview() {
        val ui = _matchUi.value
        val raw = ui.previewRawContent ?: return
        val targetId = ui.pivotSourceSavedItemId ?: return
        val existing = library.items.value.firstOrNull { it.id == targetId } ?: run {
            saveMatchedPreview()
            return
        }
        if (!saveBusy.compareAndSet(false, true)) return
        _isSaving.value = true
        scope.launch {
            try {
                val updated = library.overwriteItemContent(existing, raw)
                closeMatchPreview()
                emit("Updated ${updated.title}")
                onRemoteSavedOrUpdated(updated, false)
                finishSetupTo(AppRoute.Remote(updated.id))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emitError(t.message ?: "Update failed")
            } finally {
                saveBusy.set(false)
                _isSaving.value = false
            }
        }
    }

    fun saveMatchedPreview(
        pin: Boolean = false,
        sendToFlipper: Boolean = false,
        customName: String? = null,
        room: String? = null,
    ) {
        val ui = _matchUi.value
        val entry = ui.previewEntry ?: return
        val raw = ui.previewRawContent ?: return
        if (!saveBusy.compareAndSet(false, true)) return
        _isSaving.value = true
        scope.launch {
            try {
                val rawName = customName?.trim()?.ifEmpty { null } ?: "${entry.brand}_${entry.model}"
                val saved = library.saveFile(
                    kind = ItemKind.IR,
                    rawName = rawName,
                    content = raw,
                    pin = pin,
                    room = room,
                    category = DeviceCategory.fromCatalogCategory(entry.category),
                )
                closeMatchPreview()
                emit("Saved ${saved.title}")
                onRemoteSavedOrUpdated(saved, sendToFlipper)
                finishSetupTo(AppRoute.Remote(saved.id))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emitError(t.message ?: "Save failed")
            } finally {
                saveBusy.set(false)
                _isSaving.value = false
            }
        }
    }

    private fun runSignalPivot(autoFallbackCategory: Boolean = false) {
        val ui = _matchUi.value
        if (ui.pivotQueries.isEmpty()) {
            cancelActiveMatch()
            return
        }
        val gen = matchGen.incrementAndGet()
        matchJob?.cancel()
        matchJob = scope.launch {
            _matchUi.update { it.copy(matching = true) }
            try {
                val catalog = irdb.getCatalog()
                val (effectiveCat, report) = withContext(Dispatchers.Default) {
                    val initial = IrSignalMatcher.matchByButtonSignals(
                        queries = ui.pivotQueries,
                        entries = catalog.entries,
                        categoryFilter = ui.pivotCategoryFilter,
                        sourceFilter = ui.sourceFilter,
                        roleFilter = ui.pivotRoleFilter,
                        excludeUniqueKey = ui.pivotExcludeUniqueKey,
                        sourceSiblingSignals = ui.pivotSourceSignals,
                        limit = 80,
                    )
                    if (autoFallbackCategory && ui.pivotCategoryFilter != null && initial.matches.isEmpty() && initial.categoryCounts.isNotEmpty()) {
                        null to IrSignalMatcher.matchByButtonSignals(
                            queries = ui.pivotQueries,
                            entries = catalog.entries,
                            categoryFilter = null,
                            sourceFilter = ui.sourceFilter,
                            roleFilter = ui.pivotRoleFilter,
                            excludeUniqueKey = ui.pivotExcludeUniqueKey,
                            sourceSiblingSignals = ui.pivotSourceSignals,
                            limit = 80,
                        )
                    } else {
                        ui.pivotCategoryFilter to initial
                    }
                }
                if (!isActive || matchGen.get() != gen) return@launch
                _matchUi.update {
                    it.copy(
                        matching = false,
                        sources = catalog.sources,
                        catalogTotalCount = catalog.entries.size,
                        pivotCategoryFilter = effectiveCat,
                        pivotReport = report,
                    )
                }
            } finally {
                if (matchGen.get() == gen) {
                    _matchUi.update { if (it.matching) it.copy(matching = false) else it }
                }
            }
        }
    }

    private fun runSignalMatch() {
        val ui = _matchUi.value
        if (ui.capturedSignals.isEmpty()) {
            cancelActiveMatch()
            return
        }
        val gen = matchGen.incrementAndGet()
        matchJob?.cancel()
        matchJob = scope.launch {
            _matchUi.update { it.copy(matching = true) }
            try {
                val catalog = irdb.getCatalog()
                val report = withContext(Dispatchers.Default) {
                    IrSignalMatcher.match(
                        capturedSignals = ui.capturedSignals,
                        entries = catalog.entries,
                        sourceFilter = ui.sourceFilter,
                        limit = 60,
                    )
                }
                if (!isActive || matchGen.get() != gen) return@launch
                _matchUi.update {
                    it.copy(
                        matching = false,
                        sources = catalog.sources,
                        catalogTotalCount = catalog.entries.size,
                        report = report,
                    )
                }
            } finally {
                if (matchGen.get() == gen) {
                    _matchUi.update { if (it.matching) it.copy(matching = false) else it }
                }
            }
        }
    }

    // --- Remote Recovery (Siblings, AutoScan, Composer) ---

    fun setRecoverySection(section: RecoverySection) {
        if (section != RecoverySection.SCANNER) stopAutoScan()
        _recoveryUi.update { it.copy(section = section) }
    }

    fun setRecoveryProtocol(protocol: IrScanProtocol) {
        autoScanDriver.setProtocol(protocol)
    }

    fun setRecoveryAddress(addr: String) {
        autoScanDriver.setAddress(addr)
    }

    fun refreshRecoverySiblings(debounceMs: Long = 0L) {
        recoverySiblingJob?.cancel()
        recoverySiblingJob = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val ui = _recoveryUi.value
            val targetProtocol = ui.protocol
            val targetAddress = ui.addressInput
            val fp = IrRecoveryEngine.buildFingerprint(targetProtocol, targetAddress)
            val found = irdb.findSiblings(setOf(fp))
            if (!isActive) return@launch
            _recoveryUi.update { cur ->
                if (cur.protocol == targetProtocol && cur.addressInput == targetAddress) {
                    cur.copy(siblings = found)
                } else {
                    cur
                }
            }
        }
    }

    fun loadRecoverySibling(entry: IrdbRemoteEntry) {
        val seq = siblingLoadSeq.incrementAndGet()
        siblingLoadJob?.cancel()
        val targetKey = entry.uniqueKey
        _recoveryUi.update { it.copy(selectedSibling = entry, siblingSignals = emptyList(), loadingSibling = true) }
        siblingLoadJob = scope.launch {
            try {
                irdb.fetchIrContent(entry).fold(
                    onSuccess = { raw ->
                        if (!isActive || siblingLoadSeq.get() != seq) return@launch
                        val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(raw) }
                        if (!isActive || siblingLoadSeq.get() != seq) return@launch
                        _recoveryUi.update { cur ->
                            if (siblingLoadSeq.get() == seq && cur.selectedSibling?.uniqueKey == targetKey) {
                                cur.copy(siblingSignals = signals, loadingSibling = false)
                            } else {
                                cur
                            }
                        }
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val isCurrent = isActive && siblingLoadSeq.get() == seq
                        if (isCurrent && _recoveryUi.value.selectedSibling?.uniqueKey == targetKey) {
                            emitError(err.message ?: "Failed to load sibling")
                        }
                    },
                )
            } finally {
                _recoveryUi.update { cur ->
                    if (cur.loadingSibling && (siblingLoadSeq.get() == seq || cur.selectedSibling?.uniqueKey == targetKey)) {
                        cur.copy(loadingSibling = false)
                    } else {
                        cur
                    }
                }
            }
        }
    }

    fun setRecoveryCommand(code: Int, blastNow: Boolean = false) {
        autoScanDriver.setCommand(code, blastNow = blastNow)
    }

    fun stepRecoveryCommand(delta: Int, blastNow: Boolean = true) {
        autoScanDriver.stepCommand(delta, blastNow = blastNow)
    }

    fun blastCurrentRecoveryCommand() {
        autoScanDriver.blastCurrent()
    }

    fun toggleAutoScan() {
        autoScanDriver.toggle()
    }

    fun stopAutoScan() {
        autoScanDriver.stop()
    }

    fun keepCurrentRecoveryCommand(label: String? = null) {
        val ui = _recoveryUi.value
        val sig = IrRecoveryEngine.buildScanSignal(ui.protocol, ui.addressInput, ui.currentCommand, label)
        addDraftButton(sig, "Scan ${String.format(Locale.ROOT, "0x%02X", ui.currentCommand)}")
    }

    fun addDraftButton(signal: IrSignal, sourceLabel: String) {
        val btn = DraftButton(id = draftIdGen.getAndIncrement(), signal = signal, sourceLabel = sourceLabel)
        _recoveryUi.update { it.copy(draftButtons = it.draftButtons + btn) }
        emit("Kept ${signal.name}")
    }

    fun renameDraftButton(id: Long, newName: String) {
        val clean = newName.trim().ifEmpty { return }
        _recoveryUi.update { ui ->
            ui.copy(
                draftButtons = ui.draftButtons.map { b ->
                    if (b.id == id) b.copy(signal = b.signal.renamed(clean)) else b
                }
            )
        }
    }

    fun moveDraftButton(id: Long, up: Boolean) {
        _recoveryUi.update { ui ->
            val list = ui.draftButtons.toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@update ui
            val swapIdx = if (up) idx - 1 else idx + 1
            if (swapIdx !in list.indices) return@update ui
            val item = list.removeAt(idx)
            list.add(swapIdx, item)
            ui.copy(draftButtons = list)
        }
    }

    fun removeDraftButton(id: Long) {
        _recoveryUi.update { ui -> ui.copy(draftButtons = ui.draftButtons.filterNot { it.id == id }) }
    }

    fun setRecoverySaveName(name: String) {
        _recoveryUi.update { it.copy(saveName = name) }
    }

    fun setRecoverySaveRoom(room: String?) {
        _recoveryUi.update { it.copy(saveRoom = room) }
    }

    fun saveRecoveryComposer(
        replaceSource: Boolean = true,
        sendToFlipper: Boolean = false,
    ) {
        val ui = _recoveryUi.value
        if (ui.draftButtons.isEmpty()) {
            emitError("Keep at least one working button before saving")
            return
        }
        if (!saveBusy.compareAndSet(false, true)) return
        _isSaving.value = true
        scope.launch {
            try {
                stopAutoScan()
                val sourceItem = if (replaceSource && ui.sourceItemId != null) {
                    library.items.value.firstOrNull { it.id == ui.sourceItemId }
                } else {
                    null
                }
                val preservedAcFamily = sourceItem?.acFamily
                    ?: sourceItem?.let { library.readContent(it) }?.let(com.ez.flipperremote.ac.StatefulAcEncoder::parseStatefulFamily)
                val headerComment = if (preservedAcFamily != null) {
                    "RayPad-AC-Family: ${preservedAcFamily.name}\n# Composed by RayPad Recovery (${ui.sourceLabel})"
                } else {
                    "Composed by RayPad Recovery (${ui.sourceLabel})"
                }
                val content = withContext(Dispatchers.Default) {
                    IrFileCodec.serialize(
                        signals = ui.draftButtons.map { it.signal },
                        headerComment = headerComment,
                    )
                }
                if (sourceItem != null) {
                    val updated = library.overwriteItemContent(sourceItem, content)
                    onRemoteSavedOrUpdated(updated, sendToFlipper)
                    popToOrFinishTo(AppRoute.Remote(updated.id))
                    emit("Updated ${updated.title} (${ui.draftButtons.size} buttons)")
                } else {
                    val saved = library.saveFile(
                        kind = ItemKind.IR,
                        rawName = ui.saveName.ifBlank { "Recovered_Remote" },
                        content = content,
                        pin = false,
                        room = ui.saveRoom,
                        category = if (ui.protocol == IrScanProtocol.FAN_PWM_12) DeviceCategory.FAN else null,
                    )
                    onRemoteSavedOrUpdated(saved, sendToFlipper)
                    finishSetupTo(AppRoute.Remote(saved.id))
                    emit("Saved ${saved.title} (${ui.draftButtons.size} buttons)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emitError(t.message ?: "Save failed")
            } finally {
                saveBusy.set(false)
                _isSaving.value = false
            }
        }
    }

    companion object {
        private val SIGNAL_COUNT_SUFFIX = Regex("""\(\d+ signals?\)$""")

        internal fun shouldStopUsbCaptureOnStop(state: UsbCaptureState): Boolean =
            state is UsbCaptureState.Listening

        internal fun updateCaptureSourceLabel(currentLabel: String, remainingCount: Int): String {
            if (remainingCount <= 0) return "No capture loaded"
            val suffix = "($remainingCount signal${if (remainingCount == 1) "" else "s"})"
            return if (SIGNAL_COUNT_SUFFIX.containsMatchIn(currentLabel)) {
                SIGNAL_COUNT_SUFFIX.replace(currentLabel, suffix)
            } else {
                currentLabel
            }
        }
    }
}
