package com.ez.flipperremote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ez.flipperremote.ac.AcCapabilities
import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// The LCD keeps one look in light and dark themes, like a physical display.
private val LcdGlassTop = Color(0xFF0D1719)
private val LcdGlassBottom = Color(0xFF091113)
private val LcdTeal = Color(0xFF4DD6C5)
private val LcdOrange = Color(0xFFFFA547)
private val LcdText = Color(0xFFDDF7F2)
private val LcdGhost = Color(0xFF1E2E31)
private val LcdDim = Color(0xFF5E7378)

private val RemoteModes = listOf(AcMode.AUTO, AcMode.COOL, AcMode.DRY, AcMode.FAN, AcMode.HEAT)
private val FanCycle = listOf(AcFanSpeed.AUTO, AcFanSpeed.LOW, AcFanSpeed.MEDIUM, AcFanSpeed.HIGH)

private fun AcMode.icon(): ImageVector = when (this) {
    AcMode.AUTO -> AppIcons.HdrAuto
    AcMode.COOL -> AppIcons.AcUnit
    AcMode.DRY -> AppIcons.WaterDrop
    AcMode.FAN -> AppIcons.Air
    AcMode.HEAT -> AppIcons.WbSunny
}

private fun AcMode.lcdAccent(): Color = if (this == AcMode.HEAT) LcdOrange else LcdTeal

private fun AcFanSpeed.bars(): Int = when (this) {
    AcFanSpeed.AUTO -> 0
    AcFanSpeed.LOW -> 1
    AcFanSpeed.MEDIUM -> 2
    AcFanSpeed.HIGH -> 3
    AcFanSpeed.TURBO -> 4
}

/**
 * Handheld AC remote shared by saved stateful remotes and the AC tab. Every key press calls [onUpdate],
 * which transmits immediately. Keys for features outside [capabilities] stay visible but disabled.
 */
@Composable
fun AcRemoteController(
    state: AcState,
    capabilities: AcCapabilities,
    minTempC: Int,
    maxTempC: Int,
    txCount: Int,
    onUpdate: ((AcState) -> AcState) -> Unit,
    onResend: () -> Unit,
    modifier: Modifier = Modifier,
    sentCaption: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shellShape = RoundedCornerShape(32.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shellShape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHigh, colors.surfaceContainerLow)))
            .border(1.dp, colors.outlineVariant, shellShape)
            .padding(horizontal = 14.dp, vertical = 16.dp),
        verticalArrangement = spaceBetweenWithMinGap(14.dp),
    ) {
        AcLcd(state = state, capabilities = capabilities, txCount = txCount, sentCaption = sentCaption)
        PowerTempDeck(
            state = state,
            minTempC = minTempC,
            maxTempC = maxTempC,
            halfDegree = capabilities.halfDegree,
            onUpdate = onUpdate,
        )
        ModeSelector(selected = state.mode, onSelect = { mode -> onUpdate { it.copy(power = true, mode = mode) } })
        FunctionKeypad(state = state, capabilities = capabilities, onUpdate = onUpdate, onResend = onResend)
    }
}

