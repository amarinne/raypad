package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import com.ez.flipperremote.recovery.IrRecoveryEngine
import com.ez.flipperremote.recovery.IrScanProtocol
import java.util.Locale

@Composable
fun RecoveryScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
) {
    val ui by viewModel.matchRecovery.recoveryUi.collectAsState()
    val irTransport by viewModel.irTransportStatus.collectAsState()
    val hasIrOutput = irTransport.hasAnyReady
    val isStandaloneScan = ui.sourceItemId == null

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = if (isStandaloneScan) "Scan IR codes" else "Missing buttons",
                subtitle = if (isStandaloneScan) {
                    "${ui.draftButtons.size} kept"
                } else {
                    "${ui.sourceLabel} · ${ui.draftButtons.size} kept"
                },
                onBack = onBack,
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (!hasIrOutput) {
                HeroPanel(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "No IR output",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = viewModel::openSettings) {
                            Text("IR output")
                        }
                    }
                }
            }
            AppSegmentedBar(
                count = RecoverySection.entries.size,
                selectedIndex = ui.section.ordinal,
                labelFor = { idx ->
                    val sec = RecoverySection.entries[idx]
                    if (sec == RecoverySection.COMPOSER && ui.draftButtons.isNotEmpty()) "${sec.label} (${ui.draftButtons.size})" else sec.label
                },
                onSelect = { viewModel.matchRecovery.setRecoverySection(RecoverySection.entries[it]) },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            when (ui.section) {
                RecoverySection.SIBLINGS -> SiblingsPane(ui = ui, viewModel = viewModel)
                RecoverySection.SCANNER -> ScannerPane(ui = ui, viewModel = viewModel)
                RecoverySection.COMPOSER -> ComposerPane(ui = ui, viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun SiblingsPane(ui: RecoveryUiState, viewModel: MainViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            val fp = IrRecoveryEngine.buildFingerprint(ui.protocol, ui.addressInput)
            val countText = if (ui.siblings.size > 40) {
                "40 of ${ui.siblings.size}"
            } else {
                "${ui.siblings.size} found"
            }
            Text(
                text = "Matching IRDB remotes for $fp ($countText)",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (ui.loadingSibling) {
            item { AppLinearProgress() }
        }
        ui.selectedSibling?.let { sib ->
            item {
                HeroPanel {
                    Text("Loaded: ${sib.brand} ${sib.model}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    ui.siblingSignals.forEach { sig ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(sig.name, modifier = Modifier.weight(1f))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilledTonalButton(onClick = { viewModel.devices.transmitSignalOnce(sig) }, colors = appTonalButtonColors()) { Text("Test") }
                                Button(onClick = { viewModel.matchRecovery.addDraftButton(sig, "${sib.brand} ${sib.model}") }) { Text("Keep") }
                            }
                        }
                    }
                }
            }
        }
        items(ui.siblings.take(40), key = { it.uniqueKey }) { entry ->
            Surface(
                onClick = { viewModel.matchRecovery.loadRecoverySibling(entry) },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${entry.brand} · ${entry.model}", style = MaterialTheme.typography.titleSmall)
                        Text("${entry.sourceName} · ${entry.category} · ${entry.totalButtonCount} keys", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScannerPane(ui: RecoveryUiState, viewModel: MainViewModel) {
    var showAutoScanWarning by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(IrScanProtocol.entries, key = { it.name }) { proto ->
                    AppChip(
                        label = proto.flipperName,
                        selected = ui.protocol == proto,
                        onClick = { viewModel.matchRecovery.setRecoveryProtocol(proto) },
                    )
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = ui.addressInput,
                    onValueChange = viewModel.matchRecovery::setRecoveryAddress,
                    label = {
                        Text(
                            if (ui.protocol == IrScanProtocol.FAN_PWM_12) {
                                "6-bit Fan Prefix hex (default 36 = Senko/Midea/3M)"
                            } else {
                                "Address hex (e.g. 00 00 00 00 or 80 00 00 00)"
                            },
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val presets = when (ui.protocol) {
                    IrScanProtocol.FAN_PWM_12 -> IrRecoveryEngine.fanPwm12PrefixPresets
                    IrScanProtocol.NEC -> IrRecoveryEngine.necFanAddressPresets
                    else -> emptyList()
                }
                if (presets.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(presets, key = { it.first }) { (hex, label) ->
                            AppChip(label = label, onClick = { viewModel.matchRecovery.setRecoveryAddress(hex) })
                        }
                    }
                }
            }
        }

        item {
            HeroPanel {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (ui.protocol == IrScanProtocol.FAN_PWM_12) {
                            val word = ((IrRecoveryEngine.normalizeFanPwmPrefix(ui.addressInput) and 0x3F) shl 6) or (ui.currentCommand and 0x3F)
                            String.format(Locale.ROOT, "0x%02X  (12b: 0x%03X)", ui.currentCommand, word)
                        } else {
                            String.format(Locale.ROOT, "0x%02X", ui.currentCommand)
                        },
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = if (ui.protocol == IrScanProtocol.FAN_PWM_12) {
                            "FanPWM12 · Prefix 0x${String.format(Locale.ROOT, "%02X", IrRecoveryEngine.normalizeFanPwmPrefix(ui.addressInput))} · 64 codes (0x00–0x3F)"
                        } else {
                            "${ui.protocol.flipperName} · Addr ${IrRecoveryEngine.normalizeAddressHex(ui.addressInput)} · Max 0x${ui.protocol.maxCommand.toString(16).uppercase()}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    AppStepSlider(
                        value = ui.currentCommand,
                        maxValue = ui.protocol.maxCommand,
                        onValueChange = { viewModel.matchRecovery.setRecoveryCommand(it, blastNow = false) },
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { viewModel.matchRecovery.stepRecoveryCommand(-1) }, colors = appTonalButtonColors(), modifier = Modifier.weight(1f)) { Text("Prev") }
                        Button(onClick = viewModel.matchRecovery::blastCurrentRecoveryCommand, modifier = Modifier.weight(1f)) { Text("Blast") }
                        FilledTonalButton(onClick = { viewModel.matchRecovery.stepRecoveryCommand(+1) }, colors = appTonalButtonColors(), modifier = Modifier.weight(1f)) { Text("Next") }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (ui.isAutoScanning) viewModel.matchRecovery.stopAutoScan()
                                else showAutoScanWarning = true
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            IconLabelContent(if (ui.isAutoScanning) AppIcons.Stop else AppIcons.PlayArrow, if (ui.isAutoScanning) "Stop" else "Auto", iconSize = 18.dp, gap = 4.dp)
                        }
                        Button(onClick = { viewModel.matchRecovery.keepCurrentRecoveryCommand() }, modifier = Modifier.weight(1f)) {
                            IconLabelContent(AppIcons.Add, "Keep", iconSize = 18.dp, gap = 4.dp)
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Quick keep", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(IrRecoveryEngine.quickLabelPresets, key = { it }) { preset ->
                        AppChip(label = preset, onClick = { viewModel.matchRecovery.keepCurrentRecoveryCommand(preset) })
                    }
                }
            }
        }
    }

    if (showAutoScanWarning) {
        AlertDialog(
            onDismissRequest = { showAutoScanWarning = false },
            title = { Text("Start auto scan?") },
            text = {
                Text("Auto scan blasts every command in order, which can open service menus or change TV settings. Stop immediately once the device responds.")
            },
            confirmButton = {
                Button(onClick = { showAutoScanWarning = false; viewModel.matchRecovery.toggleAutoScan() }) { Text("Start") }
            },
            dismissButton = { TextButton(onClick = { showAutoScanWarning = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ComposerPane(ui: RecoveryUiState, viewModel: MainViewModel) {
    val isSaving by viewModel.matchRecovery.isSaving.collectAsState()
    var renameTarget by remember { mutableStateOf<Pair<Long, String>?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = ui.saveName,
                    onValueChange = viewModel.matchRecovery::setRecoverySaveName,
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item(key = "__no_room__") {
                        AppChip(label = "None", selected = ui.saveRoom == null, onClick = { viewModel.matchRecovery.setRecoverySaveRoom(null) })
                    }
                    items(viewModel.presetRooms, key = { it }) { room ->
                        AppChip(label = room, selected = ui.saveRoom == room, onClick = { viewModel.matchRecovery.setRecoverySaveRoom(room) })
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ui.sourceItemId != null) {
                        Button(
                            onClick = { viewModel.matchRecovery.saveRecoveryComposer(replaceSource = true) },
                            enabled = ui.draftButtons.isNotEmpty() && !isSaving,
                            modifier = Modifier.weight(1f),
                        ) { IconLabelContent(AppIcons.Save, "Update", iconSize = 18.dp, gap = 4.dp) }
                        OutlinedButton(
                            onClick = { viewModel.matchRecovery.saveRecoveryComposer(replaceSource = false) },
                            enabled = ui.draftButtons.isNotEmpty() && !isSaving,
                            modifier = Modifier.weight(1f),
                        ) { Text("Save copy") }
                    } else {
                        Button(
                            onClick = { viewModel.matchRecovery.saveRecoveryComposer(replaceSource = false) },
                            enabled = ui.draftButtons.isNotEmpty() && !isSaving,
                            modifier = Modifier.weight(1f),
                        ) { IconLabelContent(AppIcons.Save, "Save", iconSize = 18.dp, gap = 4.dp) }
                    }
                }
            }
        }

        items(ui.draftButtons, key = { it.id }) { btn ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = btn.signal.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = btn.sourceLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { viewModel.devices.transmitSignalOnce(btn.signal) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.PlayArrow, contentDescription = "Test ${btn.signal.name}", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { renameTarget = btn.id to btn.signal.name },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.Edit, contentDescription = "Rename", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { viewModel.matchRecovery.moveDraftButton(btn.id, up = true) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.ArrowUpward, contentDescription = "Move up", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { viewModel.matchRecovery.moveDraftButton(btn.id, up = false) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.ArrowDownward, contentDescription = "Move down", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { viewModel.matchRecovery.removeDraftButton(btn.id) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.Delete, contentDescription = "Remove", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }

    renameTarget?.let { (id, currentName) ->
        TextInputDialog(
            title = "Rename Button",
            label = "Label",
            initialValue = currentName,
            confirmLabel = "Save",
            onDismiss = { renameTarget = null },
            onConfirm = { text ->
                viewModel.matchRecovery.renameDraftButton(id, text)
                renameTarget = null
            },
        )
    }
}
