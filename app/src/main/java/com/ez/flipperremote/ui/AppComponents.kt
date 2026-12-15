package com.ez.flipperremote.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun AppTopBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    navIcon: ImageVector = AppIcons.ArrowBack,
    navDescription: String = "Back",
    zeroInsets: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth().then(if (zeroInsets) Modifier else Modifier.statusBarsPadding()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(navIcon, contentDescription = navDescription)
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
    }
}

@Composable
internal fun appTonalButtonColors(): ButtonColors = ButtonDefaults.filledTonalButtonColors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor = MaterialTheme.colorScheme.onSurface,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f),
    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
)

@Composable
internal fun ItemDetailTopBar(
    title: String,
    subtitle: String?,
    isPinned: Boolean,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
) {
    AppTopBar(
        title = title,
        subtitle = subtitle,
        onBack = onBack,
        actions = {
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = AppIcons.Edit,
                    contentDescription = "Edit",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onTogglePin) {
                Icon(
                    imageVector = AppIcons.PushPin,
                    contentDescription = if (isPinned) "Unpin" else "Pin",
                    tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
fun AppBottomSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var dragY by remember { mutableFloatStateOf(0f) }
    var visible by remember { mutableStateOf(false) }
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val dismissThresholdPx = with(LocalDensity.current) { 80.dp.toPx() }
    LaunchedEffect(Unit) { visible = true }
    Dialog(
        onDismissRequest = { currentOnDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { currentOnDismiss() },
                )
                .statusBarsPadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = slideInVertically(tween(180)) { it / 2 } + fadeIn(tween(140)),
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset { IntOffset(0, dragY.roundToInt().coerceAtLeast(0)) }
                        .pointerInput(Unit) { detectTapGestures {} }
                        .pointerInput(dismissThresholdPx) {
                            try {
                                detectVerticalDragGestures(
                                    onDragEnd = {
                                        if (dragY > dismissThresholdPx) currentOnDismiss() else dragY = 0f
                                    },
                                    onDragCancel = { dragY = 0f },
                                ) { _, dragAmount ->
                                    dragY = (dragY + dragAmount).coerceAtLeast(0f)
                                }
                            } finally {
                                dragY = 0f
                            }
                        },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(vertical = 12.dp)
                                .width(32.dp)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                        )
                        Column(modifier = Modifier.fillMaxWidth(), content = content)
                    }
                }
            }
        }
    }
}

@Composable
fun AppLinearProgress(
    modifier: Modifier = Modifier,
    progress: Float? = null,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    if (progress != null) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(trackColor),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(4.dp)
                    .background(color),
            )
        }
    } else {
        val transition = rememberInfiniteTransition(label = "lin_prog")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
            label = "lin_phase",
        )
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(trackColor),
        ) {
            val segW = size.width * 0.35f
            val left = (size.width + segW) * phase - segW
            drawRect(
                color = color,
                topLeft = androidx.compose.ui.geometry.Offset(left.coerceAtLeast(0f), 0f),
                size = androidx.compose.ui.geometry.Size(
                    (left + segW).coerceAtMost(size.width) - left.coerceAtLeast(0f),
                    size.height,
                ),
            )
        }
    }
}

@Composable
fun AppSpinner(
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 2.dp,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val transition = rememberInfiniteTransition(label = "spin")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "spin_deg",
    )
    Canvas(modifier = modifier) {
        drawArc(
            color = color,
            startAngle = angle,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round),
        )
    }
}