@Composable
private fun AcLcd(
    state: AcState,
    capabilities: AcCapabilities,
    txCount: Int,
    sentCaption: String?,
) {
    val bezelShape = RoundedCornerShape(22.dp)
    val glassShape = RoundedCornerShape(15.dp)
    val accent = state.mode.lcdAccent()
    val glassTop by animateColorAsState(
        targetValue = if (state.power) lerp(LcdGlassTop, accent, 0.12f) else LcdGlassTop,
        animationSpec = tween(durationMillis = 220),
        label = "lcd_glass_top",
    )

    val pulse = remember { Animatable(0f) }
    val seenTx = remember { mutableIntStateOf(txCount) }
    LaunchedEffect(txCount) {
        if (txCount != seenTx.intValue) {
            seenTx.intValue = txCount
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(durationMillis = 700))
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(bezelShape)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, bezelShape)
            .padding(6.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(glassShape)
                .background(Brush.verticalGradient(listOf(glassTop, LcdGlassBottom)))
                .drawWithContent {
                    drawContent()
                    val strokePx = 1.dp.toPx()
                    val radiusPx = 15.dp.toPx()
                    drawRoundRect(
                        color = lerp(LcdGhost, LcdTeal, pulse.value * 0.6f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        style = Stroke(width = strokePx),
                    )
                }
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val modeColor = if (state.power) accent else LcdGhost
                Icon(state.mode.icon(), contentDescription = null, tint = modeColor, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = state.mode.label.uppercase(),
                    color = modeColor,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                )
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .drawBehind {
                            drawCircle(color = lerp(LcdGhost, LcdTeal, pulse.value))
                        },
                )
                Spacer(Modifier.width(5.dp))
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = "IR",
                        color = LcdDim,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "IR",
                        color = LcdTeal,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.graphicsLayer { alpha = pulse.value },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val digitStyle = MaterialTheme.typography.displayLarge.copy(
                    fontSize = 76.sp,
                    lineHeight = 80.sp,
                    fontWeight = FontWeight.Light,
                    fontFeatureSettings = "tnum",
                    letterSpacing = (-2).sp,
                )
                if (state.power) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = state.tempC.toString(),
                            style = digitStyle,
                            color = LcdText,
                            modifier = Modifier.alignByBaseline(),
                        )
                        if (capabilities.halfDegree) {
                            Text(
                                text = if (state.tempHalf) ".5" else ".0",
                                style = MaterialTheme.typography.headlineLarge.copy(
                                    fontWeight = FontWeight.Light,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = LcdText.copy(alpha = 0.82f),
                                modifier = Modifier.alignByBaseline(),
                            )
                        }
                    }
                    Text(
                        text = "°C",
                        style = MaterialTheme.typography.headlineSmall,
                        color = accent,
                        modifier = Modifier.align(Alignment.Top).padding(top = 14.dp, start = 4.dp),
                    )
                } else {
                    Text(text = "OFF", style = digitStyle, color = LcdDim)
                }
                Spacer(Modifier.weight(1f))
                FanMeter(fan = state.fan, active = state.power && capabilities.fanSpeed)
            }

            Row(
                modifier = Modifier.fillMaxWidth().height(22.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.power) {
                    if (state.swing && capabilities.swingV) LcdIndicator(AppIcons.SwapVert, "Vertical swing")
                    if (state.swingH && capabilities.swingH) LcdIndicator(AppIcons.SwapHoriz, "Horizontal swing")
                    if (state.powerful && capabilities.powerful) LcdIndicator(AppIcons.Bolt, "Turbo", LcdOrange)
                    if (state.eco && capabilities.eco) LcdIndicator(AppIcons.Eco, "Eco")
                    if (state.quiet && capabilities.quiet) LcdIndicator(AppIcons.VolumeDown, "Quiet")
                    if (state.comfort && capabilities.comfort) LcdIndicator(AppIcons.SelfImprovement, "Comfort")
                    if (state.sensor && capabilities.sensor) LcdIndicator(AppIcons.Sensors, "Sensor")
                    if (state.sleep && capabilities.sleep) LcdIndicator(AppIcons.Bedtime, "Sleep")
                    if (state.offTimerHours > 0 && capabilities.offTimer) {
                        LcdIndicator(AppIcons.Timer, "Off timer", LcdOrange, text = "${state.offTimerHours}h")
                    }
                }
                if (state.onTimerHours > 0 && capabilities.onTimer) {
                    LcdIndicator(AppIcons.AlarmOn, "On timer", LcdTeal, text = "${state.onTimerHours}h")
                }
                Spacer(Modifier.weight(1f))
                sentCaption?.let {
                    Text(
                        text = it,
                        color = LcdDim,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FanMeter(fan: AcFanSpeed, active: Boolean) {
    val filled = fan.bars()
    Column(
        horizontalAlignment = Alignment.End,
        modifier = Modifier.semantics { contentDescription = "Fan ${fan.label}" },
    ) {
        Text(
            text = if (fan == AcFanSpeed.AUTO) "AUTO" else "FAN",
            color = if (active) LcdTeal else LcdGhost,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
        )
        Spacer(Modifier.height(4.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            for (i in 1..4) {
                val on = active && (fan == AcFanSpeed.AUTO || i <= filled)
                val color = when {
                    !on -> LcdGhost
                    fan == AcFanSpeed.AUTO -> LcdTeal.copy(alpha = 0.45f)
                    else -> LcdTeal
                }
                Box(
                    modifier = Modifier
                        .width(6.dp)
                        .height((6 + i * 5).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(color),
                )
            }
        }
    }
}

@Composable
private fun LcdIndicator(icon: ImageVector, description: String, tint: Color = LcdTeal, text: String? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        text?.let {
            Spacer(Modifier.width(2.dp))
            Text(it, color = tint, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PowerTempDeck(
    state: AcState,
    minTempC: Int,
    maxTempC: Int,
    halfDegree: Boolean,
    onUpdate: ((AcState) -> AcState) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HoldStepRemoteKey(
            onStep = { onUpdate { it.stepTemp(-1, minTempC, maxTempC, halfDegree) } },
            enabled = !state.power || state.tempC > minTempC || (halfDegree && state.tempHalf),
            shape = RoundedCornerShape(topStart = 36.dp, bottomStart = 36.dp, topEnd = 16.dp, bottomEnd = 16.dp),
            modifier = Modifier.weight(1f).height(72.dp),
            description = "Lower temperature",
        ) {
            Icon(AppIcons.Remove, contentDescription = null, modifier = Modifier.size(30.dp))
        }
        PowerKey(on = state.power, onClick = { onUpdate { it.withPowerToggled() } })
        HoldStepRemoteKey(
            onStep = { onUpdate { it.stepTemp(1, minTempC, maxTempC, halfDegree) } },
            enabled = !state.power || state.tempC < maxTempC,
            shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp, topEnd = 36.dp, bottomEnd = 36.dp),
            modifier = Modifier.weight(1f).height(72.dp),
            description = "Raise temperature",
        ) {
            Icon(AppIcons.Add, contentDescription = null, modifier = Modifier.size(30.dp))
        }
    }
}

@Composable
private fun HoldStepRemoteKey(
    onStep: () -> Unit,
    enabled: Boolean,
    shape: Shape,
    description: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val latestOnStep by rememberUpdatedState(onStep)
    val latestEnabled by rememberUpdatedState(enabled)
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "step_key_scale",
    )
    val top = if (pressed) colors.surfaceContainerHigh else colors.surfaceContainerHighest
    val bottom = if (pressed) colors.surfaceContainerHighest else colors.surfaceContainerHigh

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.3f
            }
            .clip(shape)
            .background(Brush.verticalGradient(listOf(top, bottom)))
            .border(1.dp, colors.outlineVariant, shape)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        if (!latestEnabled) return@detectTapGestures
                        pressed = true
                        latestOnStep()
                        val repeatJob = scope.launch {
                            delay(380L)
                            while (isActive && latestEnabled) {
                                latestOnStep()
                                delay(220L)
                            }
                        }
                        try {
                            tryAwaitRelease()
                        } finally {
                            repeatJob.cancel()
                            pressed = false
                        }
                    },
                )
            }
            .semantics {
                role = Role.Button
                contentDescription = description
                if (!enabled) disabled()
                onClick(label = description) {
                    if (latestEnabled) {
                        latestOnStep()
                        true
                    } else {
                        false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
            content()
        }
    }
}

@Composable
private fun PowerKey(on: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "power_scale",
    )
    val glow by animateColorAsState(
        targetValue = if (on) colors.primary.copy(alpha = 0.22f) else Color.Transparent,
        label = "power_glow",
    )
    Box(
        modifier = Modifier
            .size(86.dp)
            .clip(CircleShape)
            .background(glow),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(74.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(
                    if (on) {
                        Brush.verticalGradient(listOf(colors.primary, colors.primary.copy(alpha = 0.82f)))
                    } else {
                        Brush.verticalGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerHigh))
                    },
                )
                .border(1.dp, if (on) colors.primary else colors.outline, CircleShape)
                .toggleable(
                    value = on,
                    interactionSource = interaction,
                    indication = ripple(),
                    role = Role.Switch,
                    onValueChange = { onClick() },
                )
                .semantics { contentDescription = "Power" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = AppIcons.PowerSettingsNew,
                contentDescription = null,
                tint = if (on) colors.onPrimary else colors.primary,
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

@Composable
private fun ModeSelector(selected: AcMode, onSelect: (AcMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val grooveShape = RoundedCornerShape(20.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(grooveShape)
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant, grooveShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RemoteModes.forEach { mode ->
            val isSelected = mode == selected
            val bg by animateColorAsState(
                targetValue = if (isSelected) colors.primaryContainer else Color.Transparent,
                label = "mode_bg",
            )
            val fg by animateColorAsState(
                targetValue = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                label = "mode_fg",
            )
            val keyShape = RoundedCornerShape(16.dp)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .height(58.dp)
                    .clip(keyShape)
                    .background(bg)
                    .border(1.dp, if (isSelected) colors.primary else Color.Transparent, keyShape)
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = { onSelect(mode) },
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(mode.icon(), contentDescription = null, tint = fg, modifier = Modifier.size(22.dp))
                Spacer(Modifier.height(3.dp))
                Text(
                    text = mode.label,
                    color = fg,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FunctionKeypad(
    state: AcState,
    capabilities: AcCapabilities,
    onUpdate: ((AcState) -> AcState) -> Unit,
    onResend: () -> Unit,
) {
    val on = state.power
    val timerSteps = AcState.OFF_TIMER_STEPS
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        KeyRow {
            FunctionKey(
                icon = AppIcons.Air,
                label = "Fan",
                enabled = on && capabilities.fanSpeed,
                onClick = {
                    onUpdate {
                        val next = FanCycle.getOrElse(FanCycle.indexOf(it.fan) + 1) { FanCycle.first() }
                        it.copy(fan = next)
                    }
                },
            )
            FunctionKey(
                icon = AppIcons.SwapVert,
                label = "Swing V",
                enabled = on && capabilities.swingV,
                active = state.swing,
                onClick = { onUpdate { it.copy(swing = !it.swing) } },
            )
            FunctionKey(
                icon = AppIcons.SwapHoriz,
                label = "Swing H",
                enabled = on && capabilities.swingH,
                active = state.swingH,
                onClick = { onUpdate { it.copy(swingH = !it.swingH) } },
            )
            FunctionKey(
                icon = AppIcons.Bolt,
                label = "Turbo",
                enabled = on && capabilities.powerful,
                active = state.powerful,
                onClick = {
                    onUpdate {
                        if (it.powerful) it.copy(powerful = false) else it.copy(powerful = true, eco = false, quiet = false)
                    }
                },
            )
        }
        KeyRow {
            FunctionKey(
                icon = AppIcons.Eco,
                label = "Eco",
                enabled = on && capabilities.eco,
                active = state.eco,
                onClick = { onUpdate { if (it.eco) it.copy(eco = false) else it.copy(eco = true, powerful = false) } },
            )
            FunctionKey(
                icon = AppIcons.VolumeDown,
                label = "Quiet",
                enabled = on && capabilities.quiet,
                active = state.quiet,
                onClick = { onUpdate { if (it.quiet) it.copy(quiet = false) else it.copy(quiet = true, powerful = false) } },
            )
            FunctionKey(
                icon = AppIcons.SelfImprovement,
                label = "Comfort",
                enabled = on && capabilities.comfort,
                active = state.comfort,
                onClick = { onUpdate { it.copy(comfort = !it.comfort) } },
            )
            FunctionKey(
                icon = AppIcons.Sensors,
                label = "Sensor",
                enabled = on && capabilities.sensor,
                active = state.sensor,
                onClick = { onUpdate { it.copy(sensor = !it.sensor) } },
            )
        }
        KeyRow {
            FunctionKey(
                icon = AppIcons.Bedtime,
                label = "Sleep",
                enabled = on && capabilities.sleep,
                active = state.sleep,
                onClick = { onUpdate { it.copy(sleep = !it.sleep) } },
            )
            FunctionKey(
                icon = AppIcons.Lightbulb,
                label = "Light",
                enabled = on && capabilities.light,
                active = state.light,
                onClick = { onUpdate { it.copy(light = !it.light) } },
            )
            FunctionKey(
                icon = AppIcons.AlarmOn,
                label = if (state.onTimerHours > 0) "On ${state.onTimerHours}h" else "Timer on",
                enabled = capabilities.onTimer,
                active = state.onTimerHours > 0,
                onClick = {
                    onUpdate {
                        val next = timerSteps.getOrElse(timerSteps.indexOf(it.onTimerHours) + 1) { timerSteps.first() }
                        it.copy(onTimerHours = next)
                    }
                },
            )
            FunctionKey(
                icon = AppIcons.Timer,
                label = if (state.offTimerHours > 0) "Off ${state.offTimerHours}h" else "Timer off",
                enabled = on && capabilities.offTimer,
                active = state.offTimerHours > 0,
                onClick = {
                    onUpdate {
                        val next = timerSteps.getOrElse(timerSteps.indexOf(it.offTimerHours) + 1) { timerSteps.first() }
                        it.copy(offTimerHours = next)
                    }
                },
            )
        }
        RemoteKey(
            onClick = onResend,
            modifier = Modifier.fillMaxWidth().height(46.dp),
            description = "Resend",
        ) {
            WideKeyContent(icon = AppIcons.Sync, label = "Resend")
        }
    }
}

@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@Composable
private fun RowScope.FunctionKey(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    active: Boolean? = null,
) {
    RemoteKey(
        onClick = onClick,
        enabled = enabled,
        led = active,
        modifier = Modifier.weight(1f).height(58.dp),
        description = label,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

@Composable
private fun WideKeyContent(icon: ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text = label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/**
 * Raised hardware key. A non-null [led] makes it a toggle with a status LED.
 * Disabled keys stay in place, dimmed, so the layout never shifts between protocol families.
 */
@Composable
private fun RemoteKey(
    onClick: () -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    led: Boolean? = null,
    shape: Shape = RoundedCornerShape(16.dp),
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "key_scale",
    )
    val lit = led == true && enabled
    val fg by animateColorAsState(
        targetValue = if (lit) colors.primary else colors.onSurface,
        label = "key_fg",
    )
    val top = if (pressed) colors.surfaceContainerHigh else colors.surfaceContainerHighest
    val bottom = if (pressed) colors.surfaceContainerHighest else colors.surfaceContainerHigh
    val interactionModifier = if (led != null) {
        Modifier.toggleable(
            value = led,
            interactionSource = interaction,
            indication = ripple(),
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { onClick() },
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = ripple(),
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    }
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.3f
            }
            .clip(shape)
            .background(Brush.verticalGradient(listOf(top, bottom)))
            .border(1.dp, if (lit) colors.primary.copy(alpha = 0.7f) else colors.outlineVariant, shape)
            .then(interactionModifier)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides fg) {
            content()
        }
        if (led != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp)
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (lit) colors.primary else colors.outline),
            )
        }
    }
}
