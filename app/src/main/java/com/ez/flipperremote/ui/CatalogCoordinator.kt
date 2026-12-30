package com.ez.flipperremote.ui

import androidx.compose.runtime.Stable
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.recovery.IrRecoveryEngine
import com.ez.flipperremote.recovery.IrScanProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes catalog AC preview test transmits while coalescing superseded queued states
 * and skipping invalidated requests (close, preview switch, or app backgrounding).
 */
internal class CoalescingAcTestRunner(
    private val scope: CoroutineScope,
    private val isTargetCurrent: (String?) -> Boolean,
    private val transmit: suspend (IrBurst) -> Result<Unit>,
    private val onSuccess: (targetKey: String?, family: AcProtocolFamily, state: AcState, isLatest: Boolean) -> Unit,
    private val onFailure: (targetKey: String?, error: Throwable, isLatest: Boolean) -> Unit,
) {
    private val seq = AtomicLong(0L)
    private val mutex = Mutex()

    fun invalidate() {
        seq.incrementAndGet()
    }

    fun submit(
        family: AcProtocolFamily,
        state: AcState,
        targetKey: String?,
    ): Job {
        val reqId = seq.incrementAndGet()
        return scope.launch {
            mutex.withLock {
                if (seq.get() != reqId) return@withLock
                if (!isTargetCurrent(targetKey)) return@withLock
                val burst = StatefulAcEncoder.encode(family, state)
                transmit(burst).fold(
                    onSuccess = {
                        onSuccess(targetKey, family, state, seq.get() == reqId)
                    },
                    onFailure = { err ->
                        onFailure(targetKey, err, seq.get() == reqId)
                    },
                )
            }
        }
    }
}

/**
 * Owns multi-catalog browsing, search, preview, offline pack caching, and home search suggestions.
 */
