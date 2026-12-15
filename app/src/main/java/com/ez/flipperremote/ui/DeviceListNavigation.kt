package com.ez.flipperremote.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ez.flipperremote.model.DeviceCategory
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun DeviceEdgeDock(
    isTop: Boolean,
    showSearch: Boolean,
    showNav: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAdd: () -> Unit,
    navMode: DeviceListNavMode,
    listState: LazyListState,
    anchors: List<ScrollSectionAnchor>,
    pinnedSelectionIndex: Int?,
    onSelectSlot: (Int) -> Unit,
    leftInsetPx: Float,
    onScrubHint: (Pair<String, Float>?) -> Unit,
    modifier: Modifier = Modifier,
    bottomAnchored: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (!isTop) {
                AppDivider()
            }
            if (!isTop && showNav) {
                HorizontalSectionBar(
                    mode = navMode,
                    listState = listState,
                    anchors = anchors,
                    bottomAnchored = bottomAnchored,
                    pinnedSelectionIndex = pinnedSelectionIndex,
                    onSelectSlot = onSelectSlot,
                    leftInsetPx = leftInsetPx,
                    onScrubHint = onScrubHint,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = 8.dp,
                            bottom = if (showSearch) 0.dp else 10.dp,
                        ),
                )
            }
            if (showSearch) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = if (!isTop && showNav) 8.dp else 10.dp,
                            bottom = if (isTop && showNav) 8.dp else 10.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = onOpenSettings,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(AppIcons.Settings, contentDescription = "Settings")
                        }
                    }
                    DockedSearchPill(
                        query = query,
                        onQueryChange = onQueryChange,
                        placeholder = "Search",
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = onOpenAdd,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = AppIcons.Add,
                                contentDescription = "Add",
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
            }
            if (isTop && showNav) {
                HorizontalSectionBar(
                    mode = navMode,
                    listState = listState,
                    anchors = anchors,
                    bottomAnchored = bottomAnchored,
                    pinnedSelectionIndex = pinnedSelectionIndex,
                    onSelectSlot = onSelectSlot,
                    leftInsetPx = leftInsetPx,
                    onScrubHint = onScrubHint,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = if (showSearch) 0.dp else 8.dp,
                            bottom = 8.dp,
                        ),
                )
            }
            if (isTop) {
                AppDivider()
            }
        }
    }
}

internal fun ScrollSectionAnchor.railIcon(): ImageVector = when {
    isPinned -> AppIcons.PushPin
    category == DeviceCategory.TV -> AppIcons.Tv
    category == DeviceCategory.AC -> AppIcons.AcUnit
    category == DeviceCategory.FAN -> AppIcons.Air
    category == DeviceCategory.AUDIO -> AppIcons.Speaker
    category == DeviceCategory.LIGHT -> AppIcons.Lightbulb
    category == DeviceCategory.OTHER_IR -> AppIcons.SettingsRemote
    category == DeviceCategory.NFC -> AppIcons.Nfc
    category == DeviceCategory.FLIPPER_KEYS -> AppIcons.Key
    else -> AppIcons.SettingsRemote
}

