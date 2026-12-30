package com.ez.flipperremote.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ez.flipperremote.ir.GroupedRemoteLayout
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import java.util.Locale

private val BezelGlassTop = Color(0xFF0D1719)
private val BezelGlassBottom = Color(0xFF091113)
private val BezelTeal = Color(0xFF4DD6C5)
private val BezelGhost = Color(0xFF1E2E31)
private val BezelDim = Color(0xFF6B8086)
internal val LocalHighlightedSignals = compositionLocalOf<Set<String>> { emptySet() }

@Composable
fun CategoryHandheldRemoteBody(
    category: DeviceCategory,
    grouped: GroupedRemoteLayout,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
    modifier: Modifier = Modifier,
    highlightedSignalNames: Set<String> = emptySet(),
    onSignalPressed: ((IrSignal) -> Unit)? = null,
    externalTxCount: Long? = null,
) {
    var localTxCount by remember { mutableLongStateOf(0L) }
    var lastPressed by remember { mutableStateOf<String?>(null) }
    var showExtrasSheet by remember { mutableStateOf(false) }
    val holdPressCoordinator = remember { HoldPressCoordinator() }

    val startHoldTracked: (IrSignal) -> Unit = { sig ->
        if (externalTxCount == null) localTxCount++
        lastPressed = formatRemoteKeyLabel(sig.name)
        onSignalPressed?.invoke(sig)
        onStartHold(sig)
    }

    val useTvLayout = category == DeviceCategory.TV ||
        (category == DeviceCategory.OTHER_IR && grouped.looksLikeTvLayout)

    val fanOrdered = remember(category, grouped) {
        if (category == DeviceCategory.FAN) fanOrderedKeys(grouped) else emptyList()
    }

    val extrasForSheet = remember(category, grouped, useTvLayout, fanOrdered) {
        when {
            useTvLayout -> resolveTvExtras(grouped)
            category == DeviceCategory.FAN -> if (fanOrdered.size > 9) fanOrdered.drop(9) else emptyList()
            category == DeviceCategory.AUDIO -> buildList {
                listOfNotNull(
                    grouped.menu,
                    grouped.home,
                    grouped.back,
                    grouped.exit,
                    grouped.info,
                    if (!grouped.hasVolRocker) grouped.volUp else null,
                    if (!grouped.hasVolRocker) grouped.volDown else null,
                    grouped.chUp,
                    grouped.chDown,
                    grouped.brightUp,
                    grouped.brightDown,
                    grouped.speedUp,
                    grouped.speedDown,
                    grouped.up,
                    grouped.down,
                    grouped.left,
                    grouped.right,
                    grouped.ok,
                    grouped.rewind,
                    grouped.fastForward,
                ).forEach(::add)
                addAll(grouped.digits.values)
                grouped.dashKey?.let(::add)
                grouped.preChKey?.let(::add)
                if (grouped.remaining.size > 8) addAll(grouped.remaining.drop(8))
            }
            category == DeviceCategory.LIGHT -> buildList {
                listOfNotNull(
                    grouped.source,
                    grouped.menu,
                    grouped.home,
                    grouped.back,
                    grouped.exit,
                    grouped.mute,
                    grouped.info,
                    grouped.volUp,
                    grouped.volDown,
                    grouped.chUp,
                    grouped.chDown,
                    if (!grouped.hasBrightRocker) grouped.brightUp else null,
                    if (!grouped.hasBrightRocker) grouped.brightDown else null,
                    grouped.speedUp,
                    grouped.speedDown,
                    grouped.up,
                    grouped.down,
                    grouped.left,
                    grouped.right,
                    grouped.ok,
                    grouped.playPause,
                    grouped.prevTrack,
                    grouped.nextTrack,
                    grouped.stop,
                    grouped.rewind,
                    grouped.fastForward,
                ).forEach(::add)
                addAll(grouped.digits.values)
                grouped.dashKey?.let(::add)
                grouped.preChKey?.let(::add)
            }
            else -> buildList {
                listOfNotNull(
                    if (!grouped.hasVolRocker) grouped.volUp else null,
                    if (!grouped.hasVolRocker) grouped.volDown else null,
                    if (!grouped.hasChRocker) grouped.chUp else null,
                    if (!grouped.hasChRocker) grouped.chDown else null,
                    grouped.brightUp,
                    grouped.brightDown,
                    grouped.speedUp,
                    grouped.speedDown,
                    grouped.up,
                    grouped.down,
                    grouped.left,
                    grouped.right,
                    grouped.ok,
                    grouped.playPause,
                    grouped.prevTrack,
                    grouped.nextTrack,
                    grouped.stop,
                    grouped.rewind,
                    grouped.fastForward,
                ).forEach(::add)
                addAll(grouped.digits.values)
                grouped.dashKey?.let(::add)
                grouped.preChKey?.let(::add)
            }
        }
    }

    CompositionLocalProvider(
        LocalHighlightedSignals provides highlightedSignalNames,
        LocalHoldPressCoordinator provides holdPressCoordinator,
    ) {
        HandheldRemoteShell(
            categoryLabel = category.label.uppercase(Locale.ROOT),
            lastPressed = lastPressed,
            txCount = externalTxCount ?: localTxCount,
            modifier = modifier,
        ) {
            when {
                useTvLayout -> TvHandheldContent(
                    grouped = grouped,
                    extraCount = extrasForSheet.size,
                    onOpenExtras = { showExtrasSheet = true },
                    onStartHold = startHoldTracked,
                    onStopHold = onStopHold,
                )

                category == DeviceCategory.FAN -> FanHandheldContent(
                    grouped = grouped,
                    orderedKeys = fanOrdered,
                    extraCount = extrasForSheet.size,
                    onOpenExtras = { showExtrasSheet = true },
                    onStartHold = startHoldTracked,
                    onStopHold = onStopHold,
                )

                category == DeviceCategory.AUDIO -> AudioHandheldContent(
                    grouped = grouped,
                    extraCount = extrasForSheet.size,
                    onOpenExtras = { showExtrasSheet = true },
                    onStartHold = startHoldTracked,
                    onStopHold = onStopHold,
                )

                category == DeviceCategory.LIGHT -> LightHandheldContent(
                    grouped = grouped,
                    extraCount = extrasForSheet.size,
                    onOpenExtras = { showExtrasSheet = true },
                    onStartHold = startHoldTracked,
                    onStopHold = onStopHold,
                )

                else -> GenericHandheldContent(
                    grouped = grouped,
                    extraCount = extrasForSheet.size,
                    onOpenExtras = { showExtrasSheet = true },
                    onStartHold = startHoldTracked,
                    onStopHold = onStopHold,
                )
            }
        }

        if (showExtrasSheet && extrasForSheet.isNotEmpty()) {
            AppBottomSheet(onDismiss = { showExtrasSheet = false }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "More keys",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                    ) {
                        itemsIndexed(extrasForSheet, key = { idx, sig -> "$idx:${sig.name}" }) { _, sig ->
                            HardwareGridKey(
                                signal = sig,
                                height = 60.dp,
                                onStartHold = startHoldTracked,
                                onStopHold = onStopHold,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun resolveTvExtras(grouped: GroupedRemoteLayout): List<IrSignal> {
    val mainSlots = resolveTvSlots(grouped, extraCount = 1)
    val usedOnMainPad = buildSet {
        mainSlots.primaryPower?.let(::add)
        mainSlots.slot2?.let(::add)
        mainSlots.slot3?.let(::add)
        mainSlots.slot4?.let(::add)
        mainSlots.slot5FallbackInfo?.let(::add)
        mainSlots.slot6?.let(::add)
        mainSlots.centerQuick?.let(::add)
        mainSlots.mute?.let(::add)
    }
    val candidates = buildList {
        listOfNotNull(
            grouped.powerOff,
            grouped.exit,
            grouped.info,
            grouped.brightUp,
            grouped.brightDown,
            grouped.speedUp,
            grouped.speedDown,
            grouped.playPause,
            grouped.prevTrack,
            grouped.nextTrack,
            grouped.rewind,
            grouped.fastForward,
            grouped.stop,
        ).forEach { sig -> if (sig !in usedOnMainPad) add(sig) }
        grouped.remaining.forEach { sig -> if (sig !in usedOnMainPad) add(sig) }
    }
    if (candidates.size == 1 && candidates[0] == grouped.exit) {
        return emptyList()
    }
    return candidates
}

@Composable
private fun HandheldRemoteShell(
    categoryLabel: String,
    lastPressed: String?,
    txCount: Long,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shellShape = RoundedCornerShape(32.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shellShape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHigh, colors.surfaceContainerLow)))
            .border(1.dp, colors.outlineVariant, shellShape)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = spaceBetweenWithMinGap(14.dp),
    ) {
        IrEmitterBezel(
            categoryLabel = categoryLabel,
            lastPressed = lastPressed,
            txCount = txCount,
        )
        content()
    }
}

@Composable
private fun IrEmitterBezel(
    categoryLabel: String,
    lastPressed: String?,
    txCount: Long,
) {
    val bezelShape = RoundedCornerShape(16.dp)
    val pulse = remember { Animatable(0f) }
    val seenTx = remember { mutableLongStateOf(txCount) }
    LaunchedEffect(txCount) {
        if (txCount != seenTx.longValue) {
            seenTx.longValue = txCount
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(durationMillis = 650))
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(bezelShape)
            .background(Brush.verticalGradient(listOf(BezelGlassTop, BezelGlassBottom)))
            .drawWithContent {
                drawContent()
                val strokePx = 1.dp.toPx()
                val radiusPx = 16.dp.toPx()
                drawRoundRect(
                    color = lerp(BezelGhost, BezelTeal, pulse.value * 0.65f),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = categoryLabel,
            color = BezelDim,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.4.sp,
        )
        if (lastPressed != null) {
            Box(modifier = Modifier.weight(1f)) {
                Text(
                    text = " · $lastPressed",
                    color = lerp(BezelDim, BezelTeal, 0.35f),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = " · $lastPressed",
                    color = BezelTeal,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.graphicsLayer { alpha = pulse.value },
                )
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .drawBehind { drawCircle(color = lerp(BezelGhost, BezelTeal, pulse.value)) },
        )
        Spacer(Modifier.width(5.dp))
        Box(contentAlignment = Alignment.Center) {
            Text(text = "IR", color = BezelDim, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            Text(
                text = "IR",
                color = BezelTeal,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.graphicsLayer { alpha = pulse.value },
            )
        }
    }
}