@Stable
class CatalogCoordinator(
    private val app: FlipperRemoteApp,
    private val scope: CoroutineScope,
    private val pushRoute: (AppRoute) -> Unit,
    private val finishSetupTo: (AppRoute) -> Unit,
    private val onSavedRemote: (SavedItem, AcState?, Boolean) -> Unit,
    private val emit: (String) -> Unit,
    private val emitError: (String) -> Unit,
) {
    private val irdb get() = app.irdbRepository
    private val ir get() = app.irTransmitter
    private val library get() = app.libraryRepository

    private val quickBlastSeq = AtomicLong(0L)
    private val previewSeq = AtomicLong(0L)
    private val autoBlastGen = AtomicLong(0L)
    private val saveBusy = AtomicBoolean(false)
    private var lastConfirmedPreviewAcState: AcState? = null
    private val acTestRunner = CoalescingAcTestRunner(
        scope = scope,
        isTargetCurrent = { targetKey ->
            targetKey == null || _irdbUi.value.previewEntry?.uniqueKey == targetKey
        },
        transmit = { burst -> ir.transmitBurstDirect(burst) },
        onSuccess = { targetKey, family, state, isLatest ->
            lastConfirmedPreviewAcState = state
            val snapshot = StatefulAcEncoder.exportSnapshotIrFile(family, state)
            _irdbUi.update { cur ->
                if (targetKey != null && cur.previewEntry?.uniqueKey != targetKey) {
                    cur
                } else if (isLatest) {
                    cur.copy(
                        previewAcState = state,
                        previewRawContent = snapshot,
                        previewIrPulseTick = cur.previewIrPulseTick + 1,
                    )
                } else {
                    cur.copy(
                        previewRawContent = snapshot,
                        previewIrPulseTick = cur.previewIrPulseTick + 1,
                    )
                }
            }
        },
        onFailure = { targetKey, err, isLatest ->
            val fallback = lastConfirmedPreviewAcState
            if (fallback != null && isLatest) {
                _irdbUi.update { cur ->
                    if (targetKey != null && cur.previewEntry?.uniqueKey != targetKey) {
                        cur
                    } else {
                        cur.copy(previewAcState = fallback)
                    }
                }
            }
            emitError(err.message ?: "No IR output available")
        },
    )
    private var initJob: Job? = null
    private var sourceJob: Job? = null
    private var irdbSearchJob: Job? = null
    private var brandsJob: Job? = null
    private var homeCatalogSearchJob: Job? = null
    private var quickBlastJob: Job? = null
    private var previewJob: Job? = null
    private var openEntryJob: Job? = null
    private var packDownloadJob: Job? = null

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _homeCatalogSuggestion = MutableStateFlow(HomeCatalogSuggestion())
    val homeCatalogSuggestion: StateFlow<HomeCatalogSuggestion> = _homeCatalogSuggestion.asStateFlow()

    private val _irdbUi = MutableStateFlow(IrdbUiState())
    val irdbUi: StateFlow<IrdbUiState> = _irdbUi.asStateFlow()

    private val _irdbQuery = MutableStateFlow("")
    val irdbQuery: StateFlow<String> = _irdbQuery.asStateFlow()

    private val _catalogTotalCount = MutableStateFlow(12_737)
    val catalogTotalCount: StateFlow<Int> = _catalogTotalCount.asStateFlow()

    private val _catalogCachedCount = MutableStateFlow(0)
    val catalogCachedCount: StateFlow<Int> = _catalogCachedCount.asStateFlow()

    private fun refreshCachedCount() {
        _catalogCachedCount.value = irdb.getCachedCount()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        homeCatalogSearchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            _homeCatalogSuggestion.value = HomeCatalogSuggestion()
            return
        }
        homeCatalogSearchJob = scope.launch {
            delay(120L)
            val res = irdb.searchCatalog(
                query = trimmed,
                includeConverted = false,
                dedupMirrors = true,
                limit = 3,
            )
            _homeCatalogSuggestion.value = HomeCatalogSuggestion(
                query = trimmed,
                items = res.items,
                totalMatchedCount = res.totalMatchedCount,
            )
        }
    }

    internal fun cancelPendingOpenEntry() {
        openEntryJob?.cancel()
        openEntryJob = null
    }

    internal fun onAppBackgrounded() {
        autoBlastGen.incrementAndGet()
        quickBlastSeq.incrementAndGet()
        quickBlastJob?.cancel()
        quickBlastJob = null
        acTestRunner.invalidate()
        _irdbUi.update { cur ->
            if (cur.quickBlastingKey != null) cur.copy(quickBlastingKey = null) else cur
        }
    }

    internal fun onLeaveFindRemote() {
        ir.stopContinuous()
        openEntryJob?.cancel()
        openEntryJob = null
        autoBlastGen.incrementAndGet()
        quickBlastSeq.incrementAndGet()
        quickBlastJob?.cancel()
        quickBlastJob = null
        previewSeq.incrementAndGet()
        acTestRunner.invalidate()
        previewJob?.cancel()
        previewJob = null
        _irdbUi.update { cur ->
            if (cur.previewLoading || cur.quickBlastingKey != null) {
                cur.copy(previewLoading = false, quickBlastingKey = null)
            } else {
                cur
            }
        }
    }

    fun openFindRemote(
        categoryFilter: String? = null,
        initialQuery: String? = null,
    ) {
        openEntryJob?.cancel()
        openEntryJob = null
        previewSeq.incrementAndGet()
        acTestRunner.invalidate()
        previewJob?.cancel()
        previewJob = null
        if (initialQuery != null) {
            _irdbQuery.value = initialQuery
        }
        _irdbUi.update {
            it.copy(
                selectedCategory = categoryFilter ?: if (initialQuery != null) null else it.selectedCategory,
                selectedCategoryGroup = if (categoryFilter != null || initialQuery != null) null else it.selectedCategoryGroup,
                selectedCategoryLabel = categoryFilter ?: if (initialQuery != null) null else it.selectedCategoryLabel,
                selectedBrand = if (categoryFilter != null || initialQuery != null) null else it.selectedBrand,
                previewEntry = null,
                previewLoading = false,
                query = _irdbQuery.value,
            )
        }
        pushRoute(AppRoute.FindRemote)
        loadIrdbIndexIfNeeded(initialCategory = categoryFilter)
    }

    fun previewCatalogEntryFromHome(entry: IrdbRemoteEntry) {
        openEntryJob?.cancel()
        pushRoute(AppRoute.FindRemote)
        openEntryJob = scope.launch {
            val catalog = irdb.getCatalog()
            if (!isActive) return@launch
            _catalogTotalCount.value = catalog.entries.size
            refreshCachedCount()
            val cats = if (_irdbUi.value.categories.isEmpty()) irdb.getCategories(null, _irdbUi.value.dedupMirrors) else _irdbUi.value.categories
            if (!isActive) return@launch
            val q = _searchQuery.value.trim()
            if (q.isNotEmpty()) _irdbQuery.value = q
            val res = irdb.searchCatalog(
                query = _irdbQuery.value,
                category = if (entry.isStatefulAcPreset) "ACs" else null,
                includeConverted = false,
                dedupMirrors = true,
            )
            if (!isActive) return@launch
            _irdbUi.update {
                it.copy(
                    loading = false,
                    totalCount = catalog.entries.size,
                    sources = catalog.sources,
                    categories = cats,
                    selectedCategory = if (entry.isStatefulAcPreset) "ACs" else null,
                    selectedCategoryGroup = null,
                    selectedCategoryLabel = if (entry.isStatefulAcPreset) "ACs" else null,
                    selectedBrand = null,
                    query = _irdbQuery.value,
                    parsedQuery = res.parsedQuery,
                    results = res.items,
                    totalMatchedCount = res.totalMatchedCount,
                    excludedConvertedCount = res.excludedConvertedCount,
                    cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot(),
                )
            }
            previewIrdbEntry(entry)
        }
    }

    fun openStatefulAcFamily(family: AcProtocolFamily) {
        openEntryJob?.cancel()
        openEntryJob = scope.launch {
            val catalog = irdb.getCatalog()
            if (!isActive) return@launch
            val entry = catalog.entries.firstOrNull { IrdbIndexEngine.resolveStatefulAcFamily(it) == family }
            if (entry == null) {
                emitError("AC preset for ${family.displayName} not found")
                return@launch
            }
            if (_irdbUi.value.categories.isEmpty()) {
                val cats = irdb.getCategories(null, _irdbUi.value.dedupMirrors)
                val res = irdb.searchCatalog(category = "ACs", includeConverted = false, dedupMirrors = true)
                if (!isActive) return@launch
                _irdbUi.update {
                    it.copy(
                        totalCount = catalog.entries.size,
                        sources = catalog.sources,
                        categories = cats,
                        selectedCategory = "ACs",
                        selectedCategoryGroup = null,
                        selectedCategoryLabel = "ACs",
                        selectedBrand = null,
                        results = res.items,
                        totalMatchedCount = res.totalMatchedCount,
                        excludedConvertedCount = res.excludedConvertedCount,
                        cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot(),
                    )
                }
            }
            if (!isActive) return@launch
            pushRoute(AppRoute.FindRemote)
            previewIrdbEntry(entry)
        }
    }

    internal fun ensureIndexLoaded() {
        if (_irdbUi.value.categories.isEmpty()) {
            loadIrdbIndexIfNeeded()
        }
    }

    private fun loadIrdbIndexIfNeeded(initialCategory: String? = null) {
        if (_irdbUi.value.categories.isNotEmpty()) {
            if (initialCategory != null) {
                _irdbUi.update {
                    it.copy(
                        selectedCategory = initialCategory,
                        selectedCategoryGroup = null,
                        selectedCategoryLabel = initialCategory,
                        selectedBrand = null,
                    )
                }
            }
            refreshIrdbResults(debounceMs = 0L)
            refreshIrdbBrands()
            return
        }
        if (initJob?.isActive == true) return
        initJob = scope.launch {
            _irdbUi.update { it.copy(loading = true) }
            try {
                val catalog = irdb.getCatalog()
                _catalogTotalCount.value = catalog.entries.size
            refreshCachedCount()
                val ui = _irdbUi.value
                val cats = irdb.getCategories(ui.selectedSourceId, ui.dedupMirrors)
                val cat = initialCategory ?: ui.selectedCategory
                _irdbUi.update { cur ->
                    cur.copy(
                        loading = false,
                        totalCount = catalog.entries.size,
                        sources = catalog.sources,
                        categories = cats,
                        selectedCategory = cur.selectedCategory ?: cat,
                        selectedCategoryLabel = cur.selectedCategoryLabel ?: cat,
                        cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot(),
                    )
                }
                refreshIrdbBrands()
                refreshIrdbResults(debounceMs = 0L)
            } finally {
                _irdbUi.update { if (it.loading) it.copy(loading = false) else it }
            }
        }
    }

    fun setIrdbQuery(query: String) {
        if (_irdbQuery.value == query) return
        _irdbQuery.value = query
        _irdbUi.update { it.copy(query = query) }
        refreshIrdbResults(debounceMs = 120L)
    }

    fun selectIrdbSource(sourceId: Int?) {
        sourceJob?.cancel()
        sourceJob = scope.launch {
            val dedup = _irdbUi.value.dedupMirrors
            val cats = irdb.getCategories(sourceId, dedup)
            if (!isActive) return@launch
            val catNames = cats.mapTo(HashSet()) { it.name }
            _irdbUi.update { cur ->
                val validCat = cur.selectedCategory?.takeIf { it in catNames }
                val validGroup = cur.selectedCategoryGroup
                    ?.filterTo(LinkedHashSet()) { it in catNames }
                    ?.takeIf { it.isNotEmpty() }
                val categoryInvalidated =
                    (cur.selectedCategory != null && validCat == null) ||
                        (cur.selectedCategoryGroup != null && validGroup == null)
                val nextLabel = when {
                    validCat != null -> cur.selectedCategoryLabel ?: validCat
                    validGroup != null -> cur.selectedCategoryLabel
                    else -> null
                }
                val nextBrand = if (categoryInvalidated || (validCat == null && validGroup == null)) {
                    null
                } else {
                    cur.selectedBrand
                }
                cur.copy(
                    selectedSourceId = sourceId,
                    selectedCategory = validCat,
                    selectedCategoryGroup = validGroup,
                    selectedCategoryLabel = nextLabel,
                    selectedBrand = nextBrand,
                    categories = cats,
                )
            }
            refreshIrdbBrands()
            refreshIrdbResults(debounceMs = 0L)
        }
    }

    fun selectIrdbCategory(category: String?) {
        selectIrdbCategoryTile(category = category, categoryGroup = null, label = category)
    }

    fun selectIrdbCategoryTile(
        category: String?,
        categoryGroup: Set<String>? = null,
        label: String? = category,
    ) {
        _irdbUi.update {
            it.copy(
                selectedCategory = category,
                selectedCategoryGroup = categoryGroup,
                selectedCategoryLabel = label,
                selectedBrand = null,
            )
        }
        refreshIrdbBrands()
        refreshIrdbResults(debounceMs = 0L)
    }

    fun selectIrdbBrand(brand: String?) {
        _irdbUi.update { it.copy(selectedBrand = brand) }
        refreshIrdbResults(debounceMs = 0L)
    }

    fun setIrdbProtocolFilter(protocol: String?, rawOnly: Boolean = false) {
        _irdbUi.update { it.copy(protocolFilter = protocol, rawOnlyFilter = rawOnly) }
        refreshIrdbResults(debounceMs = 0L)
    }

    fun setIrdbIncludeConverted(include: Boolean) {
        _irdbUi.update { it.copy(includeConverted = include) }
        refreshIrdbBrands()
        refreshIrdbResults(debounceMs = 0L)
    }

    fun setIrdbCachedOnly(cachedOnly: Boolean) {
        _irdbUi.update { it.copy(cachedOnlyFilter = cachedOnly) }
        refreshIrdbResults(debounceMs = 0L)
    }

    fun setIrdbDedupMirrors(dedup: Boolean) {
        _irdbUi.update { it.copy(dedupMirrors = dedup) }
        sourceJob?.cancel()
        sourceJob = scope.launch {
            val srcId = _irdbUi.value.selectedSourceId
            val cats = irdb.getCategories(srcId, dedup)
            if (!isActive) return@launch
            _irdbUi.update { cur ->
                if (cur.dedupMirrors == dedup && cur.selectedSourceId == srcId) cur.copy(categories = cats) else cur
            }
        }
        refreshIrdbBrands()
        refreshIrdbResults(debounceMs = 0L)
    }

    fun clearIrdbFilters() {
        val hadSourceFilter = _irdbUi.value.selectedSourceId != null
        val hadNonDefaultDedup = !_irdbUi.value.dedupMirrors
        _irdbQuery.value = ""
        sourceJob?.cancel()
        brandsJob?.cancel()
        _irdbUi.update {
            it.copy(
                query = "",
                selectedSourceId = null,
                selectedCategory = null,
                selectedCategoryGroup = null,
                selectedCategoryLabel = null,
                selectedBrand = null,
                brands = emptyList(),
                protocolFilter = null,
                rawOnlyFilter = false,
                includeConverted = false,
                cachedOnlyFilter = false,
                dedupMirrors = true,
            )
        }
        if (hadSourceFilter || hadNonDefaultDedup) {
            sourceJob = scope.launch {
                val cats = irdb.getCategories(null, dedupMirrors = true)
                if (!isActive) return@launch
                _irdbUi.update { cur ->
                    if (cur.selectedSourceId == null && cur.dedupMirrors) cur.copy(categories = cats) else cur
                }
            }
        }
        refreshIrdbResults(debounceMs = 0L)
    }

    private fun refreshIrdbBrands() {
        brandsJob?.cancel()
        val ui = _irdbUi.value
        if (ui.selectedCategory == null && ui.selectedCategoryGroup == null) {
            _irdbUi.update { it.copy(brands = emptyList()) }
            return
        }
        val targetCat = ui.selectedCategory
        val targetGroup = ui.selectedCategoryGroup
        val targetSourceId = ui.selectedSourceId
        val includeConv = ui.includeConverted
        val dedup = ui.dedupMirrors
        brandsJob = scope.launch {
            val brands = irdb.getBrands(
                category = targetCat,
                categoryGroup = targetGroup,
                includeConverted = includeConv,
                dedupMirrors = dedup,
                sourceId = targetSourceId,
            )
            if (!isActive) return@launch
            _irdbUi.update { cur ->
                if (cur.selectedCategory == targetCat &&
                    cur.selectedCategoryGroup == targetGroup &&
                    cur.selectedSourceId == targetSourceId &&
                    cur.includeConverted == includeConv &&
                    cur.dedupMirrors == dedup
                ) {
                    cur.copy(brands = brands)
                } else {
                    cur
                }
            }
        }
    }

    private fun refreshIrdbResults(debounceMs: Long = 0L) {
        irdbSearchJob?.cancel()
        irdbSearchJob = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val ui = _irdbUi.value
            val q = _irdbQuery.value
            val res = irdb.searchCatalog(
                query = q,
                category = ui.selectedCategory,
                categoryGroup = ui.selectedCategoryGroup,
                brandExact = ui.selectedBrand,
                sourceId = ui.selectedSourceId,
                protocolFilter = ui.protocolFilter,
                rawOnly = ui.rawOnlyFilter,
                includeConverted = ui.includeConverted,
                cachedOnly = ui.cachedOnlyFilter,
                dedupMirrors = ui.dedupMirrors,
            )
            _irdbUi.update {
                it.copy(
                    query = q,
                    parsedQuery = res.parsedQuery,
                    results = res.items,
                    totalMatchedCount = res.totalMatchedCount,
                    excludedConvertedCount = res.excludedConvertedCount,
                    cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot(),
                )
            }
        }
    }

    fun quickBlastCatalogEntry(entry: IrdbRemoteEntry) {
        val reqId = quickBlastSeq.incrementAndGet()
        quickBlastJob?.cancel()
        quickBlastJob = scope.launch {
            val family = IrdbIndexEngine.resolveStatefulAcFamily(entry)
            if (family != null) {
                _irdbUi.update { if (it.quickBlastingKey != null) it.copy(quickBlastingKey = null) else it }
                val state = AcState(power = true, tempC = 25.coerceIn(family.minTempC, family.maxTempC))
                val burst = StatefulAcEncoder.encode(family, state)
                if (!isActive || reqId != quickBlastSeq.get()) return@launch
                ir.transmitBurstDirect(burst).fold(
                    onSuccess = {
                        _irdbUi.update { it.copy(previewIrPulseTick = it.previewIrPulseTick + 1) }
                    },
                    onFailure = { emitError(it.message ?: "No IR output available") },
                )
                return@launch
            }
            _irdbUi.update { it.copy(quickBlastingKey = entry.uniqueKey) }
            try {
                val fetched = irdb.fetchIrContent(entry)
                refreshCachedCount()
                _irdbUi.update { it.copy(cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot()) }
                if (!isActive || reqId != quickBlastSeq.get()) return@launch
                fetched.fold(
                    onSuccess = { raw ->
                        val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(raw) }
                        if (!isActive || reqId != quickBlastSeq.get()) return@launch
                        val primary = IrPrimarySignalSelector.selectPrimary(signals)
                        if (primary == null) {
                            emitError("No signal in ${entry.model}")
                            return@launch
                        }
                        ir.transmitOnce(primary).fold(
                            onSuccess = {
                                _irdbUi.update { it.copy(previewIrPulseTick = it.previewIrPulseTick + 1) }
                            },
                            onFailure = { emitError(it.message ?: "No IR output available") },
                        )
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        emitError(err.message ?: "Download failed")
                    },
                )
            } finally {
                _irdbUi.update {
                    if (it.quickBlastingKey == entry.uniqueKey) it.copy(quickBlastingKey = null) else it
                }
            }
        }
    }

    fun blastFanPwm12PrefixQuick(prefixHex: String) {
        val sig = IrRecoveryEngine.buildScanSignal(
            protocol = IrScanProtocol.FAN_PWM_12,
            addressRaw = prefixHex,
            commandCode = 0x02,
            name = "On_speed",
        )
        scope.launch {
            ir.transmitOnce(sig).fold(
                onSuccess = {
                    _irdbUi.update { it.copy(previewIrPulseTick = it.previewIrPulseTick + 1) }
                },
                onFailure = { emitError(it.message ?: "No IR output available") },
            )
        }
    }

    fun previewIrdbEntry(
        entry: IrdbRemoteEntry,
        autoBlastPrimary: Boolean = false,
    ) {
        ir.stopContinuous()
        val seq = previewSeq.incrementAndGet()
        val blastGen = autoBlastGen.get()
        acTestRunner.invalidate()
        previewJob?.cancel()
        previewJob = scope.launch {
            val list = _irdbUi.value.results
            val idx = list.indexOfFirst { it.entry.uniqueKey == entry.uniqueKey }
            val family = IrdbIndexEngine.resolveStatefulAcFamily(entry)
            val initialAc = if (family != null) {
                AcState(power = true, tempC = 25.coerceIn(family.minTempC, family.maxTempC))
            } else {
                AcState()
            }
            lastConfirmedPreviewAcState = initialAc
            _irdbUi.update {
                it.copy(
                    previewEntry = entry,
                    previewIndex = idx,
                    previewSignals = emptyList(),
                    previewRawContent = null,
                    previewLoading = true,
                    previewAcState = initialAc,
                    previewShowCodes = false,
                    previewConfirmedWorkingKeys = emptySet(),
                )
            }
            try {
                irdb.fetchIrContent(entry).fold(
                    onSuccess = { raw ->
                        if (!isActive || previewSeq.get() != seq) return@launch
                        refreshCachedCount()
                        val signals = withContext(Dispatchers.Default) { IrFileCodec.parse(raw) }
                        if (!isActive || previewSeq.get() != seq) return@launch
                        _irdbUi.update { cur ->
                            if (previewSeq.get() != seq || cur.previewEntry?.uniqueKey != entry.uniqueKey) {
                                cur
                            } else {
                                cur.copy(
                                    previewSignals = signals,
                                    previewRawContent = raw,
                                    previewLoading = false,
                                    cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot(),
                                )
                            }
                        }
                        if (shouldRunCatalogAutoBlast(
                                autoBlastRequested = autoBlastPrimary,
                                capturedBlastGen = blastGen,
                                currentBlastGen = autoBlastGen.get(),
                                capturedPreviewSeq = seq,
                                currentPreviewSeq = previewSeq.get(),
                                currentPreviewKey = _irdbUi.value.previewEntry?.uniqueKey,
                                entryKey = entry.uniqueKey,
                            )
                        ) {
                            if (family != null) {
                                blastStatefulAcTest(family, power = true)
                            } else {
                                val primary = IrPrimarySignalSelector.selectPrimary(signals)
                                if (primary != null) {
                                    ir.transmitOnce(primary).onSuccess {
                                        _irdbUi.update { it.copy(previewIrPulseTick = it.previewIrPulseTick + 1) }
                                    }.onFailure { emitError(it.message ?: "IR transmit failed") }
                                }
                            }
                        }
                        // Prefetch next 2 entries as children of previewJob so stepping/closing cancels them.
                        if (idx >= 0 && list.size > 1 && isActive && previewSeq.get() == seq) {
                            for (offset in 1..2) {
                                val nextItem = list.getOrNull(idx + offset) ?: continue
                                if (!nextItem.entry.isStatefulAcPreset) {
                                    launch(Dispatchers.IO) {
                                        irdb.fetchIrContent(nextItem.entry)
                                        if (isActive && previewSeq.get() == seq) {
                                            _irdbUi.update { it.copy(cachedUniqueKeys = irdb.getCachedUniqueKeysSnapshot()) }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val isCurrent = isActive && previewSeq.get() == seq
                        if (isCurrent && _irdbUi.value.previewEntry?.uniqueKey == entry.uniqueKey) {
                            emitError(err.message ?: "Download failed")
                        }
                    },
                )
            } finally {
                _irdbUi.update { cur ->
                    if (cur.previewLoading && (previewSeq.get() == seq || cur.previewEntry?.uniqueKey == entry.uniqueKey)) {
                        cur.copy(previewLoading = false)
                    } else {
                        cur
                    }
                }
            }
        }
    }

    fun stepIrdbPreview(delta: Int, autoBlastPrimary: Boolean = false) {
        ir.stopContinuous()
        val ui = _irdbUi.value
        val list = ui.results
        if (list.isEmpty()) return
        val cur = if (ui.previewIndex in list.indices) ui.previewIndex else 0
        val next = (cur + delta + list.size) % list.size
        previewIrdbEntry(list[next].entry, autoBlastPrimary = autoBlastPrimary)
    }

    fun togglePreviewShowCodes() {
        _irdbUi.update { it.copy(previewShowCodes = !it.previewShowCodes) }
    }

    fun togglePreviewWorkingKey(signalName: String) {
        _irdbUi.update { cur ->
            val next = if (signalName in cur.previewConfirmedWorkingKeys) {
                cur.previewConfirmedWorkingKeys - signalName
            } else {
                cur.previewConfirmedWorkingKeys + signalName
            }
            cur.copy(previewConfirmedWorkingKeys = next)
        }
    }

    fun transmitPreviewSignalOnce(signal: IrSignal) {
        scope.launch {
            ir.transmitOnce(signal).fold(
                onSuccess = {
                    _irdbUi.update { it.copy(previewIrPulseTick = it.previewIrPulseTick + 1) }
                },
                onFailure = { emitError(it.message ?: "IR transmit failed") },
            )
        }
    }

    fun blastStatefulAcTest(family: AcProtocolFamily, power: Boolean) {
        val ui = _irdbUi.value
        val curState = ui.previewAcState
        val state = curState.copy(
            power = power,
            tempC = curState.tempC.coerceIn(family.minTempC, family.maxTempC),
        )
        blastStatefulAcTestInternal(family, state, ui.previewEntry?.uniqueKey)
    }

    fun adjustPreviewAcTemp(family: AcProtocolFamily, delta: Int) {
        var nextState: AcState? = null
        var targetKey: String? = null
        var changed = false
        _irdbUi.update { ui ->
            targetKey = ui.previewEntry?.uniqueKey
            val nextTemp = (ui.previewAcState.tempC + delta).coerceIn(family.minTempC, family.maxTempC)
            if (nextTemp == ui.previewAcState.tempC && ui.previewAcState.power) {
                return@update ui
            }
            changed = true
            val updated = ui.previewAcState.copy(tempC = nextTemp, power = true)
            nextState = updated
            ui.copy(previewAcState = updated)
        }
        if (!changed) return
        blastStatefulAcTestInternal(family, nextState ?: return, targetKey)
    }

    private fun blastStatefulAcTestInternal(
        family: AcProtocolFamily,
        state: AcState,
        targetKey: String?,
    ) {
        acTestRunner.submit(family = family, state = state, targetKey = targetKey)
    }

    fun closeIrdbPreview() {
        ir.stopContinuous()
        autoBlastGen.incrementAndGet()
        previewSeq.incrementAndGet()
        acTestRunner.invalidate()
        previewJob?.cancel()
        previewJob = null
        openEntryJob?.cancel()
        openEntryJob = null
        _irdbUi.update {
            it.copy(
                previewEntry = null,
                previewIndex = -1,
                previewSignals = emptyList(),
                previewRawContent = null,
                previewLoading = false,
                previewConfirmedWorkingKeys = emptySet(),
                previewShowCodes = false,
            )
        }
    }

    fun savePreviewedIrdbRemote(
        pin: Boolean = true,
        sendToFlipper: Boolean = false,
        customName: String? = null,
        room: String? = null,
    ) {
        val ui = _irdbUi.value
        val entry = ui.previewEntry ?: return
        val raw = ui.previewRawContent ?: return
        if (!saveBusy.compareAndSet(false, true)) return
        _isSaving.value = true
        scope.launch {
            try {
                val defaultName = CatalogPresetLabel.defaultSaveName(entry)
                val saved = library.saveFile(
                    kind = ItemKind.IR,
                    rawName = customName?.trim()?.ifEmpty { null } ?: defaultName,
                    content = raw,
                    pin = pin,
                    room = room,
                    category = DeviceCategory.fromCatalogCategory(entry.category),
                )
                val seededAc = if (entry.isStatefulAcPreset) {
                    val acState = ui.previewAcState
                    library.setLastAcState(saved.id, PersistedAcState.from(acState))
                    acState
                } else {
                    null
                }
                closeIrdbPreview()
                emit("Saved ${saved.title}")
                onSavedRemote(saved, seededAc, sendToFlipper)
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

    fun downloadIrdbCategoryPack(category: String) {
        packDownloadJob?.cancel()
        val srcId = _irdbUi.value.selectedSourceId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val finalProgress = irdb.downloadCategoryPack(category, srcId) { prog ->
                    if (isActive && packDownloadJob === self) {
                        _irdbUi.update { it.copy(packProgress = prog) }
                    }
                }
                if (!isActive || packDownloadJob !== self) return@launch
                val dedup = _irdbUi.value.dedupMirrors
                val cats = irdb.getCategories(srcId, dedup)
                val cachedKeys = irdb.getCachedUniqueKeysSnapshot()
                refreshCachedCount()
                _irdbUi.update { cur ->
                    if (cur.selectedSourceId == srcId && cur.dedupMirrors == dedup) {
                        cur.copy(categories = cats, cachedUniqueKeys = cachedKeys, packProgress = null)
                    } else {
                        cur.copy(cachedUniqueKeys = cachedKeys, packProgress = null)
                    }
                }
                val succeeded = finalProgress.completed - finalProgress.failed
                if (succeeded == 0 && finalProgress.total > 0) {
                    emitError("Download failed for $category (0/${finalProgress.total})")
                } else {
                    emit("Cached $category ($succeeded/${finalProgress.total})")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emitError(t.message ?: "Download failed")
            } finally {
                if (packDownloadJob === self) {
                    _irdbUi.update { it.copy(packProgress = null) }
                }
            }
        }
        packDownloadJob = job
        job.start()
    }

    fun cancelIrdbPackDownload() {
        packDownloadJob?.cancel()
        packDownloadJob = null
        _irdbUi.update { it.copy(packProgress = null) }
    }

    companion object {
        internal fun shouldRunCatalogAutoBlast(
            autoBlastRequested: Boolean,
            capturedBlastGen: Long,
            currentBlastGen: Long,
            capturedPreviewSeq: Long,
            currentPreviewSeq: Long,
            currentPreviewKey: String?,
            entryKey: String,
        ): Boolean = autoBlastRequested &&
            capturedBlastGen == currentBlastGen &&
            capturedPreviewSeq == currentPreviewSeq &&
            currentPreviewKey == entryKey
    }
}
