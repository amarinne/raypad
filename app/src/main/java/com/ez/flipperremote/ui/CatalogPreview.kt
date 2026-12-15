package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.RemoteButtonGrouper
import com.ez.flipperremote.model.DeviceCategory

@Composable
internal fun CatalogPreviewContent(
    ui: IrdbUiState,
    preview: IrdbRemoteEntry,
    viewModel: MainViewModel,
    onOpenSave: () -> Unit,
    onBrowseBrandStaticAc: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val statefulFamily = remember(preview.uniqueKey) { IrdbIndexEngine.resolveStatefulAcFamily(preview) }
    val primarySignal = remember(ui.previewSignals) { IrPrimarySignalSelector.selectPrimary(ui.previewSignals) }
    val irTxPulseCount by viewModel.irTxPulseCount.collectAsState()
    val irTransport by viewModel.irTransportStatus.collectAsState()
    val hasIrOutput = irTransport.hasAnyReady
    val isSaving by viewModel.catalog.isSaving.collectAsState()
    var lastPressedSignal by remember(preview.uniqueKey) { mutableStateOf<IrSignal?>(null) }
    val canSwipePresets = ui.results.size > 1 && ui.previewIndex >= 0
    val swipeThresholdPx = with(LocalDensity.current) { 56.dp.toPx() }
    val swipeModifier = if (canSwipePresets) {
        Modifier.pointerInput(preview.uniqueKey, ui.results.size, swipeThresholdPx) {
            var totalDx = 0f
            detectHorizontalDragGestures(
                onDragStart = { totalDx = 0f },
                onHorizontalDrag = { _, dragAmount -> totalDx += dragAmount },
                onDragEnd = {
                    if (totalDx <= -swipeThresholdPx) {
                        viewModel.catalog.stepIrdbPreview(+1, autoBlastPrimary = false)
                    } else if (totalDx >= swipeThresholdPx) {
                        viewModel.catalog.stepIrdbPreview(-1, autoBlastPrimary = false)
                    }
                    totalDx = 0f
                },
                onDragCancel = { totalDx = 0f },
            )
        }
    } else {
        Modifier
    }

    Column(modifier = modifier) {
        if (ui.previewLoading) AppLinearProgress()

        if (statefulFamily != null) {
            StatefulAcPreviewPane(
                family = statefulFamily,
                acState = ui.previewAcState,
                hasIrOutput = hasIrOutput,
                onAdjustTemp = { viewModel.catalog.adjustPreviewAcTemp(statefulFamily, it) },
                onSendCool = { viewModel.catalog.blastStatefulAcTest(statefulFamily, power = true) },
                onSendOff = { viewModel.catalog.blastStatefulAcTest(statefulFamily, power = false) },
                onBrowseOther = { onBrowseBrandStaticAc(statefulFamily.displayName.substringBefore(' ')) },
                onSave = onOpenSave,
                canSave = ui.previewRawContent != null && !isSaving,
                modifier = Modifier.fillMaxSize(),
            )
            return
        }

        val activeTestSignal = lastPressedSignal ?: primarySignal

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (ui.results.size > 1 && ui.previewIndex >= 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(onClick = { viewModel.catalog.stepIrdbPreview(-1, autoBlastPrimary = false) }) {
                            Icon(AppIcons.KeyboardArrowLeft, contentDescription = null)
                            Text("Prev")
                        }
                        Text("${ui.previewIndex + 1} / ${ui.results.size}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { viewModel.catalog.stepIrdbPreview(+1, autoBlastPrimary = false) }) {
                            Text("Next")
                            Icon(AppIcons.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                }
            }

            AppSegmentedBar(
                count = 2,
                selectedIndex = if (ui.previewShowCodes) 1 else 0,
                labelFor = { if (it == 0) "Pad" else "Codes (${ui.previewSignals.size})" },
                onSelect = { idx ->
                    val wantCodes = idx == 1
                    if (wantCodes != ui.previewShowCodes) viewModel.catalog.togglePreviewShowCodes()
                },
            )
        }

        if (ui.previewShowCodes) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                catalogSignalInspectorItems(
                    signals = ui.previewSignals,
                    isSignalWorking = { it in ui.previewConfirmedWorkingKeys },
                    onTestSignal = { sig ->
                        lastPressedSignal = sig
                        viewModel.catalog.transmitPreviewSignalOnce(sig)
                    },
                    onToggleWorking = { sig -> viewModel.catalog.togglePreviewWorkingKey(sig.name) },
                    onCopyMessage = { msg -> viewModel.notifyCopied(msg) },
                )
            }
        } else if (ui.previewSignals.isNotEmpty()) {
            val previewCategory = remember(preview.category) { DeviceCategory.fromCatalogCategory(preview.category) }
            val grouped = remember(ui.previewSignals, previewCategory) { RemoteButtonGrouper.group(ui.previewSignals, previewCategory) }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(swipeModifier)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                key(preview.uniqueKey) {
                    CategoryHandheldRemoteBody(
                        category = previewCategory,
                        grouped = grouped,
                        onStartHold = viewModel.devices::startSignalHold,
                        onStopHold = viewModel.devices::stopSignalHold,
                        highlightedSignalNames = ui.previewConfirmedWorkingKeys,
                        onSignalPressed = { sig -> lastPressedSignal = sig },
                        externalTxCount = irTxPulseCount,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(swipeModifier)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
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
                            text = if (ui.previewLoading) "Loading ${preview.brand} ${CatalogPresetLabel.displayModel(preview)}" else "No buttons loaded",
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

        CatalogPreviewThumbDeck(
            ui = ui,
            activeTestSignal = activeTestSignal,
            canSave = ui.previewRawContent != null && !isSaving,
            onTestSignal = { sig ->
                lastPressedSignal = sig
                viewModel.catalog.transmitPreviewSignalOnce(sig)
            },
            onNextAutoBlast = { viewModel.catalog.stepIrdbPreview(+1, autoBlastPrimary = true) },
            onToggleWorking = { viewModel.catalog.togglePreviewWorkingKey(it) },
            onMatchPivot = { viewModel.matchRecovery.pivotFromCatalogPreviewWorking(activeTestSignal) },
            onOpenSave = onOpenSave,
        )
    }
}

@Composable
private fun CatalogPreviewThumbDeck(
    ui: IrdbUiState,
    activeTestSignal: IrSignal?,
    canSave: Boolean,
    onTestSignal: (IrSignal) -> Unit,
    onNextAutoBlast: () -> Unit,
    onToggleWorking: (String) -> Unit,
    onMatchPivot: () -> Unit,
    onOpenSave: () -> Unit,
) {
    val confirmedCount = ui.previewConfirmedWorkingKeys.size
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppDivider()

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (activeTestSignal != null) {
                    Button(
                        onClick = { onTestSignal(activeTestSignal) },
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        IconLabelContent(AppIcons.PowerSettingsNew, "Test ${formatRemoteKeyLabel(activeTestSignal.name)}", iconSize = 18.dp, gap = 6.dp)
                    }
                }
                if (ui.results.size > 1 && ui.previewIndex >= 0) {
                    FilledTonalButton(
                        onClick = onNextAutoBlast,
                        colors = appTonalButtonColors(),
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) { Text("No · test next", maxLines = 1) }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (activeTestSignal != null) {
                    val isConfirmed = activeTestSignal.name in ui.previewConfirmedWorkingKeys
                    AppChip(
                        label = if (isConfirmed) "Works" else "Mark works",
                        selected = isConfirmed,
                        leadingIcon = if (isConfirmed) AppIcons.Check else null,
                        onClick = { onToggleWorking(activeTestSignal.name) },
                    )
                }
                if (confirmedCount > 0) {
                    OutlinedButton(
                        onClick = onMatchPivot,
                        modifier = Modifier.weight(1f).height(42.dp),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        IconLabelContent(
                            icon = AppIcons.TrackChanges,
                            label = "Match ($confirmedCount)",
                            iconSize = 15.dp,
                            gap = 4.dp,
                        )
                    }
                }
                Button(
                    onClick = onOpenSave,
                    enabled = canSave,
                    modifier = Modifier.weight(1f).height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    IconLabelContent(AppIcons.Save, "Save", iconSize = 16.dp, gap = 5.dp)
                }
            }
        }
    }
}