@Composable
fun AppChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    trailingIcon: ImageVector? = null,
    trailingContentDescription: String? = null,
    onTrailingClick: (() -> Unit)? = null,
) {
    val isSelected = selected == true
    val container = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
    val content = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val border = if (isSelected) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        color = if (enabled) container else container.copy(alpha = 0.5f),
        contentColor = if (enabled) content else content.copy(alpha = 0.38f),
        border = border,
        modifier = modifier
            .heightIn(min = 32.dp)
            .semantics {
                if (selected != null) {
                    this.selected = selected
                    role = Role.Checkbox
                } else {
                    role = Role.Button
                }
            },
    ) {
        Row(
            modifier = Modifier.padding(
                start = if (leadingIcon != null) 8.dp else 12.dp,
                end = if (trailingIcon != null) 4.dp else 12.dp,
                top = 4.dp,
                bottom = 4.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trailingIcon != null) {
                if (onTrailingClick != null) {
                    Box(
                        modifier = Modifier
                            .sizeIn(minWidth = 32.dp, minHeight = 32.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onTrailingClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(trailingIcon, contentDescription = trailingContentDescription, modifier = Modifier.size(16.dp))
                    }
                } else {
                    Icon(trailingIcon, contentDescription = trailingContentDescription, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
fun AppDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

@Composable
fun AppSegmentedBar(
    count: Int,
    selectedIndex: Int,
    labelFor: (Int) -> String,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth().height(40.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(3.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (idx in 0 until count) {
                val selected = idx == selectedIndex
                Surface(
                    shape = CircleShape,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                    border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(CircleShape)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(idx) }),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = labelFor(idx),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AppStepSlider(
    value: Int,
    maxValue: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeMax = maxValue.coerceAtLeast(1)
    val fraction = value.coerceIn(0, safeMax).toFloat() / safeMax.toFloat()
    var widthPx by remember { mutableFloatStateOf(1f) }
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val thumbSizePx = with(density) { 20.dp.toPx() }
    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    fun updateFromX(x: Float) {
        val usable = (widthPx - thumbSizePx).coerceAtLeast(1f)
        val rawF = ((x - thumbSizePx * 0.5f) / usable).coerceIn(0f, 1f)
        val f = if (isRtl) 1f - rawF else rawF
        val newStep = (f * safeMax).roundToInt().coerceIn(0, safeMax)
        if (newStep != currentValue) {
            currentOnValueChange(newStep)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .progressSemantics(
                value = value.coerceIn(0, safeMax).toFloat(),
                valueRange = 0f..safeMax.toFloat(),
                steps = (safeMax - 1).coerceAtLeast(0),
            )
            .semantics {
                setProgress { target ->
                    val coerced = target.roundToInt().coerceIn(0, safeMax)
                    if (coerced != currentValue) currentOnValueChange(coerced)
                    true
                }
            }
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(safeMax, isRtl) {
                coroutineScope {
                    launch {
                        detectTapGestures { offset -> updateFromX(offset.x) }
                    }
                    launch {
                        detectHorizontalDragGestures(
                            onDragStart = { offset -> updateFromX(offset.x) },
                        ) { change, _ ->
                            change.consume()
                            updateFromX(change.position.x)
                        }
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest))
        Box(modifier = Modifier.fillMaxWidth(fraction.coerceAtLeast(0.001f)).height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        val offsetX = ((widthPx - thumbSizePx).coerceAtLeast(0f) * fraction).roundToInt()
        Box(modifier = Modifier.offset { IntOffset(offsetX, 0) }.size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
    }
}

@Composable
fun IconLabelContent(
    icon: ImageVector,
    label: String,
    iconSize: Dp = 16.dp,
    gap: Dp = 6.dp,
) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(iconSize))
    Spacer(Modifier.width(gap))
    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initialValue: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    supportingText: String? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    validator: ((String) -> String?)? = null,
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }
    var errorMessage by remember(initialValue) { mutableStateOf<String?>(null) }
    val liveError = if (text.isNotBlank()) validator?.invoke(text.trim()) else null
    val displayError = errorMessage ?: liveError
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (supportingText != null) {
                    Text(supportingText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        errorMessage = null
                    },
                    label = { Text(label) },
                    isError = displayError != null,
                    supportingText = displayError?.let { err -> { Text(err) } },
                    keyboardOptions = keyboardOptions,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val clean = text.trim()
                    val validationError = validator?.invoke(clean)
                    if (validationError != null) {
                        errorMessage = validationError
                    } else if (clean.isNotEmpty()) {
                        onConfirm(clean)
                    }
                },
                enabled = text.isNotBlank() && liveError == null,
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun ItemPickerDialog(
    title: String,
    count: Int,
    keyAt: (Int) -> Any,
    titleAt: (Int) -> String,
    subtitleAt: (Int) -> String,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
    emptyText: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (count == 0 && emptyText != null) {
                Text(emptyText, style = MaterialTheme.typography.bodySmall)
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(count, key = { keyAt(it) }) { idx ->
                        Surface(
                            onClick = { onSelect(idx) },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(titleAt(idx), style = MaterialTheme.typography.titleSmall)
                                Text(subtitleAt(idx), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
internal fun RoomSelectorField(
    value: String,
    onValueChange: (String) -> Unit,
    presetRooms: List<String>,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text("Room") },
            placeholder = { Text("None") },
            singleLine = true,
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (value.isNotEmpty()) {
                        IconButton(onClick = { onValueChange("") }, modifier = Modifier.size(36.dp)) {
                            Icon(AppIcons.Close, contentDescription = "Clear room", modifier = Modifier.size(18.dp))
                        }
                    }
                    IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(36.dp)) {
                        Icon(AppIcons.KeyboardArrowDown, contentDescription = "Choose room", modifier = Modifier.size(20.dp))
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("None") },
                onClick = {
                    menuExpanded = false
                    onValueChange("")
                },
            )
            presetRooms.forEach { room ->
                DropdownMenuItem(
                    text = { Text(room) },
                    onClick = {
                        menuExpanded = false
                        onValueChange(room)
                    },
                )
            }
        }
    }
}

@Composable
internal fun SegmentedOptionPicker(
    title: String,
    count: Int,
    selectedIndex: Int,
    labelFor: (Int) -> String,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AppSegmentedBar(count = count, selectedIndex = selectedIndex, labelFor = labelFor, onSelect = onSelect)
    }
}
