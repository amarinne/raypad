package com.ez.flipperremote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ez.flipperremote.ir.IrSignal
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks ownership of the currently active hold-to-repeat key press so releasing an earlier
 * finger (or a delayed accessibility release) never cancels a newer button's active hold.
 */
internal class HoldPressCoordinator {
    private val nextPressId = AtomicLong(0L)
    private val activePressId = AtomicLong(0L)

    fun beginPress(): Long {
        val id = nextPressId.incrementAndGet()
        activePressId.set(id)
        return id
    }

    fun endPress(pressId: Long): Boolean = activePressId.compareAndSet(pressId, 0L)
}

internal val LocalHoldPressCoordinator = compositionLocalOf { HoldPressCoordinator() }

internal fun Modifier.holdToRepeat(
    key: Any?,
    onPressedChange: (Boolean) -> Unit,
    onStartHold: () -> Unit,
    onStopHold: () -> Unit,
): Modifier = composed {
    val currentOnPressedChange by rememberUpdatedState(onPressedChange)
    val currentOnStartHold by rememberUpdatedState(onStartHold)
    val currentOnStopHold by rememberUpdatedState(onStopHold)
    val pressCoordinator = LocalHoldPressCoordinator.current
    val a11yScope = rememberCoroutineScope()
    var a11yReleaseJob by remember(key) { mutableStateOf<Job?>(null) }
    var a11yGen by remember(key) { mutableIntStateOf(0) }
    semantics {
        onClick {
            val myGen = ++a11yGen
            val pressId = pressCoordinator.beginPress()
            a11yReleaseJob?.cancel()
            currentOnPressedChange(true)
            currentOnStartHold()
            a11yReleaseJob = a11yScope.launch {
                try {
                    delay(80L)
                } finally {
                    if (a11yGen == myGen) {
                        currentOnPressedChange(false)
                    }
                    if (pressCoordinator.endPress(pressId)) {
                        currentOnStopHold()
                    }
                }
            }
            true
        }
    }.pointerInput(key) {
        detectTapGestures(
            onPress = {
                a11yGen++
                val pressId = pressCoordinator.beginPress()
                a11yReleaseJob?.cancel()
                a11yReleaseJob = null
                currentOnPressedChange(true)
                currentOnStartHold()
                try {
                    tryAwaitRelease()
                } finally {
                    currentOnPressedChange(false)
                    if (pressCoordinator.endPress(pressId)) {
                        currentOnStopHold()
                    }
                }
            },
        )
    }
}

@Composable
internal fun OptionalCircleKey(
    signal: IrSignal?,
    icon: ImageVector,
    placeholderLabel: String,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    if (signal != null) {
        HardwareCircleKey(
            icon = icon,
            label = formatRemoteKeyLabel(signal.name),
            key = signal,
            onStartHold = { onStartHold(signal) },
            onStopHold = onStopHold,
        )
    } else {
        DimmedPlaceholderCircle(icon, placeholderLabel)
    }
}

