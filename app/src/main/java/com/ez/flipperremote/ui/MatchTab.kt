package com.ez.flipperremote.ui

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.catalog.SignalMatchResult
import com.ez.flipperremote.flipper.OfficialFlipperStatus
import com.ez.flipperremote.flipper.UsbCaptureState
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem

@Composable
fun MatchTab(
    viewModel: MainViewModel,
    listState: LazyListState = rememberLazyListState(),
    onBack: () -> Unit,
    onImportIrFile: () -> Unit,
) {
    val ui by viewModel.matchRecovery.matchUi.collectAsState()
    val usbState by viewModel.matchRecovery.usbCaptureState.collectAsState()
    val allItems by viewModel.items.collectAsState()
    val official by viewModel.officialStatus.collectAsState()
    val pullBusy by viewModel.pullBusy.collectAsState()

    val savedIrRemotes = remember(allItems) { allItems.filter { it.kind == ItemKind.IR } }
    val preview = ui.previewEntry

    when {
        preview != null -> MatchPreviewScreen(ui = ui, preview = preview, viewModel = viewModel)
        ui.pivotMode -> MatchPivotScreen(ui = ui, listState = listState, viewModel = viewModel, onBack = onBack)
        else -> MatchIdentifyScreen(
            ui = ui,
            usbState = usbState,
            savedIrCount = savedIrRemotes.size,
            savedIrAt = { savedIrRemotes[it] },
            official = official,
            pullBusy = pullBusy,
            listState = listState,
            viewModel = viewModel,
            onBack = onBack,
            onImportIrFile = onImportIrFile,
        )
    }
}