@Composable
internal fun HorizontalSectionBar(
    mode: DeviceListNavMode,
    listState: LazyListState,
    anchors: List<ScrollSectionAnchor>,
    pinnedSelectionIndex: Int?,
    onSelectSlot: (Int) -> Unit,
    leftInsetPx: Float,
    onScrubHint: (Pair<String, Float>?) -> Unit,
    modifier: Modifier = Modifier,
    bottomAnchored: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentOnSelectSlot by rememberUpdatedState(onSelectSlot)
    val currentOnScrubHint by rememberUpdatedState(onScrubHint)

    val barHeightDp = if (mode == DeviceListNavMode.AZ_INDEX) 34.dp else 38.dp
    val hPadPx = with(density) { 6.dp.toPx() }
    var barWidthPx by remember { mutableIntStateOf(0) }
    var isDragging by remember { mutableStateOf(false) }

    val activeSlotIdx by remember(listState, anchors, pinnedSelectionIndex) {
        derivedStateOf {
            SectionScrollMath.activeSlotIndex(
                anchors = anchors,
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                canScrollForward = listState.canScrollForward,
                pinnedSelectionIndex = pinnedSelectionIndex,
            )
        }
    }

    LaunchedEffect(isDragging) {
        if (!isDragging) {
            delay(350L)
            currentOnScrubHint(null)
        }
    }

    DisposableEffect(mode) {
        onDispose { currentOnScrubHint(null) }
    }

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .height(barHeightDp)
            .onSizeChanged { barWidthPx = it.width }
            .pointerInput(anchors, mode, bottomAnchored, isRtl) {
                var lastSlot = -1

                fun selectAtX(xPx: Float, forceHaptic: Boolean) {
                    val contentWidth = (barWidthPx - hPadPx * 2f).coerceAtLeast(1f)
                    val rawOffset = xPx - hPadPx
                    val effectiveOffset = if (isRtl) contentWidth - rawOffset else rawOffset
                    val slot = SectionScrollMath.slotIndexForOffset(effectiveOffset, contentWidth, anchors.size)
                    currentOnSelectSlot(slot)
                    val anchor = anchors[slot]
                    val slotCenterX = leftInsetPx + hPadPx + (slot + 0.5f) * (contentWidth / anchors.size)
                    currentOnScrubHint(anchor.label to slotCenterX)
                    if (forceHaptic || slot != lastSlot) {
                        lastSlot = slot
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch { listState.scrollToItem(anchor.startIndex) }
                    }
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    isDragging = true
                    lastSlot = -1
                    selectAtX(down.position.x, forceHaptic = true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            selectAtX(change.position.x, forceHaptic = false)
                        }
                    } finally {
                        isDragging = false
                    }
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            anchors.forEachIndexed { idx, anchor ->
                val selected = idx == activeSlotIdx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (mode == DeviceListNavMode.AZ_INDEX) {
                        Text(
                            text = anchor.railKey,
                            fontSize = if (anchors.size > 14) 10.sp else 11.sp,
                            lineHeight = 12.sp,
                            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0f)
                                    },
                                )
                                .then(
                                    if (selected) {
                                        Modifier.border(1.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                    } else {
                                        Modifier
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = anchor.railIcon(),
                                contentDescription = anchor.label,
                                tint = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SectionHintPill(
    visible: Boolean,
    label: String,
    onWidthMeasured: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(90)) + scaleIn(tween(110), initialScale = 0.9f),
        exit = fadeOut(tween(180)),
        modifier = modifier,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shadowElevation = 6.dp,
            modifier = Modifier.onSizeChanged { onWidthMeasured(it.width) },
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
internal fun SectionJumpBottomSheet(
    anchors: List<ScrollSectionAnchor>,
    activeAnchor: ScrollSectionAnchor?,
    onDismiss: () -> Unit,
    onSelect: (ScrollSectionAnchor) -> Unit,
) {
    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Jump to",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp, bottom = 10.dp),
            )
            anchors.forEachIndexed { idx, anchor ->
                val selected = activeAnchor?.startIndex == anchor.startIndex
                SegmentedRowSurface(
                    index = idx,
                    count = anchors.size,
                    containerColor = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    onClick = { onSelect(anchor) },
                ) {
                    if (anchor.category != null) {
                        PixelCategoryBadge(category = anchor.category, size = 28.dp, cornerRadius = 7.dp)
                    } else {
                        Icon(
                            imageVector = anchor.railIcon(),
                            contentDescription = null,
                            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Text(
                        text = anchor.label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${anchor.itemCount}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun DockedSearchPill(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val interactionSource = remember { MutableInteractionSource() }

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .height(48.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
            ) {
                focusRequester.requestFocus()
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = AppIcons.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Close,
                        contentDescription = "Clear search",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