@Composable
internal fun StatefulAcPreviewPane(
    family: AcProtocolFamily,
    acState: AcState,
    hasIrOutput: Boolean = true,
    onAdjustTemp: (Int) -> Unit,
    onSendCool: () -> Unit,
    onSendOff: () -> Unit,
    onBrowseOther: () -> Unit,
    onSave: () -> Unit,
    canSave: Boolean,
    modifier: Modifier = Modifier,
) {
    val bezelShape = RoundedCornerShape(24.dp)
    val glassShape = RoundedCornerShape(16.dp)
    val lcdTeal = Color(0xFF4DD6C5)
    val lcdText = Color(0xFFDDF7F2)
    val lcdDim = Color(0xFF6B8086)
    val lcdGlassTop = if (acState.power) Color(0xFF142A2E) else Color(0xFF0D1719)
    val lcdGlassBottom = Color(0xFF091113)

    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(bezelShape)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, bezelShape)
                .padding(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(glassShape)
                    .background(Brush.verticalGradient(listOf(lcdGlassTop, lcdGlassBottom)))
                    .border(1.dp, if (acState.power) lcdTeal.copy(alpha = 0.45f) else Color(0xFF1E2E31), glassShape)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (acState.power) "COOL" else "STANDBY",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp,
                        color = if (acState.power) lcdTeal else lcdDim,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (acState.power && hasIrOutput) lcdTeal else Color(0xFF1E2E31)),
                        )
                        Text(
                            text = "IR",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (acState.power && hasIrOutput) lcdTeal else lcdDim,
                        )
                    }
                }
                Text(
                    text = if (acState.power) "${acState.tempC}°C" else "OFF",
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = 68.sp,
                        lineHeight = 72.sp,
                        fontWeight = FontWeight.Light,
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (acState.power) lcdText else lcdDim,
                )
                Text(
                    text = "${family.brands} · ${family.minTempC}–${family.maxTempC}°C",
                    style = MaterialTheme.typography.bodySmall,
                    color = lcdDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp),
                ) {
                    FilledTonalButton(
                        onClick = { onAdjustTemp(-1) },
                        enabled = !acState.power || acState.tempC > family.minTempC,
                        colors = appTonalButtonColors(),
                    ) { Icon(AppIcons.Remove, contentDescription = "Cooler") }
                    FilledTonalButton(
                        onClick = { onAdjustTemp(+1) },
                        enabled = !acState.power || acState.tempC < family.maxTempC,
                        colors = appTonalButtonColors(),
                    ) { Icon(AppIcons.Add, contentDescription = "Warmer") }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onSendCool,
                modifier = Modifier.weight(1f).height(50.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                IconLabelContent(AppIcons.PowerSettingsNew, "Cool ${acState.tempC}°", iconSize = 18.dp, gap = 6.dp)
            }
            FilledTonalButton(
                onClick = onSendOff,
                colors = appTonalButtonColors(),
                modifier = Modifier.weight(1f).height(50.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) { Text("Turn off", maxLines = 1) }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onBrowseOther, modifier = Modifier.weight(1f).height(46.dp)) { Text("Other codes", maxLines = 1) }
            Button(onClick = onSave, enabled = canSave, modifier = Modifier.weight(1f).height(46.dp)) {
                IconLabelContent(AppIcons.Save, "Save", iconSize = 18.dp, gap = 6.dp)
            }
        }
    }
}
