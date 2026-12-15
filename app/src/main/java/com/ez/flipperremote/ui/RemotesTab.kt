package com.ez.flipperremote.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private class RemotesDialogState {
    var showAddSheet by mutableStateOf(false)
    var showSectionJumpSheet by mutableStateOf(false)
    var itemActionTarget by mutableStateOf<SavedItem?>(null)
    var editItemTarget by mutableStateOf<SavedItem?>(null)
    var deleteItemTarget by mutableStateOf<SavedItem?>(null)
    var groupActionTarget by mutableStateOf<SubGhzRemoteGroup?>(null)
    var editGroupTarget by mutableStateOf<SubGhzRemoteGroup?>(null)
    var deleteGroupTarget by mutableStateOf<SubGhzRemoteGroup?>(null)
    var roomPickerTarget by mutableStateOf<SavedItem?>(null)
    var groupRoomPickerTarget by mutableStateOf<SubGhzRemoteGroup?>(null)
    var categoryPickerTarget by mutableStateOf<SavedItem?>(null)
    var saveTemplateTarget by mutableStateOf<SubGhzRemoteGroup?>(null)
    var mergeItemTarget by mutableStateOf<SavedItem?>(null)
}

@Composable
fun RemotesTab(
    viewModel: MainViewModel,
    listState: LazyListState = rememberLazyListState(),
    onImportFile: () -> Unit,
) {
    val allItems by viewModel.items.collectAsState()
    val subGhzShells by viewModel.devices.subGhzShells.collectAsState()
    val subGhzTemplates by viewModel.devices.subGhzTemplates.collectAsState()
    val query by viewModel.catalog.searchQuery.collectAsState()
    val homeCatalog by viewModel.catalog.homeCatalogSuggestion.collectAsState()
    val navMode by viewModel.deviceListNavMode.collectAsState()
    val dockPosition by viewModel.deviceDockPosition.collectAsState()
    val quickNavPosition by viewModel.deviceQuickNavPosition.collectAsState()
    val listAnchor by viewModel.deviceListAnchor.collectAsState()
    val searchOnTop = dockPosition == DeviceDockPosition.TOP
    val quickNavOnTop = quickNavPosition == DeviceDockPosition.TOP
    val bottomAnchored = listAnchor == DeviceListAnchor.BOTTOM
    val nfcState by viewModel.devices.nfcState.collectAsState()
    val officialStatus by viewModel.officialStatus.collectAsState()
    val miRemoteCanImport by viewModel.miRemoteCanImport.collectAsState()
    val pullBusy by viewModel.pullBusy.collectAsState()
    val miImportBusy by viewModel.miImportBusy.collectAsState()
    val catalogTotalCount by viewModel.catalog.catalogTotalCount.collectAsState()
    val canSyncFlipper = officialStatus.isInstalled

    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val dialogs = remember { RemotesDialogState() }
    var pinnedNavSlot by remember { mutableStateOf<Int?>(null) }
    var containerWidthPx by remember { mutableIntStateOf(0) }
    var topDockHeightPx by remember { mutableIntStateOf(0) }
    var bottomDockHeightPx by remember { mutableIntStateOf(0) }
    var hintWidthPx by remember { mutableIntStateOf(0) }
    var scrubHint by remember { mutableStateOf<Pair<String, Float>?>(null) }
    var lastScrubHint by remember { mutableStateOf("" to 0f) }

    LaunchedEffect(scrubHint) { scrubHint?.let { lastScrubHint = it } }

    val customTemplates = remember(subGhzTemplates) { subGhzTemplates.filterNot { it.builtIn } }
    val (subGhzGroups, standaloneSubs) = remember(allItems, subGhzShells, customTemplates) {
        SubGhzGroupEngine.buildGroups(allItems, subGhzShells, customTemplates)
    }
    val allEntries = remember(allItems, subGhzGroups, standaloneSubs) {
        val nonSub = allItems.filter { it.kind != ItemKind.SUB_GHZ }.map { RemoteListEntry.Single(it) }
        val groupedEntries = subGhzGroups.map { RemoteListEntry.SubGhzGroup(it) }
        val standaloneEntries = standaloneSubs.map { RemoteListEntry.Single(it) }
        (nonSub + groupedEntries + standaloneEntries).sortedWith(
            compareByDescending<RemoteListEntry> { it.isPinned }.thenBy { it.sortTitleLower }
        )
    }
    val filtered = remember(allEntries, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) allEntries else allEntries.filter { it.searchTextLower.contains(q) }
    }
    val isUnfilteredHome = query.isBlank()
    val listLayout = remember(filtered, isUnfilteredHome, navMode) {
        buildRemoteListLayout(filtered, isUnfilteredHome, navMode)
    }
    val scrollAnchors = listLayout.scrollAnchors
    val hasMultipleSections = scrollAnchors.size >= 2
    val showHorizontalNavBar = isUnfilteredHome && hasMultipleSections && navMode != DeviceListNavMode.OFF
    val headerJumpEnabled = navMode == DeviceListNavMode.ICON_RAIL && hasMultipleSections
    val showHomeCatalogStrip = query.trim().length >= 2 && homeCatalog.items.isNotEmpty()

    LaunchedEffect(scrollAnchors, navMode, listAnchor) { pinnedNavSlot = null }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) pinnedNavSlot = null }
    }

    val showTopNav = showHorizontalNavBar && quickNavOnTop
    val showBottomNav = showHorizontalNavBar && !quickNavOnTop
    val showTopDock = searchOnTop || showTopNav
    val showBottomDock = !searchOnTop || showBottomNav

    LaunchedEffect(showTopDock) {
        if (!showTopDock) topDockHeightPx = 0
    }
    LaunchedEffect(showBottomDock) {
        if (!showBottomDock) bottomDockHeightPx = 0
    }

    Box(modifier = Modifier.fillMaxSize().onSizeChanged { containerWidthPx = it.width }) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (showTopDock) {
                DeviceEdgeDock(
                    isTop = true,
                    showSearch = searchOnTop,
                    showNav = showTopNav,
                    query = query,
                    onQueryChange = viewModel.catalog::setSearchQuery,
                    onOpenSettings = viewModel::openSettings,
                    onOpenAdd = { focusManager.clearFocus(); dialogs.showAddSheet = true },
                    navMode = navMode,
                    listState = listState,
                    anchors = scrollAnchors,
                    bottomAnchored = bottomAnchored,
                    pinnedSelectionIndex = pinnedNavSlot,
                    onSelectSlot = { pinnedNavSlot = it },
                    leftInsetPx = with(density) { 16.dp.toPx() },
                    onScrubHint = { scrubHint = it },
                    modifier = Modifier.fillMaxWidth().onSizeChanged { topDockHeightPx = it.height },
                )
            }
            if (searchOnTop && showHomeCatalogStrip) {
                HomeCatalogSuggestionStrip(
                    suggestion = homeCatalog,
                    onSelectEntry = { focusManager.clearFocus(); viewModel.catalog.previewCatalogEntryFromHome(it) },
                    onViewAll = { focusManager.clearFocus(); viewModel.catalog.openFindRemote(initialQuery = homeCatalog.query) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (filtered.isEmpty()) {
                val irTransport by viewModel.irTransportStatus.collectAsState()
                if (showHomeCatalogStrip) {
                    Spacer(modifier = Modifier.weight(1f))
                } else {
                    EmptyRemotesState(
                        hasItems = allEntries.isNotEmpty(),
                        hasIrOutput = irTransport.hasAnyReady,
                        catalogCount = catalogTotalCount,
                        canSyncFlipper = canSyncFlipper,
                        isOfficialFlipperInstalled = officialStatus.isInstalled,
                        canImportMiRemote = miRemoteCanImport,
                        pullBusy = pullBusy,
                        miImportBusy = miImportBusy,
                        onClearFilters = { viewModel.catalog.setSearchQuery("") },
                        onFindRemote = { focusManager.clearFocus(); viewModel.catalog.openFindRemote() },
                        onOpenSettings = { focusManager.clearFocus(); viewModel.openSettings() },
                        onImportMiRemote = { focusManager.clearFocus(); viewModel.importMiRemotePresetsRoot() },
                        onSyncFlipper = { focusManager.clearFocus(); viewModel.pullKeysFromOfficialFlipperRoot() },
                        onImportFiles = { focusManager.clearFocus(); onImportFile() },
                        onOpenFlipper = { focusManager.clearFocus(); viewModel.openOfficialFlipper() },
                        onIdentifyRemote = { focusManager.clearFocus(); viewModel.matchRecovery.openIdentifyRemote() },
                        onScanNfc = { focusManager.clearFocus(); viewModel.devices.openScanCard() },
                        onSubGhzTemplate = { focusManager.clearFocus(); viewModel.devices.openSubGhzTemplateDialog() },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                val irTransport by viewModel.irTransportStatus.collectAsState()
                RemotesLazyList(
                    listLayout = listLayout,
                    listState = listState,
                    bottomAnchored = bottomAnchored,
                    headerJumpEnabled = headerJumpEnabled,
                    nfcState = nfcState,
                    hasPhoneIr = irTransport.hasAnyReady,
                    isFlipperInstalled = officialStatus.isInstalled,
                    viewModel = viewModel,
                    dialogs = dialogs,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            if (!searchOnTop && showHomeCatalogStrip) {
                HomeCatalogSuggestionStrip(
                    suggestion = homeCatalog,
                    onSelectEntry = { focusManager.clearFocus(); viewModel.catalog.previewCatalogEntryFromHome(it) },
                    onViewAll = { focusManager.clearFocus(); viewModel.catalog.openFindRemote(initialQuery = homeCatalog.query) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (showBottomDock) {
                DeviceEdgeDock(
                    isTop = false,
                    showSearch = !searchOnTop,
                    showNav = showBottomNav,
                    query = query,
                    onQueryChange = viewModel.catalog::setSearchQuery,
                    onOpenSettings = viewModel::openSettings,
                    onOpenAdd = { focusManager.clearFocus(); dialogs.showAddSheet = true },
                    navMode = navMode,
                    listState = listState,
                    anchors = scrollAnchors,
                    bottomAnchored = bottomAnchored,
                    pinnedSelectionIndex = pinnedNavSlot,
                    onSelectSlot = { pinnedNavSlot = it },
                    leftInsetPx = with(density) { 16.dp.toPx() },
                    onScrubHint = { scrubHint = it },
                    modifier = Modifier.fillMaxWidth().onSizeChanged { bottomDockHeightPx = it.height },
                )
            }
        }

        val hintMarginPx = with(density) { 16.dp.toPx() }
        val hintGapPx = with(density) { 10.dp.toPx() }
        val effectiveHintWidthPx = if (hintWidthPx > 0) hintWidthPx.toFloat() else with(density) { 64.dp.toPx() }
        val maxHintX = (containerWidthPx - effectiveHintWidthPx - hintMarginPx).coerceAtLeast(hintMarginPx)
        val hintOffsetX = (lastScrubHint.second - effectiveHintWidthPx / 2f).coerceIn(hintMarginPx, maxHintX).roundToInt()
        val hintOffsetY = if (quickNavOnTop) (topDockHeightPx + hintGapPx).roundToInt() else -(bottomDockHeightPx + hintGapPx).roundToInt()

        SectionHintPill(
            visible = scrubHint != null && lastScrubHint.first.isNotEmpty(),
            label = lastScrubHint.first,
            onWidthMeasured = { hintWidthPx = it },
            modifier = Modifier
                .align(if (quickNavOnTop) Alignment.TopStart else Alignment.BottomStart)
                .offset { IntOffset(hintOffsetX, hintOffsetY) },
        )
    }

    RemotesTabDialogs(
        viewModel = viewModel,
        dialogs = dialogs,
        listState = listState,
        scrollAnchors = scrollAnchors,
        bottomAnchored = bottomAnchored,
        pinnedNavSlot = pinnedNavSlot,
        onSelectNavSlot = { pinnedNavSlot = it },
        subGhzGroups = subGhzGroups,
        catalogTotalCount = catalogTotalCount,
        canSyncFlipper = canSyncFlipper,
        miRemoteCanImport = miRemoteCanImport,
        pullBusy = pullBusy,
        miImportBusy = miImportBusy,
        onImportFile = onImportFile,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RemotesLazyList(
    listLayout: RemoteListLayout,
    listState: LazyListState,
    bottomAnchored: Boolean,
    headerJumpEnabled: Boolean,
    nfcState: PhoneNfcState,
    hasPhoneIr: Boolean,
    isFlipperInstalled: Boolean,
    viewModel: MainViewModel,
    dialogs: RemotesDialogState,
    modifier: Modifier = Modifier,
) {
    val pinnedEntries = listLayout.pinnedEntries
    val pinnedRows = listLayout.pinnedRows
    val jumpMod = if (headerJumpEnabled) Modifier.clickable { dialogs.showSectionJumpSheet = true } else Modifier

    LazyColumn(
        state = listState,
        reverseLayout = bottomAnchored,
        modifier = modifier,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = if (bottomAnchored) 12.dp else 0.dp,
            bottom = if (bottomAnchored) 8.dp else 12.dp,
        ),
    ) {
        if (pinnedEntries.isNotEmpty()) {
            if (!bottomAnchored) {
                item(key = "hdr_pinned", contentType = "section_header") {
                    SectionHeading(title = "Pinned", count = pinnedEntries.size, modifier = jumpMod)
                }
            }
            val orderedPinnedRows = if (bottomAnchored) pinnedRows.asReversed() else pinnedRows
            itemsIndexed(
                items = orderedPinnedRows,
                key = { _, row -> "pin_row_${row.first().stableKey}" },
                contentType = { _, _ -> "pinned_row" },
            ) { idx, row ->
                val visualRowIdx = if (bottomAnchored) pinnedRows.lastIndex - idx else idx
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max)
                        .padding(bottom = if (visualRowIdx < pinnedRows.lastIndex) 8.dp else 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { entry ->
                        PinnedEntryTile(
                            entry = entry,
                            nfcState = nfcState,
                            hasPhoneIr = hasPhoneIr,
                            isFlipperInstalled = isFlipperInstalled,
                            onOpenSingle = viewModel::openItem,
                            onQuickActionSingle = { viewModel.devices.quickAction(it, viewModel::openItem) },
                            onLongClickSingle = { dialogs.itemActionTarget = it },
                            onTogglePinSingle = viewModel.devices::togglePin,
                            onOpenGroup = viewModel::openSubGhzGroup,
                            onLongClickGroup = { dialogs.groupActionTarget = it },
                            onTogglePinGroup = viewModel.devices::toggleSubGhzGroupPin,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            if (bottomAnchored) {
                item(key = "hdr_pinned", contentType = "section_header") {
                    SectionHeading(title = "Pinned", count = pinnedEntries.size, modifier = jumpMod)
                }
            }
        }

        listLayout.groupedSections.forEach { (sectionKey, sectionTitle, sectionEntries) ->
            if (!bottomAnchored) {
                stickyHeader(key = "hdr_$sectionKey", contentType = "category_header") {
                    Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).then(jumpMod)) {
                        SectionHeading(title = sectionTitle, count = sectionEntries.size)
                    }
                }
            }
            val orderedEntries = if (bottomAnchored) sectionEntries.asReversed() else sectionEntries
            itemsIndexed(
                items = orderedEntries,
                key = { _, entry -> entry.stableKey },
                contentType = { _, entry ->
                    when (entry) {
                        is RemoteListEntry.Single -> entry.item.kind
                        is RemoteListEntry.SubGhzGroup -> "SUB_GHZ_GROUP"
                    }
                },
            ) { idx, entry ->
                val visualIdx = if (bottomAnchored) sectionEntries.lastIndex - idx else idx
                Box(modifier = Modifier.padding(bottom = if (visualIdx < sectionEntries.lastIndex) 2.dp else 4.dp)) {
                    when (entry) {
                        is RemoteListEntry.Single -> {
                            val item = entry.item
                            val isActiveHce = nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == item.id
                            val isActiveRootUid = nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == item.id
                            SegmentedRemoteRow(
                                item = item,
                                index = visualIdx,
                                count = sectionEntries.size,
                                isActiveHce = isActiveHce,
                                isActiveRootUid = isActiveRootUid,
                                hasPhoneIr = hasPhoneIr,
                                isFlipperInstalled = isFlipperInstalled,
                                onOpen = { viewModel.openItem(item) },
                                onQuickAction = { viewModel.devices.quickAction(item, viewModel::openItem) },
                                onLongClick = { dialogs.itemActionTarget = item },
                                onTogglePin = { viewModel.devices.togglePin(item) },
                                onAssignRoom = { dialogs.roomPickerTarget = item },
                                onDelete = { dialogs.deleteItemTarget = item },
                            )
                        }
                        is RemoteListEntry.SubGhzGroup -> {
                            val group = entry.group
                            SegmentedSubGhzGroupRow(
                                group = group,
                                index = visualIdx,
                                count = sectionEntries.size,
                                onOpen = { viewModel.openSubGhzGroup(group) },
                                onLongClick = { dialogs.groupActionTarget = group },
                                onTogglePin = { viewModel.devices.toggleSubGhzGroupPin(group) },
                                onDelete = { dialogs.deleteGroupTarget = group },
                            )
                        }
                    }
                }
            }
            if (bottomAnchored) {
                item(key = "hdr_$sectionKey", contentType = "category_header") {
                    Box(modifier = Modifier.fillMaxWidth().then(jumpMod)) {
                        SectionHeading(title = sectionTitle, count = sectionEntries.size)
                    }
                }
            }
        }
    }
}

@Composable
private fun RemotesTabDialogs(
    viewModel: MainViewModel,
    dialogs: RemotesDialogState,
    listState: LazyListState,
    scrollAnchors: List<ScrollSectionAnchor>,
    bottomAnchored: Boolean,
    pinnedNavSlot: Int?,
    onSelectNavSlot: (Int) -> Unit,
    subGhzGroups: List<SubGhzRemoteGroup>,
    catalogTotalCount: Int,
    canSyncFlipper: Boolean,
    miRemoteCanImport: Boolean,
    pullBusy: Boolean,
    miImportBusy: Boolean,
    onImportFile: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    if (dialogs.showSectionJumpSheet && scrollAnchors.size >= 2) {
        val activeIdx by remember(listState, scrollAnchors, pinnedNavSlot) {
            derivedStateOf {
                SectionScrollMath.activeSlotIndex(
                    anchors = scrollAnchors,
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    canScrollForward = listState.canScrollForward,
                    pinnedSelectionIndex = pinnedNavSlot,
                )
            }
        }
        SectionJumpBottomSheet(
            anchors = scrollAnchors,
            activeAnchor = scrollAnchors.getOrNull(activeIdx),
            onDismiss = { dialogs.showSectionJumpSheet = false },
            onSelect = { anchor ->
                dialogs.showSectionJumpSheet = false
                val slotIdx = scrollAnchors.indexOfFirst { it.startIndex == anchor.startIndex }
                if (slotIdx >= 0) onSelectNavSlot(slotIdx)
                scope.launch { listState.animateScrollToItem(anchor.startIndex) }
            },
        )
    }

    if (dialogs.showAddSheet) {
        AddRemoteBottomSheet(
            canSyncFlipper = canSyncFlipper,
            canImportMiRemote = miRemoteCanImport,
            pullBusy = pullBusy,
            miImportBusy = miImportBusy,
            onDismiss = { dialogs.showAddSheet = false },
            onFindRemote = { dialogs.showAddSheet = false; viewModel.catalog.openFindRemote() },
            onIdentifyRemote = { dialogs.showAddSheet = false; viewModel.matchRecovery.openIdentifyRemote() },
            onScanNfc = { dialogs.showAddSheet = false; viewModel.devices.openScanCard() },
            onSubGhzTemplate = { dialogs.showAddSheet = false; viewModel.devices.openSubGhzTemplateDialog() },
            onImportFile = { dialogs.showAddSheet = false; onImportFile() },
            onSyncFlipper = { dialogs.showAddSheet = false; viewModel.pullKeysFromOfficialFlipperRoot() },
            onImportMiRemote = { dialogs.showAddSheet = false; viewModel.importMiRemotePresetsRoot() },
            onScanCodes = { dialogs.showAddSheet = false; viewModel.matchRecovery.openRecoveryBlank(preferScanner = true) },
        )
    }

    dialogs.itemActionTarget?.let { target ->
        ItemActionsBottomSheet(
            item = target,
            onDismiss = { dialogs.itemActionTarget = null },
            onEdit = { dialogs.itemActionTarget = null; dialogs.editItemTarget = target },
            onTogglePin = { dialogs.itemActionTarget = null; viewModel.devices.togglePin(target) },
            onAddHomescreenShortcut = { dialogs.itemActionTarget = null; viewModel.requestPinItemWidget(target) },
            onAssignCategory = { dialogs.itemActionTarget = null; dialogs.categoryPickerTarget = target },
            onAssignRoom = { dialogs.itemActionTarget = null; dialogs.roomPickerTarget = target },
            onMergeSubGhz = { dialogs.itemActionTarget = null; dialogs.mergeItemTarget = target },
            onSendToFlipper = { dialogs.itemActionTarget = null; viewModel.sendItemToOfficialFlipper(target) },
            onMatchCatalogs = { dialogs.itemActionTarget = null; viewModel.matchRecovery.matchSavedItem(target) },
            onRecover = { dialogs.itemActionTarget = null; viewModel.matchRecovery.openRecoveryForItem(target) },
            onDelete = { dialogs.itemActionTarget = null; dialogs.deleteItemTarget = target },
        )
    }

    dialogs.editItemTarget?.let { target ->
        EditItemBottomSheet(
            item = target,
            presetRooms = viewModel.presetRooms,
            onDismiss = { dialogs.editItemTarget = null },
            onSave = { name, room, cat, note, imageChange ->
                dialogs.editItemTarget = null
                viewModel.devices.saveItemEdit(target, name, room, cat, note, imageChange)
            },
            onRequestDelete = { dialogs.editItemTarget = null; dialogs.deleteItemTarget = target },
        )
    }

    dialogs.deleteItemTarget?.let { target ->
        val label = RemoteDisplayFormat.displayTitle(target.title, target.category)
        ConfirmDeleteDialog(
            title = "Delete $label?",
            message = target.fileName,
            onDismiss = { dialogs.deleteItemTarget = null },
            onConfirm = { dialogs.deleteItemTarget = null; viewModel.devices.deleteItem(target) },
        )
    }

    dialogs.groupActionTarget?.let { target ->
        SubGhzGroupActionsBottomSheet(
            group = target,
            onDismiss = { dialogs.groupActionTarget = null },
            onEdit = { dialogs.groupActionTarget = null; dialogs.editGroupTarget = target },
            onCopyAsNew = { dialogs.groupActionTarget = null; viewModel.devices.openSubGhzTemplateFromGroup(target) },
            onSaveAsTemplate = { dialogs.groupActionTarget = null; dialogs.saveTemplateTarget = target },
            onTogglePin = { dialogs.groupActionTarget = null; viewModel.devices.toggleSubGhzGroupPin(target) },
            onAddHomescreenShortcut = { dialogs.groupActionTarget = null; viewModel.requestPinSubGhzGroupWidget(target) },
            onAssignRoom = { dialogs.groupActionTarget = null; dialogs.groupRoomPickerTarget = target },
            onCopyMap = { dialogs.groupActionTarget = null; viewModel.devices.copySubGhzGroupMapToClipboard(target) },
            onExportMap = { dialogs.groupActionTarget = null; viewModel.devices.exportSubGhzGroupMap(target) },
            onUngroup = { dialogs.groupActionTarget = null; viewModel.devices.ungroupSubGhzGroup(target) },
            onDelete = { dialogs.groupActionTarget = null; dialogs.deleteGroupTarget = target },
        )
    }

    dialogs.editGroupTarget?.let { target ->
        EditSubGhzGroupBottomSheet(
            group = target,
            presetRooms = viewModel.presetRooms,
            onDismiss = { dialogs.editGroupTarget = null },
            onSave = { name, room, note, imageChange ->
                dialogs.editGroupTarget = null
                viewModel.devices.saveSubGhzGroupEdit(target, name, room, note, imageChange)
            },
            onRequestDelete = { dialogs.editGroupTarget = null; dialogs.deleteGroupTarget = target },
        )
    }

    dialogs.deleteGroupTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "Delete ${target.displayName}?",
            message = if (target.buttons.isEmpty()) "Empty template fob" else "${target.buttons.size} .sub file${if (target.buttons.size == 1) "" else "s"}",
            onDismiss = { dialogs.deleteGroupTarget = null },
            onConfirm = { dialogs.deleteGroupTarget = null; viewModel.devices.deleteSubGhzGroup(target) },
        )
    }

    dialogs.categoryPickerTarget?.let { target ->
        CategoryAssignDialog(
            item = target,
            onDismiss = { dialogs.categoryPickerTarget = null },
            onSelectCategory = { viewModel.devices.setCategory(target, it); dialogs.categoryPickerTarget = null },
        )
    }

    dialogs.roomPickerTarget?.let { target ->
        RoomAssignDialog(
            initialRoom = target.room,
            presetCount = viewModel.presetRooms.size,
            presetAt = { viewModel.presetRooms[it] },
            onDismiss = { dialogs.roomPickerTarget = null },
            onSelectRoom = { viewModel.devices.setRoom(target, it); dialogs.roomPickerTarget = null },
        )
    }

    dialogs.groupRoomPickerTarget?.let { target ->
        RoomAssignDialog(
            initialRoom = target.room,
            presetCount = viewModel.presetRooms.size,
            presetAt = { viewModel.presetRooms[it] },
            onDismiss = { dialogs.groupRoomPickerTarget = null },
            onSelectRoom = { viewModel.devices.setSubGhzGroupRoom(target, it); dialogs.groupRoomPickerTarget = null },
        )
    }

    dialogs.saveTemplateTarget?.let { target ->
        RenameSubGhzGroupDialog(
            initialName = "${target.displayName} Template",
            title = "Save template",
            fieldLabel = "Name",
            confirmLabel = "Save",
            onDismiss = { dialogs.saveTemplateTarget = null },
            onConfirm = { viewModel.devices.saveGroupAsSubGhzTemplate(target, it); dialogs.saveTemplateTarget = null },
        )
    }

    dialogs.mergeItemTarget?.let { target ->
        MergeSubGhzDialog(
            item = target,
            groupCount = subGhzGroups.size,
            groupAt = { subGhzGroups[it] },
            onDismiss = { dialogs.mergeItemTarget = null },
            onMergeExisting = { viewModel.devices.mergeSubGhzItemIntoGroup(target, it); dialogs.mergeItemTarget = null },
            onCreateGroup = { viewModel.devices.mergeSubGhzItemIntoNewGroup(target, it); dialogs.mergeItemTarget = null },
        )
    }
}