@Composable
private fun MatchIdentifyScreen(
    ui: MatchUiState,
    usbState: UsbCaptureState,
    savedIrCount: Int,
    savedIrAt: (Int) -> SavedItem,
    official: OfficialFlipperStatus,
    pullBusy: Boolean,
    listState: LazyListState,
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onImportIrFile: () -> Unit,
) {
    var showSavedPicker by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = "Identify",
                subtitle = "${RemoteDisplayFormat.formatCount(ui.catalogTotalCount)} presets",
                onBack = onBack,
            )
        },
    ) { pad ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        ) {
            item(key = "capture_card") {
                MatchCaptureHeroCard(
                    usbState = usbState,
                    hasSavedIr = savedIrCount > 0,
                    canPullFlipper = official.isInstalled && official.hasSuBinary,
                    pullBusy = pullBusy,
                    onToggleUsb = viewModel.matchRecovery::toggleUsbIrCapture,
                    onOpenSavedPicker = { showSavedPicker = true },
                    onImportIrFile = onImportIrFile,
                    onPullAndMatch = viewModel.matchRecovery::pullAndMatchFromOfficialFlipper,
                    onOpenFlipper = viewModel::openOfficialFlipper,
                )
            }

            if (ui.capturedSignals.isNotEmpty()) {
                item(key = "captured_hdr") {
                    SectionHeading(
                        title = ui.sourceLabel,
                        count = ui.capturedSignals.size,
                        trailing = {
                            TextButton(onClick = viewModel.matchRecovery::openRecoveryFromMatchedCapture) { Text("Recover") }
                            val matchSaving by viewModel.matchRecovery.isSaving.collectAsState()
                            TextButton(
                                onClick = viewModel.matchRecovery::saveCapturedSignalsAsRemote,
                                enabled = !matchSaving,
                            ) { Text("Save") }
                            TextButton(onClick = viewModel.matchRecovery::clearCapturedSignals) { Text("Clear") }
                        },
                    )
                }
                item(key = "captured_chips") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        itemsIndexed(ui.report.analyzedSignals, key = { idx, a -> "$idx:${a.signal.name}:${a.summary}" }) { idx, analyzed ->
                            AppChip(
                                label = "${analyzed.signal.name} · ${analyzed.summary}",
                                selected = true,
                                onClick = { viewModel.devices.transmitSignalOnce(analyzed.signal) },
                                trailingIcon = AppIcons.Close,
                                trailingContentDescription = "Remove",
                                onTrailingClick = { viewModel.matchRecovery.removeCapturedSignal(idx) },
                            )
                        }
                    }
                }
                item(key = "source_filters") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                        item(key = "src_all") {
                            AppChip(label = "All", selected = ui.sourceFilter == null, onClick = { viewModel.matchRecovery.setMatchSourceFilter(null) })
                        }
                        items(ui.sources, key = { it.id }) { src ->
                            AppChip(label = src.name, selected = ui.sourceFilter == src.id, onClick = { viewModel.matchRecovery.setMatchSourceFilter(src.id) })
                        }
                    }
                }
            }

            if (ui.matching || pullBusy) {
                item(key = "progress") { AppLinearProgress(modifier = Modifier.padding(vertical = 8.dp)) }
            }

            if (ui.report.statefulAcMatches.isNotEmpty()) {
                item(key = "stateful_hdr") { SectionHeading(title = "Stateful AC Match", count = ui.report.statefulAcMatches.size) }
                itemsIndexed(ui.report.statefulAcMatches, key = { _, m -> "ac_${m.family.name}" }) { idx, acMatch ->
                    Box(modifier = Modifier.padding(bottom = if (idx < ui.report.statefulAcMatches.lastIndex) 2.dp else 4.dp)) {
                        SegmentedRowSurface(
                            index = idx,
                            count = ui.report.statefulAcMatches.size,
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            onClick = { viewModel.catalog.openStatefulAcFamily(acMatch.family) },
                        ) {
                            PixelCategoryBadge(category = DeviceCategory.AC, size = 32.dp, cornerRadius = 8.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${acMatch.family.displayName} · ${acMatch.confidencePercent}%", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(acMatch.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Icon(AppIcons.AcUnit, contentDescription = "Open AC", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            if (ui.capturedSignals.isEmpty()) {
                item(key = "empty_hint") {
                    Spacer(Modifier.height(14.dp))
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PixelDrawableBadge(drawableRes = R.drawable.ic_dolphin_fingerguns, contentDescription = null, size = 36.dp, cornerRadius = 9.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Capture 1–4 buttons", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("Mi Remote, IRDB, SmartIR & ${AcProtocolFamily.entries.size} AC families", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (savedIrCount > 0) {
                            FilledTonalButton(onClick = { showSavedPicker = true }, colors = appTonalButtonColors()) { Text("Match saved · $savedIrCount") }
                        }
                    }
                }
            } else if (!ui.matching && ui.report.matches.isEmpty()) {
                item(key = "no_matches") {
                    Spacer(Modifier.height(10.dp))
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PixelDrawableBadge(drawableRes = R.drawable.ic_dolphin_reject, contentDescription = null, size = 36.dp, cornerRadius = 9.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text("No matches", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("Capture another button or scan codes", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        FilledTonalButton(onClick = viewModel.matchRecovery::openRecoveryFromMatchedCapture, colors = appTonalButtonColors()) { Text("Scan codes") }
                    }
                }
            } else if (ui.report.matches.isNotEmpty()) {
                item(key = "results_header") { SectionHeading(title = "Top Matches", count = ui.report.matches.size) }
                itemsIndexed(ui.report.matches, key = { _, m -> m.entry.uniqueKey }) { idx, match ->
                    Box(modifier = Modifier.padding(bottom = if (idx < ui.report.matches.lastIndex) 2.dp else 4.dp)) {
                        MatchedPresetRow(
                            match = match,
                            index = idx,
                            count = ui.report.matches.size,
                            onPreview = { viewModel.matchRecovery.previewMatchedEntry(match.entry, idx) },
                        )
                    }
                }
            }
        }
    }

    if (showSavedPicker) {
        SavedIrPickerDialog(
            count = savedIrCount,
            itemAt = savedIrAt,
            onDismiss = { showSavedPicker = false },
            onSelect = { item ->
                showSavedPicker = false
                viewModel.matchRecovery.matchSavedItem(item)
            },
        )
    }
}

@Composable
private fun MatchCaptureHeroCard(
    usbState: UsbCaptureState,
    hasSavedIr: Boolean,
    canPullFlipper: Boolean,
    pullBusy: Boolean,
    onToggleUsb: () -> Unit,
    onOpenSavedPicker: () -> Unit,
    onImportIrFile: () -> Unit,
    onPullAndMatch: () -> Unit,
    onOpenFlipper: () -> Unit,
) {
    val isListening = usbState is UsbCaptureState.Listening || usbState is UsbCaptureState.RequestingPermission
    HeroPanel(borderColor = if (isListening) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outlineVariant) {
        Button(
            onClick = onToggleUsb,
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(14.dp),
            colors = if (isListening) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary, contentColor = MaterialTheme.colorScheme.onSecondary)
            } else {
                ButtonDefaults.buttonColors()
            },
        ) {
            IconLabelContent(
                icon = if (isListening) AppIcons.Stop else AppIcons.Usb,
                label = when (usbState) {
                    is UsbCaptureState.Listening -> "Stop (${usbState.deviceName})"
                    is UsbCaptureState.RequestingPermission -> "Allow USB"
                    else -> "Flipper USB-C"
                },
                iconSize = 18.dp,
                gap = 8.dp,
            )
        }
        if (usbState is UsbCaptureState.Error) {
            Text(usbState.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onOpenSavedPicker,
                enabled = hasSavedIr,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) { IconLabelContent(AppIcons.FolderOpen, "Saved", gap = 4.dp) }
            OutlinedButton(
                onClick = onImportIrFile,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) { IconLabelContent(AppIcons.FileOpen, "Import", gap = 4.dp) }
            if (canPullFlipper) {
                OutlinedButton(
                    onClick = onPullAndMatch,
                    enabled = !pullBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) { IconLabelContent(AppIcons.Download, "Pull", gap = 4.dp) }
            } else {
                OutlinedButton(
                    onClick = onOpenFlipper,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) { IconLabelContent(AppIcons.OpenInNew, "Flipper", gap = 4.dp) }
            }
        }
    }
}

@Composable
private fun MatchedPresetRow(
    match: SignalMatchResult,
    index: Int,
    count: Int,
    onPreview: () -> Unit,
) {
    val entry = match.entry
    val category = remember(entry.category) { DeviceCategory.fromCatalogCategory(entry.category) }
    SegmentedRowSurface(index = index, count = count, onClick = onPreview) {
        PixelCategoryBadge(category = category, size = 32.dp, cornerRadius = 8.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text("${entry.brand} · ${entry.model}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = match.reason,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (match.exactButtonHits > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Text(
                    text = "· ${entry.sourceName} · ${entry.totalButtonCount} keys",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(AppIcons.KeyboardArrowRight, contentDescription = "Test preset", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SavedIrPickerDialog(
    count: Int,
    itemAt: (Int) -> SavedItem,
    onDismiss: () -> Unit,
    onSelect: (SavedItem) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saved remotes") },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(count, key = { itemAt(it).id }) { idx ->
                    val item = itemAt(idx)
                    SegmentedRowSurface(index = idx, count = count, onClick = { onSelect(item) }) {
                        ItemAvatarBadge(imagePath = item.imagePath, category = item.category, size = 28.dp, cornerRadius = 7.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = RemoteDisplayFormat.displayTitle(item.title, item.category),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(item.subtitleDetail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
