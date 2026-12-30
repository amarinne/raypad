package com.ez.flipperremote.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Stable
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.HapticCue
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.FlipperRfidKeyParser
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcCapabilities
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.nfc.RfidKeyProfile
import com.ez.flipperremote.nfc.hceProbeMessage
import com.ez.flipperremote.storage.ItemImageStore
import com.ez.flipperremote.subghz.SubGhzButtonRole
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteButton
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import com.ez.flipperremote.subghz.SubGhzTemplateSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun acHapticCue(before: AcState?, target: AcState): HapticCue = when {
    before == null || before.power != target.power -> HapticCue.PRIMARY_KEY
    before.tempC != target.tempC || before.tempHalf != target.tempHalf -> HapticCue.TICK
    else -> HapticCue.KEY_TAP
}

/**
 * Single-writer serializer for stateful AC IR transmits and state persistence.
 * Ensures rapid taps transmit in order without an earlier slow transmit overwriting newer state,
 * while coalescing queued full-state updates per remote so spamming temp/mode/fan sends the
 * in-flight burst plus the latest target state instead of every intermediate step.
 * Toggle-only transitions (such as Coolix/LG swing, light, sleep, or turbo) are never coalesced away.
 */
internal class AcTransmitSerializer(
    scope: CoroutineScope,
    private val transmit: suspend (IrBurst, HapticCue) -> Result<Unit>,
    private val persist: suspend (remoteId: String, state: AcState) -> Unit,
    private val onSuccess: (remoteId: String, state: AcState, seq: Long, toastLabel: String?) -> Unit,
    private val onFailure: (Throwable) -> Unit = {},
    private val onFailureForRemote: ((remoteId: String, seq: Long, error: Throwable) -> Unit)? = null,
) {
    private data class Command(
        val remoteId: String,
        val family: AcProtocolFamily,
        val before: AcState?,
        val target: AcState,
        val seq: Long,
        val toastLabel: String?,
        val cue: HapticCue,
        val isToggleOnly: Boolean,
    )

    private val seqGen = AtomicLong(0L)
    private val latestSeqByRemote = ConcurrentHashMap<String, Long>()
    private val invalidatedBeforeSeqByRemote = ConcurrentHashMap<String, Long>()
    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<Command>()
    private var activeRemoteId: String? = null
    private var closed = false
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val workerJob: Job = scope.launch {
        for (@Suppress("UNUSED_VARIABLE") signal in wakeChannel) {
            while (true) {
                val cmd = synchronized(queueLock) {
                    if (pendingQueue.isEmpty()) {
                        activeRemoteId = null
                        null
                    } else {
                        val next = pendingQueue.removeFirst()
                        activeRemoteId = next.remoteId
                        next
                    }
                } ?: break
                try {
                    if (isInvalidated(cmd.remoteId, cmd.seq)) continue
                    val burst = if (cmd.before == null) {
                        StatefulAcEncoder.encode(cmd.family, cmd.target)
                    } else {
                        StatefulAcEncoder.encodeTransition(cmd.family, cmd.before, cmd.target)
                    }
                    transmit(burst, cmd.cue).fold(
                        onSuccess = {
                            if (isInvalidated(cmd.remoteId, cmd.seq)) return@fold
                            try {
                                persist(cmd.remoteId, cmd.target)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                // Keep processing queued IR frames if disk persistence fails transiently.
                            }
                            if (!isInvalidated(cmd.remoteId, cmd.seq)) {
                                onSuccess(cmd.remoteId, cmd.target, cmd.seq, cmd.toastLabel)
                            }
                        },
                        onFailure = { err ->
                            if (err is CancellationException) throw err
                            if (!isInvalidated(cmd.remoteId, cmd.seq)) {
                                onFailureForRemote?.invoke(cmd.remoteId, cmd.seq, err) ?: onFailure(err)
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (!isInvalidated(cmd.remoteId, cmd.seq)) {
                        onFailureForRemote?.invoke(cmd.remoteId, cmd.seq, t) ?: onFailure(t)
                    }
                } finally {
                    synchronized(queueLock) {
                        activeRemoteId = null
                    }
                }
            }
        }
    }

    private fun isInvalidated(remoteId: String, seq: Long): Boolean =
        (invalidatedBeforeSeqByRemote[remoteId] ?: 0L) >= seq

    fun isLatestSeq(remoteId: String, seq: Long): Boolean = latestSeqByRemote[remoteId] == seq

    fun hasInFlight(remoteId: String): Boolean = synchronized(queueLock) {
        activeRemoteId == remoteId || pendingQueue.any { it.remoteId == remoteId }
    }

    fun invalidateRemote(remoteId: String) {
        val cutoff = seqGen.incrementAndGet()
        invalidatedBeforeSeqByRemote[remoteId] = cutoff
        latestSeqByRemote.remove(remoteId)
        synchronized(queueLock) {
            pendingQueue.removeAll { it.remoteId == remoteId && it.seq <= cutoff }
        }
    }

    fun enqueue(
        remoteId: String,
        family: AcProtocolFamily,
        before: AcState?,
        target: AcState,
        toastLabel: String? = null,
    ): Long {
        val seq = seqGen.incrementAndGet()
        latestSeqByRemote[remoteId] = seq
        val isToggleOnly = before != null && StatefulAcEncoder.toggleCommandCode(family, before, target) != null
        val cmd = Command(
            remoteId = remoteId,
            family = family,
            before = before,
            target = target,
            seq = seq,
            toastLabel = toastLabel,
            cue = acHapticCue(before, target),
            isToggleOnly = isToggleOnly,
        )
        synchronized(queueLock) {
            if (closed) return seq
            if (!isToggleOnly) {
                val lastIdx = pendingQueue.indexOfLast { it.remoteId == remoteId }
                if (lastIdx >= 0 && !pendingQueue[lastIdx].isToggleOnly) {
                    val prev = pendingQueue[lastIdx]
                    pendingQueue[lastIdx] = cmd.copy(
                        before = null,
                        toastLabel = cmd.toastLabel ?: prev.toastLabel,
                    )
                } else {
                    pendingQueue.addLast(cmd)
                }
            } else {
                pendingQueue.addLast(cmd)
            }
        }
        wakeChannel.trySend(Unit)
        return seq
    }

    fun close() {
        synchronized(queueLock) {
            closed = true
            pendingQueue.clear()
            activeRemoteId = null
        }
        wakeChannel.close()
        workerJob.cancel()
    }
}

/** Remembers which inputs were last parsed to the end, so a cancelled parse is done again even if nothing changed since. */
internal class ParsedInputs<A, B> {
    @Volatile
    private var last: Pair<A, B>? = null

    fun matches(a: A, b: B): Boolean = last == Pair(a, b)

    fun record(a: A, b: B) {
        last = Pair(a, b)
    }
}

/**
 * Owns active remote detail, serialized AC transmission/persistence, library item CRUD,
 * Sub-GHz merged groups/templates/shells, and Phone NFC / RFID UI state.
 */
@Stable
class DeviceSessionCoordinator(
    private val app: FlipperRemoteApp,
    private val scope: CoroutineScope,
    private val hasOfficialSu: () -> Boolean,
    private val pushRoute: (AppRoute) -> Unit,
    private val finishSetupTo: (AppRoute) -> Unit,
    private val removeRoutesMatching: ((AppRoute) -> Boolean) -> Unit,
    private val replaceFobRouteKey: (String, String) -> Unit,
    private val sendItemToOfficialFlipper: (SavedItem) -> Unit,
    private val emit: (String) -> Unit,
    private val emitError: (String) -> Unit,
) {
    private val library get() = app.libraryRepository
    private val ir get() = app.irTransmitter
    private val nfc get() = app.nfcController
    private val bridge get() = app.officialFlipperBridge

    private data class ResolvedImageEdit(
        val updateImage: Boolean,
        val imageFileName: String?,
        val importError: String? = null,
    )

    private val perRemoteAcStates = ConcurrentHashMap<String, AcState>()
    private val lastConfirmedAcStates = ConcurrentHashMap<String, AcState>()
    private val remoteDetailLoadSeq = AtomicLong(0L)
    private var remoteDetailJob: Job? = null
    private var loadingRemoteItemId: String? = null
    private var nfcRefreshJob: Job? = null
    private val nfcRfidParsed = ParsedInputs<List<NfcRfidSignatureKey>, Map<String, Pair<Long, Long>>>()
    private var pendingSubGhzSlotImport: Pair<String, String>? = null
    private var createTemplateBusy: Boolean = false

    private val uiPrefs = app.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)

    val subGhzTemplates: StateFlow<List<SubGhzRemoteTemplate>> get() = library.subGhzTemplates
    val subGhzShells: StateFlow<List<SubGhzRemoteShell>> get() = library.subGhzShells
    val nfcState: StateFlow<PhoneNfcState> get() = nfc.state
    val nfcCapabilities: StateFlow<PhoneNfcCapabilities> get() = nfc.capabilities
    val isNfcScanning: StateFlow<Boolean> get() = nfc.isScanning
    val nfcTransitionStage: StateFlow<String?> get() = nfc.transitionStage

    private val _activeRemote = MutableStateFlow<ActiveRemoteDetail?>(null)
    val activeRemote: StateFlow<ActiveRemoteDetail?> = _activeRemote.asStateFlow()

    private val _subGhzGroups = MutableStateFlow<List<SubGhzRemoteGroup>>(emptyList())
    val subGhzGroups: StateFlow<List<SubGhzRemoteGroup>> = _subGhzGroups.asStateFlow()

    private val _standaloneSubGhzItems = MutableStateFlow<List<SavedItem>>(emptyList())
    val standaloneSubGhzItems: StateFlow<List<SavedItem>> = _standaloneSubGhzItems.asStateFlow()

    private val _subGhzTemplateRequest = MutableStateFlow<SubGhzTemplateRequest?>(null)
    val subGhzTemplateRequest: StateFlow<SubGhzTemplateRequest?> = _subGhzTemplateRequest.asStateFlow()

    private val _nfcCards = MutableStateFlow<List<NfcCardProfile>>(emptyList())
    val nfcCards: StateFlow<List<NfcCardProfile>> = _nfcCards.asStateFlow()

    private val _rfidKeys = MutableStateFlow<List<RfidKeyProfile>>(emptyList())
    val rfidKeys: StateFlow<List<RfidKeyProfile>> = _rfidKeys.asStateFlow()

    private val _keepIsoDepSak = MutableStateFlow(uiPrefs.getBoolean(KEY_NFC_KEEP_ISO_DEP_SAK, false))
    val keepIsoDepSak: StateFlow<Boolean> = _keepIsoDepSak.asStateFlow()

    private val _nfcBusy = MutableStateFlow(false)
    val nfcBusy: StateFlow<Boolean> = _nfcBusy.asStateFlow()

    private val _notificationPermissionRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val notificationPermissionRequests: SharedFlow<Unit> = _notificationPermissionRequests.asSharedFlow()

    private val acSerializer = AcTransmitSerializer(
        scope = scope,
        transmit = { burst, cue -> ir.transmitBurstDirect(burst, haptic = false, cue = cue) },
        persist = { remoteId, state -> library.setLastAcState(remoteId, PersistedAcState.from(state)) },
        onSuccess = { remoteId, state, seq, toastLabel ->
            lastConfirmedAcStates[remoteId] = state
            if (isLatestAcSeq(remoteId, seq)) {
                perRemoteAcStates[remoteId] = state
            }
            _activeRemote.update { cur ->
                if (cur?.item?.id == remoteId) cur.copy(acTxCount = cur.acTxCount + 1) else cur
            }
            if (toastLabel != null) emit(toastLabel)
        },
        onFailureForRemote = { remoteId, seq, err ->
            if (isLatestAcSeq(remoteId, seq)) {
                val rollback = lastConfirmedAcStates[remoteId]
                    ?: library.items.value.firstOrNull { it.id == remoteId }?.lastAcState?.toAcState()
                if (rollback != null) {
                    perRemoteAcStates[remoteId] = rollback
                    _activeRemote.update { cur ->
                        if (cur?.item?.id == remoteId) cur.copy(acState = rollback) else cur
                    }
                } else {
                    perRemoteAcStates.remove(remoteId)
                }
            }
            emitError(err.message ?: "No IR output available")
        },
    )

    private fun isLatestAcSeq(remoteId: String, seq: Long): Boolean = acSerializer.isLatestSeq(remoteId, seq)

    fun close() {
        remoteDetailLoadSeq.incrementAndGet()
        remoteDetailJob?.cancel()
        remoteDetailJob = null
        loadingRemoteItemId = null
        nfcRefreshJob?.cancel()
        nfcRefreshJob = null
        acSerializer.close()
    }

    internal fun seedAcState(remoteId: String, state: AcState) {
        perRemoteAcStates[remoteId] = state
        lastConfirmedAcStates[remoteId] = state
    }

    internal fun syncSubGhzGroups(
        items: List<SavedItem>,
        shells: List<SubGhzRemoteShell>,
        templates: List<SubGhzRemoteTemplate>,
    ): Pair<List<SubGhzRemoteGroup>, List<SavedItem>> {
        val customTemplates = templates.filterNot { it.builtIn }
        val built = SubGhzGroupEngine.buildGroups(items, shells, customTemplates)
        _subGhzGroups.value = built.first
        _standaloneSubGhzItems.value = built.second
        return built
    }

    internal fun onLibraryStateChanged(
        list: List<SavedItem>,
        shells: List<SubGhzRemoteShell>,
        templates: List<SubGhzRemoteTemplate>,
    ): Pair<List<SubGhzRemoteGroup>, List<SavedItem>> {
        val built = syncSubGhzGroups(list, shells, templates)
        onLibraryItemsChanged(list)
        return built
    }

    internal fun onLibraryItemsChanged(list: List<SavedItem>) {
        refreshNfcCards(list)
        for (item in list) {
            val persisted = item.lastAcState ?: continue
            val family = item.acFamily ?: continue
            if (acSerializer.hasInFlight(item.id)) continue
            val freshAc = persisted.toAcState().clampedFor(family)
            val prevConfirmed = lastConfirmedAcStates[item.id]
            if (prevConfirmed != null && prevConfirmed != freshAc) {
                lastConfirmedAcStates[item.id] = freshAc
                perRemoteAcStates[item.id] = freshAc
            }
        }
        _activeRemote.value?.let { cur ->
            val fresh = list.firstOrNull { it.id == cur.item.id }
            if (fresh != null) {
                val family = fresh.acFamily ?: cur.acFamily
                val syncedAc = if (family != null && !acSerializer.hasInFlight(fresh.id) && fresh.lastAcState != null) {
                    val freshAc = fresh.lastAcState.toAcState().clampedFor(family)
                    val prevConfirmed = lastConfirmedAcStates[fresh.id]
                    if (prevConfirmed != freshAc) {
                        lastConfirmedAcStates[fresh.id] = freshAc
                        perRemoteAcStates[fresh.id] = freshAc
                        freshAc
                    } else {
                        cur.acState
                    }
                } else {
                    cur.acState
                }
                if (fresh != cur.item || syncedAc != cur.acState) {
                    _activeRemote.value = cur.copy(item = fresh, acState = syncedAc)
                }
            }
        }
    }

    internal fun syncActiveRemoteForRoute(itemId: String) {
        val existing = _activeRemote.value
        if (existing?.item?.id != itemId && loadingRemoteItemId != itemId) {
            val item = library.items.value.firstOrNull { it.id == itemId }
            if (item != null) loadRemoteDetail(item)
        }
    }

    // --- Active Remote & IR ---

    fun loadRemoteDetail(item: SavedItem) {
        remoteDetailJob?.cancel()
        val seq = remoteDetailLoadSeq.incrementAndGet()
        loadingRemoteItemId = item.id
        remoteDetailJob = scope.launch {
            try {
                val content = library.readContent(item).orEmpty()
                val (signals, parsedFamily) = withContext(Dispatchers.Default) {
                    IrFileCodec.parse(content) to (item.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content))
                }
                val family = parsedFamily
                val acState = if (family != null) {
                    val persisted = (item.lastAcState?.toAcState() ?: AcState()).clampedFor(family)
                    lastConfirmedAcStates.putIfAbsent(item.id, persisted)
                    val saved = perRemoteAcStates[item.id] ?: persisted
                    saved.clampedFor(family)
                } else {
                    AcState()
                }
                if (!isActive || remoteDetailLoadSeq.get() != seq) return@launch
                _activeRemote.value = ActiveRemoteDetail(
                    item = item,
                    signals = signals,
                    acFamily = family,
                    acState = acState,
                )
            } finally {
                if (remoteDetailLoadSeq.get() == seq) {
                    loadingRemoteItemId = null
                }
            }
        }
    }

    fun updateActiveRemoteAcState(sendNow: Boolean = true, transform: (AcState) -> AcState) {
        val current = _activeRemote.value ?: return
        val family = current.acFamily ?: return
        val before = current.acState
        val clamped = transform(before).clampedFor(family)
        lastConfirmedAcStates.putIfAbsent(current.item.id, before)
        perRemoteAcStates[current.item.id] = clamped
        _activeRemote.update { cur ->
            if (cur?.item?.id == current.item.id) cur.copy(acState = clamped) else cur
        }
        if (sendNow) {
            if (ir.hasIrEmitter) {
                app.haptics.perform(acHapticCue(before, clamped))
            }
            acSerializer.enqueue(
                remoteId = current.item.id,
                family = family,
                before = before,
                target = clamped,
            )
        }
    }

    /** Resends the full state frame, for when the AC missed a key press. */
    fun sendActiveRemoteAcState() {
        val current = _activeRemote.value ?: return
        val family = current.acFamily ?: return
        if (ir.hasIrEmitter) {
            app.haptics.perform(HapticCue.PRIMARY_KEY)
        }
        acSerializer.enqueue(
            remoteId = current.item.id,
            family = family,
            before = null,
            target = current.acState,
        )
    }

    fun toggleRemoteRawList() {
        _activeRemote.update { it?.copy(showRawList = !it.showRawList) }
    }

    fun quickAction(item: SavedItem, onOpenItem: (SavedItem) -> Unit) {
        when (item.kind) {
            ItemKind.IR -> scope.launch {
                val content = library.readContent(item).orEmpty()
                val canTransmitIr = withContext(Dispatchers.IO) {
                    app.externalIrRouter.refreshStatus().hasAnyReady
                }
                val acFamily = withContext(Dispatchers.Default) {
                    item.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content)
                }
                if (acFamily != null && canTransmitIr) {
                    val prev = (
                        perRemoteAcStates[item.id]
                            ?: item.lastAcState?.toAcState()
                            ?: AcState(power = false)
                        ).clampedFor(acFamily)
                    val next = prev.withPowerToggled().clampedFor(acFamily)
                    lastConfirmedAcStates.putIfAbsent(item.id, prev)
                    perRemoteAcStates[item.id] = next
                    _activeRemote.update { cur ->
                        if (cur?.item?.id == item.id) cur.copy(acState = next) else cur
                    }
                    val tempLabel = if (next.tempHalf) "${next.tempC}.5" else "${next.tempC}"
                    val label = if (next.power) "${next.mode.label} $tempLabel°C" else "Off"
                    app.haptics.perform(HapticCue.PRIMARY_KEY)
                    acSerializer.enqueue(
                        remoteId = item.id,
                        family = acFamily,
                        before = null,
                        target = next,
                        toastLabel = "${RemoteDisplayFormat.displayTitle(item.title, item.category)} · $label",
                    )
                    return@launch
                }
                val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(content) }
                val primary = IrPrimarySignalSelector.selectPowerSignal(signals)
                if (primary == null) {
                    onOpenItem(item)
                    return@launch
                }
                if (canTransmitIr) {
                    ir.transmitOnce(primary).fold(
                        onSuccess = {
                            emit("${RemoteDisplayFormat.displayTitle(item.title, item.category)} · ${primary.name}")
                        },
                        onFailure = { emitError(it.message ?: "IR transmit failed") },
                    )
                } else {
                    sendItemToOfficialFlipper(item)
                }
            }

            ItemKind.NFC -> scope.launch {
                val caps = if (!nfc.capabilities.value.isLoaded) {
                    nfc.refreshCapabilitiesAsync()
                } else {
                    nfc.capabilities.value
                }
                when (
                    val action = resolveQuickNfcAction(
                        nfcState = nfc.state.value,
                        capabilities = caps,
                        activeRootOverrideCardId = nfc.activeRootOverrideCardId(),
                        hasOfficialSu = hasOfficialSu(),
                        itemId = item.id,
                    )
                ) {
                    QuickNfcAction.STOP -> stopNfcEmulation()
                    QuickNfcAction.START_ROOT_UID, QuickNfcAction.START_HCE -> {
                        val card = _nfcCards.value.firstOrNull { it.id == item.id }
                            ?: library.readContent(item)?.let { text ->
                                withContext(Dispatchers.Default) {
                                    FlipperNfcCardParser.parse(item.id, item.title, text)
                                }
                            }
                        if (card == null) {
                            emitError("Could not parse NFC card ${item.title}")
                        } else if (action == QuickNfcAction.START_ROOT_UID) {
                            startRootUid(card)
                        } else {
                            startHce(card)
                        }
                    }
                }
            }

            ItemKind.SUB_GHZ, ItemKind.RFID, ItemKind.I_BUTTON -> sendItemToOfficialFlipper(item)
        }
    }

    fun transmitSignalOnce(signal: IrSignal) {
        scope.launch {
            ir.transmitOnce(signal).onFailure { emitError(it.message ?: "IR transmit failed") }
        }
    }

    fun startSignalHold(signal: IrSignal): Job =
        ir.startContinuous(scope, signal, onFailure = { err ->
            emitError(err.message ?: "IR transmit failed")
        })

    fun stopSignalHold() {
        ir.stopContinuous()
    }

    fun setDisplayName(item: SavedItem, newName: String?) {
        scope.launch {
            library.setDisplayName(item.id, newName)
            emit("Renamed to ${newName?.trim()?.ifEmpty { item.fileName } ?: item.fileName}")
        }
    }

    fun togglePin(item: SavedItem) {
        scope.launch { library.togglePin(item.id) }
    }

    fun togglePinById(id: String) {
        scope.launch { library.togglePin(id) }
    }

    fun setRoom(item: SavedItem, room: String?) {
        scope.launch { library.setRoom(item.id, room) }
    }

    fun setCategory(item: SavedItem, category: DeviceCategory?) {
        scope.launch { library.setCategory(item.id, category) }
    }

    fun saveItemEdit(
        item: SavedItem,
        displayName: String?,
        room: String?,
        category: DeviceCategory?,
        note: String?,
        imageChange: PendingImageChange,
    ) {
        scope.launch {
            val img = resolveImageEdit(imageChange)
            val cleanName = displayName?.trim()?.ifEmpty { null }
            val defaultTitle = item.fileName.substringBeforeLast('.')
            val storedName = if (cleanName == null || cleanName == defaultTitle) null else cleanName
            val updateCategory = item.kind == ItemKind.IR && category != null
            library.updateItemDetails(
                id = item.id,
                displayName = storedName,
                room = room,
                category = category,
                note = note,
                imageFileName = img.imageFileName,
                updateCategory = updateCategory,
                updateImage = img.updateImage,
            )
            if (img.updateImage) {
                item.imagePath?.let(ItemImageBitmapCache::evict)
            }
            if (img.importError != null) {
                emitError("Saved changes · ${img.importError}")
            } else {
                emit("Saved changes")
            }
        }
    }

    fun saveSubGhzGroupEdit(
        group: SubGhzRemoteGroup,
        newName: String,
        room: String?,
        note: String?,
        imageChange: PendingImageChange,
    ) {
        val cleanNew = newName.trim().ifEmpty { group.displayName }
        scope.launch {
            val img = resolveImageEdit(imageChange)
            val updated = library.updateSubGhzGroupDetails(
                memberIds = group.memberIds,
                oldName = group.displayName,
                newName = cleanNew,
                room = room,
                note = note,
                imageFileName = img.imageFileName,
                updateImage = img.updateImage,
            )
            if (updated) {
                if (img.updateImage) {
                    group.imagePath?.let(ItemImageBitmapCache::evict)
                }
                if (cleanNew != group.displayName) {
                    val candidateKey = "explicit:$cleanNew"
                    val (currentGroups, _) = syncSubGhzGroups(
                        library.items.value,
                        library.subGhzShells.value,
                        library.subGhzTemplates.value,
                    )
                    val resolvedKey = when {
                        currentGroups.any { it.groupKey == candidateKey } -> candidateKey
                        currentGroups.any { it.groupKey == group.groupKey } -> group.groupKey
                        else -> currentGroups.firstOrNull {
                            it.displayName.equals(cleanNew, ignoreCase = true)
                        }?.groupKey ?: candidateKey
                    }
                    if (resolvedKey != group.groupKey) {
                        replaceFobRouteKey(group.groupKey, resolvedKey)
                    }
                }
                if (img.importError != null) {
                    emitError("Saved changes · ${img.importError}")
                } else {
                    emit("Saved changes")
                }
            } else {
                img.imageFileName?.let { orphan ->
                    val safeName = ItemImageStore.sanitizeFileName(orphan)
                    if (safeName != null) {
                        runCatching { File(library.imagesDir, safeName).delete() }
                    }
                }
                emitError("Name already used by another fob")
            }
        }
    }

    private suspend fun resolveImageEdit(imageChange: PendingImageChange): ResolvedImageEdit = when (imageChange) {
        PendingImageChange.Keep -> ResolvedImageEdit(updateImage = false, imageFileName = null)
        PendingImageChange.Remove -> ResolvedImageEdit(updateImage = true, imageFileName = null)
        is PendingImageChange.Replace -> {
            val result = ItemImageStore.importFromUri(app, imageChange.uri, library.imagesDir).fold(
                onSuccess = { fileName ->
                    ResolvedImageEdit(updateImage = true, imageFileName = fileName)
                },
                onFailure = { err ->
                    Log.w("ItemImage", "import failed ${imageChange.uri}", err)
                    ResolvedImageEdit(
                        updateImage = false,
                        imageFileName = null,
                        importError = err.message ?: "Could not save image",
                    )
                },
            )
            cleanupTempCameraCapture(imageChange.uri)
            result
        }
    }

    private fun cleanupTempCameraCapture(uri: android.net.Uri) {
        val last = uri.lastPathSegment ?: return
        if (!last.startsWith("capture_")) return
        val file = File(File(app.cacheDir, "shared"), File(last).name)
        if (file.isFile) runCatching { file.delete() }
    }

    fun deleteItem(item: SavedItem) {
        scope.launch {
            val activeNfc = nfc.state.value
            val isDeletedCardBroadcasting =
                (activeNfc is PhoneNfcState.EmulatingHce && activeNfc.card.id == item.id) ||
                    (activeNfc is PhoneNfcState.EmulatingRootUid && activeNfc.card.id == item.id) ||
                    nfc.activeRootOverrideCardId() == item.id
            if (isDeletedCardBroadcasting) {
                nfc.stopEmulation().onFailure { emitError(it.message ?: "Could not stop broadcast") }
            }
            if (_activeRemote.value?.item?.id == item.id || loadingRemoteItemId == item.id) {
                remoteDetailLoadSeq.incrementAndGet()
                remoteDetailJob?.cancel()
                remoteDetailJob = null
                loadingRemoteItemId = null
                _activeRemote.value = null
            }
            acSerializer.invalidateRemote(item.id)
            perRemoteAcStates.remove(item.id)
            lastConfirmedAcStates.remove(item.id)
            removeRoutesMatching { route ->
                (route is AppRoute.Remote && route.itemId == item.id) ||
                    (route is AppRoute.Card && route.itemId == item.id) ||
                    (route is AppRoute.RfidKey && route.itemId == item.id) ||
                    (route is AppRoute.FlipperKey && route.itemId == item.id)
            }
            library.deleteItem(item)
            val (postGroups, _) = syncSubGhzGroups(
                library.items.value,
                library.subGhzShells.value,
                library.subGhzTemplates.value,
            )
            val validFobKeys = postGroups.mapTo(HashSet()) { it.groupKey }
            removeRoutesMatching { route ->
                route is AppRoute.Fob && route.groupKey !in validFobKeys
            }
            emit("Deleted ${item.title}")
        }
    }

    // --- Sub-GHz Merged Garage / Door Remotes & Templates ---

    fun openSubGhzTemplateDialog(
        templateId: String = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID,
        suggestedName: String = "",
        clonedSlots: List<SubGhzTemplateSlot> = emptyList(),
        clonedLabel: String? = null,
    ) {
        _subGhzTemplateRequest.value = SubGhzTemplateRequest(
            initialTemplateId = templateId,
            suggestedName = suggestedName,
            clonedSlots = clonedSlots,
            clonedLabel = clonedLabel,
        )
    }

    fun openSubGhzTemplateFromGroup(group: SubGhzRemoteGroup) {
        val tplId = group.templateId ?: if (group.hasShutterLayout()) {
            val roles = group.buttons.map { it.role }.toSet()
            if (SubGhzButtonRole.STOP in roles) {
                SubGhzGroupEngine.TEMPLATE_GATE_STOP_4_ID
            } else {
                SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID
            }
        } else {
            SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID
        }
        val cloned = if (group.templateId == null && !group.hasShutterLayout() && group.buttons.isNotEmpty()) {
            SubGhzGroupEngine.createTemplateFromGroup(group, group.displayName).slots
        } else {
            emptyList()
        }
        openSubGhzTemplateDialog(
            templateId = tplId,
            suggestedName = "${group.displayName} 2",
            clonedSlots = cloned,
            clonedLabel = if (cloned.isNotEmpty()) "Copy of ${group.displayName}" else null,
        )
    }

    fun closeSubGhzTemplateDialog() {
        _subGhzTemplateRequest.value = null
    }

    fun createSubGhzRemoteFromTemplate(
        remoteName: String,
        templateId: String,
        slots: List<SubGhzTemplateSlot>,
        room: String?,
        slotItemIds: Map<String, String>,
        customSlotsOverride: List<SubGhzTemplateSlot> = emptyList(),
    ) {
        val cleanName = remoteName.trim().ifEmpty { return }
        if (createTemplateBusy) return
        createTemplateBusy = true
        scope.launch {
            try {
                val shell = SubGhzRemoteShell(
                    name = cleanName,
                    templateId = templateId,
                    room = room?.trim()?.ifEmpty { null },
                    pinned = false,
                    customSlots = customSlotsOverride,
                )
                library.createSubGhzRemoteFromTemplate(shell, slotItemIds)
                val (currentGroups, _) = syncSubGhzGroups(
                    library.items.value,
                    library.subGhzShells.value,
                    library.subGhzTemplates.value,
                )
                val resolvedKey = resolveFobGroupKey(currentGroups, cleanName, fallback = "explicit:$cleanName")
                _subGhzTemplateRequest.value = null
                finishSetupTo(AppRoute.Fob(resolvedKey))
                emit("Created $cleanName (${slotItemIds.size}/${slots.size} keys assigned)")
            } finally {
                createTemplateBusy = false
            }
        }
    }

    fun assignItemToSubGhzSlot(item: SavedItem, group: SubGhzRemoteGroup, slotLabel: String) {
        scope.launch {
            if (!group.isExplicitGroup && group.memberIds.isNotEmpty()) {
                library.setSubGhzGroup(group.memberIds, group.displayName)
            }
            library.assignItemToSubGhzSlot(item.id, group.displayName, slotLabel)
            val (currentGroups, _) = syncSubGhzGroups(
                library.items.value,
                library.subGhzShells.value,
                library.subGhzTemplates.value,
            )
            val resolvedKey = resolveFobGroupKey(
                currentGroups,
                group.displayName,
                fallback = "explicit:${group.displayName}",
            )
            replaceFobRouteKey(group.groupKey, resolvedKey)
            emit("Assigned ${item.title} to $slotLabel")
        }
    }

    fun prepareSubGhzSlotImport(groupName: String, slotLabel: String) {
        pendingSubGhzSlotImport = groupName to slotLabel
    }

    internal fun consumePendingSubGhzSlotImport(): Pair<String, String>? {
        val slot = pendingSubGhzSlotImport
        pendingSubGhzSlotImport = null
        return slot
    }

    fun clearPendingSubGhzSlotImport() {
        pendingSubGhzSlotImport = null
    }

    fun saveGroupAsSubGhzTemplate(group: SubGhzRemoteGroup, templateName: String) {
        val clean = templateName.trim().ifEmpty { return }
        scope.launch {
            val tpl = SubGhzGroupEngine.createTemplateFromGroup(group, clean)
            library.saveCustomSubGhzTemplate(tpl)
            emit("Saved template '$clean' (${tpl.slots.size} buttons)")
        }
    }

    fun deleteCustomSubGhzTemplate(templateId: String) {
        scope.launch {
            library.deleteCustomSubGhzTemplate(templateId)
            emit("Removed custom template")
        }
    }

    fun copySubGhzTemplateMapToClipboard(
        remoteName: String,
        slots: List<SubGhzTemplateSlot>,
        boundButtons: List<SubGhzRemoteButton> = emptyList(),
    ) {
        val safeName = remoteName.trim().ifEmpty { "Garage_Remote" }
        val text = SubGhzGroupEngine.exportTemplateSubRemMap(safeName, slots, boundButtons)
        copyPlainText("Flipper SubRem Map ($safeName)", text)
        emit("Copied SubRem map for $safeName")
    }

    fun copySubGhzGroupMapToClipboard(group: SubGhzRemoteGroup) {
        val text = SubGhzGroupEngine.exportFlipperSubRemMap(group)
        copyPlainText("Flipper SubRem Map (${group.displayName})", text)
        emit("Copied SubRem map for ${group.displayName}")
    }

    fun copySubGhzExpectedNamesToClipboard(remoteName: String, slots: List<SubGhzTemplateSlot>) {
        val safeName = remoteName.trim().ifEmpty { "Garage_Remote" }
        val names = SubGhzGroupEngine.expectedFileNames(safeName, slots)
            .joinToString("\n") { (slot, fileName) -> "${slot.label}: ${fileName.removeSuffix(".sub")}" }
        copyPlainText("Sub-GHz Capture Names ($safeName)", names)
        emit("Copied ${slots.size} capture names for $safeName")
    }

    fun exportSubGhzTemplateMap(
        remoteName: String,
        slots: List<SubGhzTemplateSlot>,
        boundButtons: List<SubGhzRemoteButton> = emptyList(),
    ) {
        val safeName = SubGhzGroupEngine.sanitizeFileStem(remoteName)
        val content = SubGhzGroupEngine.exportTemplateSubRemMap(remoteName, slots, boundButtons)
        bridge.shareTextFile("$safeName.txt", content, "Export Flipper Sub-GHz Remote template").fold(emit) {
            emitError(it.message ?: "Could not export SubRem template")
        }
    }

    fun renameSubGhzGroup(group: SubGhzRemoteGroup, newName: String) {
        val clean = newName.trim().ifEmpty { return }
        scope.launch {
            val renamed = library.renameSubGhzGroupAndShell(group.memberIds, group.displayName, clean)
            if (!renamed) {
                emitError("Name already used by another fob")
                return@launch
            }
            val (currentGroups, _) = syncSubGhzGroups(
                library.items.value,
                library.subGhzShells.value,
                library.subGhzTemplates.value,
            )
            val resolvedKey = resolveFobGroupKey(currentGroups, clean, fallback = "explicit:$clean")
            replaceFobRouteKey(group.groupKey, resolvedKey)
            emit("Renamed remote to $clean")
        }
    }

    fun renameSubGhzButton(item: SavedItem, newLabel: String) {
        val clean = newLabel.trim().ifEmpty { return }
        scope.launch {
            library.setButtonLabel(item.id, clean)
            emit("Renamed button to $clean")
        }
    }

    fun mergeSubGhzItemIntoGroup(item: SavedItem, targetGroup: SubGhzRemoteGroup) {
        scope.launch {
            val ids = if (targetGroup.isExplicitGroup) {
                listOf(item.id)
            } else {
                targetGroup.memberIds + item.id
            }
            library.setSubGhzGroup(ids, targetGroup.displayName)
            val (currentGroups, _) = syncSubGhzGroups(
                library.items.value,
                library.subGhzShells.value,
                library.subGhzTemplates.value,
            )
            val resolvedKey = resolveFobGroupKey(
                currentGroups,
                targetGroup.displayName,
                fallback = "explicit:${targetGroup.displayName}",
            )
            replaceFobRouteKey(targetGroup.groupKey, resolvedKey)
            emit("Merged ${item.title} into ${targetGroup.displayName}")
        }
    }

    private fun resolveFobGroupKey(
        groups: List<SubGhzRemoteGroup>,
        displayName: String,
        fallback: String,
    ): String {
        val explicitCandidate = "explicit:$displayName"
        return when {
            groups.any { it.groupKey == explicitCandidate } -> explicitCandidate
            else -> groups.firstOrNull { it.displayName.equals(displayName, ignoreCase = true) }?.groupKey
                ?: fallback
        }
    }

    fun mergeSubGhzItemIntoNewGroup(item: SavedItem, groupName: String) {
        val clean = groupName.trim().ifEmpty { return }
        scope.launch {
            library.setSubGhzGroup(listOf(item.id), clean)
            emit("Added ${item.title} to $clean")
        }
    }

    fun removeSubGhzItemFromGroup(item: SavedItem, group: SubGhzRemoteGroup) {
        scope.launch {
            library.setSubGhzGroup(listOf(item.id), SubGhzGroupEngine.UNGROUPED_SENTINEL)
            if (shouldDissolveFobGroupOnRemove(group)) {
                removeRoutesMatching { r -> r is AppRoute.Fob && r.groupKey == group.groupKey }
            }
            emit("Split ${item.title} out of ${group.displayName}")
        }
    }

    fun ungroupSubGhzGroup(group: SubGhzRemoteGroup) {
        scope.launch {
            library.ungroupSubGhzShellAndItems(group.displayName, group.memberIds)
            removeRoutesMatching { r -> r is AppRoute.Fob && r.groupKey == group.groupKey }
            emit(
                if (group.buttons.isEmpty()) "Removed empty template ${group.displayName}"
                else "Ungrouped ${group.displayName} into ${group.buttons.size} separate keys"
            )
        }
    }

    fun toggleSubGhzGroupPin(group: SubGhzRemoteGroup) {
        scope.launch {
            library.setSubGhzGroupAndShellPinned(group.memberIds, group.displayName, !group.isPinned)
        }
    }

    fun setSubGhzGroupRoom(group: SubGhzRemoteGroup, room: String?) {
        scope.launch {
            library.setSubGhzGroupAndShellRoom(group.memberIds, group.displayName, room)
        }
    }

    fun deleteSubGhzGroup(group: SubGhzRemoteGroup) {
        scope.launch {
            removeRoutesMatching { r -> r is AppRoute.Fob && r.groupKey == group.groupKey }
            library.deleteSubGhzShellAndItems(group.displayName, group.buttons.map { it.item })
            emit("Deleted ${group.displayName} (${group.buttons.size} keys)")
        }
    }

    fun exportSubGhzGroupMap(group: SubGhzRemoteGroup) {
        val content = SubGhzGroupEngine.exportFlipperSubRemMap(group)
        val safeName = SubGhzGroupEngine.sanitizeFileStem(group.displayName)
        bridge.shareTextFile("$safeName.txt", content, "Export Flipper Sub-GHz Remote map").fold(emit) {
            emitError(it.message ?: "Could not export SubRem map")
        }
    }

    private fun copyPlainText(label: String, text: String) {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    // --- Phone NFC ---

    fun openScanCard() {
        pushRoute(AppRoute.ScanCard)
        if (!nfc.isScanning.value) {
            startNfcScanAndOpen()
        }
    }

    fun setKeepIsoDepSak(enabled: Boolean) {
        _keepIsoDepSak.value = enabled
        uiPrefs.edit().putBoolean(KEY_NFC_KEEP_ISO_DEP_SAK, enabled).apply()
    }

    fun toggleNfcScan() {
        if (nfc.isScanning.value) {
            nfc.stopScanning()
            return
        }
        startNfcScanAndOpen()
    }

    private fun startNfcScanAndOpen() {
        nfc.startScanning(
            onScanned = { scanned ->
                scanned.hceProbe?.let { probe ->
                    emit(hceProbeMessage(probe, readerUidHex = scanned.uidHex))
                    return@startScanning
                }
                scope.launch {
                    val result = library.saveOrFindNfcCard(
                        rawName = scanned.suggestedName,
                        uidHex = scanned.uidHex,
                        deviceType = scanned.deviceType,
                        content = scanned.flipperFileContent,
                    )
                    val title = RemoteDisplayFormat.displayTitle(result.item.title, result.item.category)
                    val prefix = if (result.alreadyExisted) "Found" else "Scanned"
                    emit("$prefix $title (${scanned.uidHex})")
                    finishSetupTo(AppRoute.Card(result.item.id))
                }
            },
            onError = emitError,
        )
    }

    fun startHce(card: NfcCardProfile) {
        _notificationPermissionRequests.tryEmit(Unit)
        runNfcTransition {
            nfc.startHceEmulation(card).fold(
                onSuccess = { app.haptics.perform(HapticCue.PRIMARY_KEY) },
                onFailure = { emitError(it.message ?: "Phone HCE failed") },
            )
        }
    }

    fun startRootUid(card: NfcCardProfile) {
        _notificationPermissionRequests.tryEmit(Unit)
        runNfcTransition {
            nfc.startRootUidEmulation(card, keepIsoDepSak = _keepIsoDepSak.value).fold(
                onSuccess = { app.haptics.perform(HapticCue.PRIMARY_KEY) },
                onFailure = { emitError(it.message ?: "Could not broadcast card") },
            )
        }
    }

    fun refreshBroadcastNotification() {
        nfc.refreshBroadcastNotification()
    }

    fun stopNfcEmulation() = runNfcTransition {
        nfc.stopEmulation().fold(
            onSuccess = { app.haptics.perform(HapticCue.PRIMARY_KEY) },
            onFailure = { emitError(it.message ?: "Could not stop broadcast") },
        )
    }

    fun restoreStockNfc() = runNfcTransition {
        nfc.restoreStockNfcConfig().fold(
            onSuccess = {
                app.haptics.perform(HapticCue.PRIMARY_KEY)
                emit("Stopped broadcasting")
            },
            onFailure = { emitError(it.message ?: "Could not stop broadcast") },
        )
    }

    /** One NFC transition at a time; busy flips before launch so a double tap cannot queue a second one. */
    private fun runNfcTransition(block: suspend () -> Unit) {
        if (_nfcBusy.value) return
        _nfcBusy.value = true
        scope.launch {
            try {
                block()
            } finally {
                _nfcBusy.value = false
            }
        }
    }

    fun dismissNfcError() {
        nfc.clearError()
    }

    fun sendNfcCardToOfficialFlipper(card: NfcCardProfile) {
        val item = library.items.value.firstOrNull { it.id == card.id }
        if (item == null) emitError("Card file not found") else sendItemToOfficialFlipper(item)
    }

    fun sendRfidKeyToOfficialFlipper(rfid: RfidKeyProfile) {
        val item = library.items.value.firstOrNull { it.id == rfid.id }
        if (item == null) emitError("RFID file not found") else sendItemToOfficialFlipper(item)
    }

    private fun refreshNfcCards(items: List<SavedItem>) {
        val signature = computeNfcRfidSignature(items)
        val nfcItems = items.filter { it.kind == ItemKind.NFC }
        val rfidItems = items.filter { it.kind == ItemKind.RFID }
        if (nfcItems.isEmpty() && rfidItems.isEmpty()) {
            nfcRefreshJob?.cancel()
            nfcRfidParsed.record(signature, emptyMap())
            _nfcCards.value = emptyList()
            _rfidKeys.value = emptyList()
            return
        }
        nfcRefreshJob?.cancel()
        nfcRefreshJob = scope.launch(Dispatchers.IO) {
            val stamps = buildMap(nfcItems.size + rfidItems.size) {
                for (item in nfcItems) {
                    val f = File(item.absolutePath)
                    put(item.absolutePath, f.lastModified() to f.length())
                }
                for (item in rfidItems) {
                    val f = File(item.absolutePath)
                    put(item.absolutePath, f.lastModified() to f.length())
                }
            }
            if (nfcRfidParsed.matches(signature, stamps)) return@launch
            val cards = nfcItems.mapNotNull { item ->
                if (!isActive) return@launch
                val text = runCatching { File(item.absolutePath).readText() }.getOrNull() ?: return@mapNotNull null
                FlipperNfcCardParser.parse(item.id, item.title, text)
            }
            val rfids = rfidItems.mapNotNull { item ->
                if (!isActive) return@launch
                val text = runCatching { File(item.absolutePath).readText() }.getOrNull() ?: return@mapNotNull null
                FlipperRfidKeyParser.parse(item.id, item.title, text)
            }
            if (!isActive) return@launch
            nfcRfidParsed.record(signature, stamps)
            _nfcCards.value = cards
            _rfidKeys.value = rfids
        }
    }

    internal data class NfcRfidSignatureKey(
        val id: String,
        val kind: ItemKind,
        val title: String,
        val absolutePath: String,
        val subtitleDetail: String,
    )

    internal enum class QuickNfcAction {
        STOP,
        START_ROOT_UID,
        START_HCE,
    }

    companion object {
        internal const val UI_PREFS_NAME = "flipper_remote_ui_prefs"
        internal const val KEY_NFC_KEEP_ISO_DEP_SAK = "nfc_keep_iso_dep_sak"

        internal fun resolveQuickNfcAction(
            nfcState: PhoneNfcState,
            capabilities: PhoneNfcCapabilities,
            activeRootOverrideCardId: String?,
            hasOfficialSu: Boolean,
            itemId: String,
        ): QuickNfcAction {
            val isThisActive =
                (nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == itemId) ||
                    (nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == itemId) ||
                    activeRootOverrideCardId == itemId
            return when {
                isThisActive -> QuickNfcAction.STOP
                capabilities.hasSuBinary || hasOfficialSu -> QuickNfcAction.START_ROOT_UID
                else -> QuickNfcAction.START_HCE
            }
        }

        internal fun shouldDissolveFobGroupOnRemove(group: SubGhzRemoteGroup): Boolean =
            !group.isShell && (group.buttons.size <= 1 || (!group.isExplicitGroup && group.buttons.size <= 2))

        internal fun computeNfcRfidSignature(items: List<SavedItem>): List<NfcRfidSignatureKey> =
            items.mapNotNull { item ->
                if (item.kind == ItemKind.NFC || item.kind == ItemKind.RFID) {
                    NfcRfidSignatureKey(
                        id = item.id,
                        kind = item.kind,
                        title = item.title,
                        absolutePath = item.absolutePath,
                        subtitleDetail = item.subtitleDetail,
                    )
                } else {
                    null
                }
            }
    }
}