@Composable
internal fun CircularDPadWheel(
    up: IrSignal,
    down: IrSignal,
    left: IrSignal,
    right: IrSignal,
    ok: IrSignal?,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(216.dp)
            .clip(CircleShape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainer)))
            .border(1.5.dp, colors.outlineVariant, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        HoldableIconZone(
            signal = up,
            icon = AppIcons.KeyboardArrowUp,
            description = "Up",
            iconSize = 30.dp,
            pressedAlpha = 0.18f,
            clipCircle = true,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp).width(96.dp).height(60.dp),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        HoldableIconZone(
            signal = down,
            icon = AppIcons.KeyboardArrowDown,
            description = "Down",
            iconSize = 30.dp,
            pressedAlpha = 0.18f,
            clipCircle = true,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp).width(96.dp).height(60.dp),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        HoldableIconZone(
            signal = left,
            icon = AppIcons.KeyboardArrowLeft,
            description = "Left",
            iconSize = 30.dp,
            pressedAlpha = 0.18f,
            clipCircle = true,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp).width(60.dp).height(96.dp),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        HoldableIconZone(
            signal = right,
            icon = AppIcons.KeyboardArrowRight,
            description = "Right",
            iconSize = 30.dp,
            pressedAlpha = 0.18f,
            clipCircle = true,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp).width(60.dp).height(96.dp),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )

        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(colors.surfaceContainerLowest)
                .border(1.dp, colors.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (ok != null) {
                var pressed by remember { mutableStateOf(false) }
                val scale by animateFloatAsState(
                    targetValue = if (pressed) 0.91f else 1f,
                    animationSpec = spring(stiffness = Spring.StiffnessHigh),
                    label = "ok_scale",
                )
                val bg by animateColorAsState(
                    targetValue = if (pressed) colors.primary else colors.surfaceContainerHigh,
                    animationSpec = tween(70),
                    label = "ok_bg",
                )
                val fg by animateColorAsState(
                    targetValue = if (pressed) colors.onPrimary else colors.primary,
                    animationSpec = tween(70),
                    label = "ok_fg",
                )
                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(CircleShape)
                        .background(bg)
                        .border(1.dp, colors.primary.copy(alpha = 0.55f), CircleShape)
                        .holdToRepeat(
                            key = ok,
                            onPressedChange = { pressed = it },
                            onStartHold = { onStartHold(ok) },
                            onStopHold = onStopHold,
                        )
                        .semantics {
                            role = Role.Button
                            contentDescription = "OK"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "OK",
                        color = fg,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
internal fun VerticalPillRocker(
    label: String,
    upIcon: ImageVector,
    downIcon: ImageVector,
    up: IrSignal,
    down: IrSignal,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pillShape = RoundedCornerShape(38.dp)
    Column(
        modifier = Modifier
            .width(84.dp)
            .height(142.dp)
            .clip(pillShape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerHigh)))
            .border(1.dp, colors.outlineVariant, pillShape),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        HoldableIconZone(
            signal = up,
            icon = upIcon,
            description = "$label up",
            iconSize = 26.dp,
            pressedAlpha = 0.22f,
            clipCircle = false,
            modifier = Modifier.fillMaxWidth().weight(1f),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = colors.onSurfaceVariant,
            letterSpacing = 1.sp,
        )
        HoldableIconZone(
            signal = down,
            icon = downIcon,
            description = "$label down",
            iconSize = 26.dp,
            pressedAlpha = 0.22f,
            clipCircle = false,
            modifier = Modifier.fillMaxWidth().weight(1f),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
    }
}

@Composable
private fun HoldableIconZone(
    signal: IrSignal,
    icon: ImageVector,
    description: String,
    iconSize: Dp,
    pressedAlpha: Float,
    clipCircle: Boolean,
    modifier: Modifier = Modifier,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        targetValue = if (pressed) colors.primary.copy(alpha = pressedAlpha) else Color.Transparent,
        animationSpec = tween(70),
        label = "zone_bg",
    )
    val tint by animateColorAsState(
        targetValue = if (pressed) colors.primary else colors.onSurface,
        animationSpec = tween(70),
        label = "zone_fg",
    )
    Box(
        modifier = modifier
            .then(if (clipCircle) Modifier.clip(CircleShape) else Modifier)
            .background(bg)
            .holdToRepeat(
                key = signal,
                onPressedChange = { pressed = it },
                onStartHold = { onStartHold(signal) },
                onStopHold = onStopHold,
            )
            .semantics {
                role = Role.Button
                contentDescription = description
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(iconSize))
    }
}

@Composable
internal fun TvNumpadDeck(
    digits: Map<Int, IrSignal>,
    dashKey: IrSignal?,
    preChKey: IrSignal?,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val rows = listOf(
        listOf(digits[1], digits[2], digits[3]),
        listOf(digits[4], digits[5], digits[6]),
        listOf(digits[7], digits[8], digits[9]),
        listOf(dashKey, digits[0], preChKey),
    )
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEach { row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { sig ->
                    if (sig != null) {
                        HoldableHardwareSurface(
                            signal = sig,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.weight(1f).height(50.dp),
                            onStartHold = onStartHold,
                            onStopHold = onStopHold,
                        ) {
                            Text(
                                text = formatRemoteKeyLabel(sig.name),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun BalancedSignalGrid(
    signals: List<IrSignal>,
    useColorSwatches: Boolean = false,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    if (signals.isEmpty()) return

    if (signals.size == 5 && !useColorSwatches) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HardwareGridKey(
                signal = signals.first(),
                height = 66.dp,
                horizontalLayout = true,
                modifier = Modifier.fillMaxWidth(),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
            signals.drop(1).chunked(2).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { sig ->
                        HardwareGridKey(
                            signal = sig,
                            height = 72.dp,
                            modifier = Modifier.weight(1f),
                            onStartHold = onStartHold,
                            onStopHold = onStopHold,
                        )
                    }
                }
            }
        }
        return
    }

    val cols = if (signals.size <= 6 && !useColorSwatches) 2 else 3
    val keyHeight = if (cols == 2) 74.dp else 64.dp

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        signals.chunked(cols).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { sig ->
                    HardwareGridKey(
                        signal = sig,
                        height = keyHeight,
                        swatchColor = if (useColorSwatches) colorSwatchForSignal(sig.name) else null,
                        modifier = Modifier.weight(1f),
                        onStartHold = onStartHold,
                        onStopHold = onStopHold,
                    )
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
internal fun HeroPowerHaloKey(
    signal: IrSignal,
    label: String? = null,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val highlighted = signal.name in LocalHighlightedSignals.current
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "hero_pwr_scale",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .size(92.dp)
                .clip(CircleShape)
                .background(
                    if (highlighted) colors.secondary.copy(alpha = 0.24f)
                    else colors.primary.copy(alpha = if (pressed) 0.34f else 0.18f),
                )
                .then(if (highlighted) Modifier.border(1.5.dp, colors.secondary, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(78.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .clip(CircleShape)
                    .background(Brush.verticalGradient(listOf(colors.primary, colors.primary.copy(alpha = 0.84f))))
                    .border(1.dp, colors.primary, CircleShape)
                    .holdToRepeat(
                        key = signal,
                        onPressedChange = { pressed = it },
                        onStartHold = { onStartHold(signal) },
                        onStopHold = onStopHold,
                    )
                    .semantics {
                        role = Role.Button
                        contentDescription = label ?: "Power"
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = AppIcons.PowerSettingsNew,
                    contentDescription = null,
                    tint = colors.onPrimary,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
internal fun HardwareCircleKey(
    icon: ImageVector,
    label: String,
    key: IrSignal? = null,
    accentOrange: Boolean = false,
    size: Dp = 60.dp,
    onStartHold: () -> Unit,
    onStopHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "circle_scale",
    )
    val bgTop = when {
        accentOrange -> colors.primary
        pressed -> colors.surfaceContainerHigh
        else -> colors.surfaceContainerHighest
    }
    val bgBottom = when {
        accentOrange -> colors.primary.copy(alpha = 0.84f)
        pressed -> colors.surfaceContainerHighest
        else -> colors.surfaceContainerHigh
    }
    val fg = when {
        accentOrange -> colors.onPrimary
        pressed -> colors.primary
        else -> colors.onSurface
    }
    val borderColor = when {
        accentOrange -> colors.primary
        pressed -> colors.primary.copy(alpha = 0.65f)
        else -> colors.outlineVariant
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.width(76.dp),
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(CircleShape)
                .background(Brush.verticalGradient(listOf(bgTop, bgBottom)))
                .border(1.dp, borderColor, CircleShape)
                .holdToRepeat(
                    key = key ?: label,
                    onPressedChange = { pressed = it },
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
                .semantics {
                    role = Role.Button
                    contentDescription = label
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(26.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ToggleCircleKey(
    icon: ImageVector,
    label: String,
    active: Boolean,
    badgeCount: Int = 0,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val border = if (active) colors.primary else colors.outlineVariant
    val fg = if (active) colors.onPrimaryContainer else colors.onSurface

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.width(76.dp),
    ) {
        Box(
            modifier = Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(
                    if (active) {
                        Brush.verticalGradient(listOf(colors.primaryContainer, colors.primaryContainer))
                    } else {
                        Brush.verticalGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerHigh))
                    },
                )
                .border(1.dp, border, CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(26.dp))
            if (badgeCount > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(colors.primary),
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) colors.primary else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun DimmedPlaceholderCircle(icon: ImageVector, label: String) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .width(76.dp)
            .graphicsLayer { alpha = 0.26f },
    ) {
        Box(
            modifier = Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh)
                .border(1.dp, colors.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
        }
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
internal fun HardwareGridKey(
    signal: IrSignal,
    height: Dp,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalLayout: Boolean = false,
    swatchColor: Color? = null,
) {
    val label = remember(signal.name) { formatRemoteKeyLabel(signal.name) }
    val icon = remember(signal.name) { iconForSignal(signal.name) }

    HoldableHardwareSurface(
        signal = signal,
        shape = RoundedCornerShape(18.dp),
        modifier = modifier.height(height),
        onStartHold = onStartHold,
        onStopHold = onStopHold,
    ) {
        if (horizontalLayout) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 14.dp),
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(horizontal = 8.dp),
            ) {
                if (swatchColor != null) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(swatchColor)
                            .border(1.5.dp, Color.White.copy(alpha = 0.4f), CircleShape),
                    )
                } else {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun MoreKeysWideButton(count: Int, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerHigh)))
            .border(1.dp, colors.outlineVariant, shape)
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(AppIcons.MoreHoriz, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = "More ($count)",
            style = MaterialTheme.typography.labelLarge,
            color = colors.onSurface,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun HoldableHardwareSurface(
    signal: IrSignal,
    shape: Shape,
    modifier: Modifier = Modifier,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val highlighted = signal.name in LocalHighlightedSignals.current
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "hw_scale",
    )
    val top = when {
        pressed -> colors.surfaceContainerHigh
        highlighted -> lerp(colors.surfaceContainerHighest, colors.secondary, 0.14f)
        else -> colors.surfaceContainerHighest
    }
    val bottom = when {
        pressed -> colors.surfaceContainerHighest
        highlighted -> lerp(colors.surfaceContainerHigh, colors.secondary, 0.08f)
        else -> colors.surfaceContainerHigh
    }
    val border = when {
        pressed -> colors.primary.copy(alpha = 0.8f)
        highlighted -> colors.primary
        else -> colors.outlineVariant
    }
    val borderWidth = if (highlighted) 1.5.dp else 1.dp

    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(Brush.verticalGradient(listOf(top, bottom)))
            .border(borderWidth, border, shape)
            .holdToRepeat(
                key = signal,
                onPressedChange = { pressed = it },
                onStartHold = { onStartHold(signal) },
                onStopHold = onStopHold,
            )
            .semantics {
                role = Role.Button
                contentDescription = formatRemoteKeyLabel(signal.name)
            },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
