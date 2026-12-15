package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.SignalPivotMatch
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.RemoteButtonGrouper
import com.ez.flipperremote.model.DeviceCategory

@Composable
internal fun MatchPreviewScreen(
    ui: MatchUiState,
    preview: IrdbRemoteEntry,
    viewModel: MainViewModel,
) {
    val totalPreviewCount = if (ui.pivotMode) ui.pivotReport.matches.size else ui.report.matches.size
    val highlightedNames = remember(ui.previewMatchedNames) { ui.previewMatchedNames.values.flatten().toSet() }
    val matchedLabels = remember(highlightedNames) { highlightedNames.map(::formatRemoteKeyLabel).distinct() }
    val irTxPulseCount by viewModel.irTxPulseCount.collectAsState()
    var lastPressedOnPreview by remember(preview.uniqueKey) { mutableStateOf<IrSignal?>(null) }
    var showSaveDialog by remember(preview.uniqueKey) { mutableStateOf(false) }
    var showPreviewCodes by remember(preview.uniqueKey) { mutableStateOf(false) }
    val canSwipePresets = totalPreviewCount > 1 && ui.previewIndex >= 0
    val swipeThresholdPx = with(LocalDensity.current) { 56.dp.toPx() }
    val swipeModifier = if (canSwipePresets) {
        Modifier.pointerInput(preview.uniqueKey, totalPreviewCount, swipeThresholdPx) {
            var totalDx = 0f
            detectHorizontalDragGestures(
                onDragStart = { totalDx = 0f },
                onHorizontalDrag = { _, dragAmount -> totalDx += dragAmount },
                onDragEnd = {
                    if (totalDx <= -swipeThresholdPx) {
                        viewModel.matchRecovery.stepMatchPreview(+1)
                    } else if (totalDx >= swipeThresholdPx) {
                        viewModel.matchRecovery.stepMatchPreview(-1)
                    }
                    totalDx = 0f
                },
                onDragCancel = { totalDx = 0f },
            )
        }
    } else {
        Modifier
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = "${preview.brand} · ${preview.model}",
                subtitle = "${preview.sourceName} · ${preview.category}",
                onBack = viewModel.matchRecovery::closeMatchPreview,
            )
        },
    ) { pad ->
        Column(
            modifier = Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (ui.previewLoading) AppLinearProgress()

            if (totalPreviewCount > 1 && ui.previewIndex >= 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(onClick = { viewModel.matchRecovery.stepMatchPreview(-1) }) {
                            Icon(AppIcons.KeyboardArrowLeft, contentDescription = null)
                            Text("Prev")
                        }
                        Text("${ui.previewIndex + 1} / $totalPreviewCount", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { viewModel.matchRecovery.stepMatchPreview(+1) }) {
                            Text("Next")
                            Icon(AppIcons.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                }
            }

            MatchPreviewActionsRow(
                hasPivotSource = ui.pivotSourceSavedItemId != null,
                canSave = ui.previewRawContent != null,
                lastPressed = lastPressedOnPreview,
                onOpenSave = { showSaveDialog = true },
                onReplace = viewModel.matchRecovery::replaceSavedRemoteFromMatchPreview,
                onPivotPressed = viewModel.matchRecovery::pivotFromMatchPreview,
            )

            if (matchedLabels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                    Text(
                        text = matchedLabels.joinToString(", "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (ui.previewSignals.isNotEmpty()) {
                AppSegmentedBar(
                    count = 2,
                    selectedIndex = if (showPreviewCodes) 1 else 0,
                    labelFor = { if (it == 0) "Pad" else "Codes (${ui.previewSignals.size})" },
                    onSelect = { showPreviewCodes = it == 1 },
                )
                if (showPreviewCodes) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        catalogSignalInspectorItems(
                            signals = ui.previewSignals,
                            isSignalHighlighted = { it in highlightedNames },
                            onTestSignal = { sig -> lastPressedOnPreview = sig; viewModel.devices.transmitSignalOnce(sig) },
                            onCopyMessage = viewModel::notifyCopied,
                        )
                    }
                } else {
                    val previewCategory = remember(preview.category) { DeviceCategory.fromCatalogCategory(preview.category) }
                    val grouped = remember(ui.previewSignals, previewCategory) { RemoteButtonGrouper.group(ui.previewSignals, previewCategory) }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(swipeModifier)
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 16.dp),
                    ) {
                        key(preview.uniqueKey) {
                            CategoryHandheldRemoteBody(
                                category = previewCategory,
                                grouped = grouped,
                                onStartHold = viewModel.devices::startSignalHold,
                                onStopHold = viewModel.devices::stopSignalHold,
                                highlightedSignalNames = highlightedNames,
                                onSignalPressed = { lastPressedOnPreview = it },
                                externalTxCount = irTxPulseCount,
                            )
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .then(swipeModifier)
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = if (ui.previewLoading) "Loading ${preview.brand} ${preview.model}" else "No buttons loaded",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        SaveRemoteBottomSheet(
            defaultName = "${preview.brand} ${preview.model}",
            defaultPin = ui.pivotSourceSavedItemId == null,
            presetRoomCount = viewModel.presetRooms.size,
            presetRoomAt = { viewModel.presetRooms[it] },
            onDismiss = { showSaveDialog = false },
            onSave = { name, room, pin ->
                showSaveDialog = false
                viewModel.matchRecovery.saveMatchedPreview(pin = pin, sendToFlipper = false, customName = name, room = room)
            },
        )
    }
}

@Composable
private fun MatchPreviewActionsRow(
    hasPivotSource: Boolean,
    canSave: Boolean,
    lastPressed: IrSignal?,
    onOpenSave: () -> Unit,
    onReplace: () -> Unit,
    onPivotPressed: (IrSignal) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasPivotSource) {
            FilledTonalButton(onClick = onOpenSave, enabled = canSave, colors = appTonalButtonColors(), modifier = Modifier.weight(1f).height(46.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                IconLabelContent(AppIcons.Save, "Save new", iconSize = 18.dp, gap = 6.dp)
            }
            Button(onClick = onReplace, enabled = canSave, modifier = Modifier.weight(1f).height(46.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                IconLabelContent(AppIcons.SwapHoriz, "Replace", iconSize = 18.dp, gap = 6.dp)
            }
        } else {
            if (lastPressed != null) {
                OutlinedButton(
                    onClick = { onPivotPressed(lastPressed) },
                    modifier = Modifier.weight(1f).height(46.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    IconLabelContent(AppIcons.TrackChanges, "Match ${formatRemoteKeyLabel(lastPressed.name)}", iconSize = 16.dp, gap = 6.dp)
                }
            }
            Button(onClick = onOpenSave, enabled = canSave, modifier = Modifier.weight(1f).height(46.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                IconLabelContent(AppIcons.Save, "Save", iconSize = 18.dp, gap = 6.dp)
            }
        }
    }
}

@Composable
internal fun MatchPivotScreen(
    ui: MatchUiState,
    listState: LazyListState,
    viewModel: MainViewModel,
    onBack: () -> Unit,
) {
    val pivot = ui.pivotReport
    val unpickedSourceButtons = remember(ui.pivotSourceSignals, ui.pivotQueries) {
        val pickedNames = ui.pivotQueries.map { it.signal.name }.toSet()
        ui.pivotSourceSignals.filter { it.name !in pickedNames }
    }
    var showAddPivotButtonSheet by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            val sub = buildString {
                ui.pivotCategoryFilter?.let { append("$it · ") }
                append("${pivot.matches.size} match${if (pivot.matches.size == 1) "" else "es"}")
            }
            AppTopBar(
                title = "Shared Signal",
                subtitle = sub,
                onBack = onBack,
            )
        },
    ) { pad ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        ) {
            item(key = "pivot_queries") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                    itemsIndexed(ui.pivotQueries, key = { idx, q -> "pq_${idx}_${q.signal.name}" }) { idx, q ->
                        val code = pivot.analyzedQueries.getOrNull(idx)?.let(IrSignalMatcher::shortSignalCode)
                        val labelText = buildString {
                            append(formatRemoteKeyLabel(q.sourceButtonName))
                            if (!code.isNullOrBlank()) append(" · $code")
                        }
                        AppChip(
                            label = labelText,
                            selected = true,
                            onClick = { viewModel.devices.transmitSignalOnce(q.signal) },
                            trailingIcon = if (ui.pivotQueries.size > 1) AppIcons.Close else null,
                            trailingContentDescription = "Remove",
                            onTrailingClick = if (ui.pivotQueries.size > 1) {
                                { viewModel.matchRecovery.removePivotButton(idx) }
                            } else null,
                        )
                    }
                    if (unpickedSourceButtons.isNotEmpty()) {
                        item(key = "pivot_add_btn") {
                            AppChip(label = "Button", leadingIcon = AppIcons.Add, onClick = { showAddPivotButtonSheet = true })
                        }
                    }
                }
            }

            if (pivot.categoryCounts.size > 1) {
                item(key = "pivot_cats") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                        item(key = "pcat_all") {
                            val totalAll = pivot.categoryCounts.sumOf { it.second }
                            AppChip(label = "All · ${RemoteDisplayFormat.formatCount(totalAll)}", selected = ui.pivotCategoryFilter == null, onClick = { viewModel.matchRecovery.setPivotCategoryFilter(null) })
                        }
                        items(pivot.categoryCounts, key = { "pcat_${it.first}" }) { (cat, cnt) ->
                            AppChip(label = "$cat · ${RemoteDisplayFormat.formatCount(cnt)}", selected = ui.pivotCategoryFilter == cat, onClick = { viewModel.matchRecovery.setPivotCategoryFilter(cat) })
                        }
                    }
                }
            }

            if (pivot.roleCounts.isNotEmpty()) {
                item(key = "pivot_roles") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                        item(key = "prole_all") {
                            AppChip(label = "All", selected = ui.pivotRoleFilter == null, onClick = { viewModel.matchRecovery.setPivotRoleFilter(null) })
                        }
                        items(pivot.roleCounts, key = { "prole_${it.first.name}" }) { (role, cnt) ->
                            AppChip(label = "${role.label} · ${RemoteDisplayFormat.formatCount(cnt)}", selected = ui.pivotRoleFilter == role, onClick = { viewModel.matchRecovery.setPivotRoleFilter(role) })
                        }
                    }
                }
            }

            if (ui.matching) {
                item(key = "pivot_loading") { AppLinearProgress(modifier = Modifier.padding(vertical = 8.dp)) }
            } else if (pivot.matches.isEmpty()) {
                item(key = "pivot_empty") {
                    Spacer(Modifier.height(10.dp))
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PixelDrawableBadge(drawableRes = R.drawable.ic_dolphin_reject, contentDescription = null, size = 36.dp, cornerRadius = 9.dp)
                            Text("No matches", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (ui.pivotRoleFilter != null) {
                                FilledTonalButton(onClick = { viewModel.matchRecovery.setPivotRoleFilter(null) }, colors = appTonalButtonColors()) { Text("All roles") }
                            }
                            if (ui.pivotCategoryFilter != null) {
                                FilledTonalButton(onClick = { viewModel.matchRecovery.setPivotCategoryFilter(null) }, colors = appTonalButtonColors()) { Text("All categories") }
                            }
                            FilledTonalButton(onClick = viewModel.matchRecovery::openRecoveryFromMatchedCapture, colors = appTonalButtonColors()) { Text("Scan codes") }
                        }
                    }
                }
            } else {
                itemsIndexed(pivot.matches, key = { _, m -> "pm_${m.entry.uniqueKey}" }) { idx, match ->
                    Box(modifier = Modifier.padding(bottom = if (idx < pivot.matches.lastIndex) 2.dp else 4.dp)) {
                        PivotPresetRow(
                            match = match,
                            index = idx,
                            count = pivot.matches.size,
                            onPreview = { viewModel.matchRecovery.previewMatchedEntry(match.entry, idx) },
                        )
                    }
                }
            }
        }
    }

    if (showAddPivotButtonSheet && unpickedSourceButtons.isNotEmpty()) {
        AppBottomSheet(onDismiss = { showAddPivotButtonSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Add button", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                ) {
                    itemsIndexed(unpickedSourceButtons, key = { idx, sig -> "$idx:${sig.name}" }) { _, sig ->
                        FilledTonalButton(
                            onClick = { showAddPivotButtonSheet = false; viewModel.matchRecovery.addPivotButton(sig) },
                            colors = appTonalButtonColors(),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                        ) { Text(formatRemoteKeyLabel(sig.name), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PivotPresetRow(
    match: SignalPivotMatch,
    index: Int,
    count: Int,
    onPreview: () -> Unit,
) {
    val entry = match.entry
    val category = remember(entry.category) { DeviceCategory.fromCatalogCategory(entry.category) }
    val mappingLine = remember(match.matchedButtons) {
        match.matchedButtons.joinToString(" · ") { m ->
            val target = m.displayButtonName.takeIf { it.isNotBlank() }?.let(::formatRemoteKeyLabel)
            if (target != null) "${m.signalCodeLabel} → $target" else m.signalCodeLabel
        }
    }
    val metaLine = remember(match.siblingOverlapCount, match.totalSiblingCount, entry.sourceName, entry.totalButtonCount) {
        buildList {
            if (match.totalSiblingCount > 1 && match.siblingOverlapCount > 0) {
                add("${match.siblingOverlapCount}/${match.totalSiblingCount} keys")
            } else {
                add("${entry.totalButtonCount} keys")
            }
            add(entry.sourceName)
        }.joinToString(" · ")
    }
    val keyPreview = remember(entry.buttons) {
        entry.buttons.take(6).joinToString(" · ") { formatRemoteKeyLabel(it) }
    }

    SegmentedRowSurface(index = index, count = count, onClick = onPreview) {
        PixelCategoryBadge(category = category, size = 32.dp, cornerRadius = 8.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text("${entry.brand} · ${entry.model}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(mappingLine, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("· $metaLine", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (keyPreview.isNotEmpty()) {
                Text(keyPreview, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(AppIcons.KeyboardArrowRight, contentDescription = "Preview", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}
