package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.subghz.SubGhzRemoteGroup

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PinnedEntryTile(
    entry: RemoteListEntry,
    nfcState: PhoneNfcState,
    hasPhoneIr: Boolean,
    isFlipperInstalled: Boolean = true,
    onOpenSingle: (SavedItem) -> Unit,
    onQuickActionSingle: (SavedItem) -> Unit,
    onLongClickSingle: (SavedItem) -> Unit,
    onTogglePinSingle: (SavedItem) -> Unit,
    onOpenGroup: (SubGhzRemoteGroup) -> Unit,
    onLongClickGroup: (SubGhzRemoteGroup) -> Unit,
    onTogglePinGroup: (SubGhzRemoteGroup) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(20.dp)

    when (entry) {
        is RemoteListEntry.Single -> {
            val item = entry.item
            val title = remember(item.title, item.category) {
                RemoteDisplayFormat.displayTitle(item.title, item.category)
            }
            val isActiveHce = nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == item.id
            val isActiveRootUid = nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == item.id
            val meta = remember(item, isActiveHce, isActiveRootUid, title) {
                RemoteDisplayFormat.buildItemMeta(item, isActiveHce, isActiveRootUid, title)
            }
            val borderColor = when {
                isActiveHce -> MaterialTheme.colorScheme.secondary
                isActiveRootUid -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.outlineVariant
            }
            val containerColor = if (isActiveHce) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            }

            Surface(
                shape = shape,
                color = containerColor,
                border = BorderStroke(if (isActiveHce || isActiveRootUid) 1.5.dp else 1.dp, borderColor),
                modifier = modifier
                    .heightIn(min = 94.dp)
                    .clip(shape)
                    .semantics {
                        customActions = listOf(
                            CustomAccessibilityAction("Unpin") { onTogglePinSingle(item); true },
                            CustomAccessibilityAction("More actions") { onLongClickSingle(item); true },
                        )
                    }
                    .combinedClickable(
                        onClick = { onOpenSingle(item) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongClickSingle(item)
                        },
                    ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ItemAvatarBadge(
                            imagePath = item.imagePath,
                            category = item.category,
                            size = 32.dp,
                            cornerRadius = 8.dp,
                        )
                        DeviceQuickActionSlot(
                            item = item,
                            displayTitle = title,
                            isActiveHce = isActiveHce,
                            isActiveRootUid = isActiveRootUid,
                            hasPhoneIr = hasPhoneIr,
                            isFlipperInstalled = isFlipperInstalled,
                            buttonSize = 38.dp,
                            onQuickAction = { onQuickActionSingle(item) },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!meta.isEmpty) {
                        Spacer(Modifier.height(2.dp))
                        MetaLineView(meta = meta)
                    }
                    val noteLine = item.note?.trim()?.takeIf { it.isNotEmpty() }
                    if (noteLine != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = noteLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        is RemoteListEntry.SubGhzGroup -> {
            val group = entry.group
            val title = remember(group.displayName, group.category) {
                RemoteDisplayFormat.displayTitle(group.displayName, group.category)
            }
            val totalSlots = group.templateSlots.size.coerceAtLeast(group.buttons.size).coerceAtLeast(4)
            Surface(
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = modifier
                    .heightIn(min = 94.dp)
                    .clip(shape)
                    .semantics {
                        customActions = listOf(
                            CustomAccessibilityAction("Unpin") { onTogglePinGroup(group); true },
                            CustomAccessibilityAction("More actions") { onLongClickGroup(group); true },
                        )
                    }
                    .combinedClickable(
                        onClick = { onOpenGroup(group) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongClickGroup(group)
                        },
                    ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ItemAvatarBadge(
                            imagePath = group.imagePath,
                            category = group.category,
                            size = 32.dp,
                            cornerRadius = 8.dp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    if (totalSlots <= 6) {
                        SubGhzSlotPips(filledCount = group.buttons.size, totalCount = totalSlots)
                    } else {
                        Text(
                            text = "${group.buttons.size}/$totalSlots",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val noteLine = group.note?.trim()?.takeIf { it.isNotEmpty() }
                    if (noteLine != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = noteLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
internal fun SegmentedRemoteRow(
    item: SavedItem,
    index: Int,
    count: Int,
    isActiveHce: Boolean,
    isActiveRootUid: Boolean,
    hasPhoneIr: Boolean,
    isFlipperInstalled: Boolean = true,
    onOpen: () -> Unit,
    onQuickAction: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePin: () -> Unit,
    onAssignRoom: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = remember(item.title, item.category) {
        RemoteDisplayFormat.displayTitle(item.title, item.category)
    }
    val meta = remember(item, isActiveHce, isActiveRootUid, title) {
        RemoteDisplayFormat.buildItemMeta(item, isActiveHce, isActiveRootUid, title)
    }
    val border = when {
        isActiveHce -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.secondary)
        isActiveRootUid -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        else -> null
    }
    val container = when {
        isActiveHce -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
        isActiveRootUid -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    SegmentedRowSurface(
        index = index,
        count = count,
        containerColor = container,
        border = border,
        onClick = onOpen,
        onLongClick = onLongClick,
        accessibilityActions = listOf(
            CustomAccessibilityAction(if (item.isPinned) "Unpin" else "Pin") { onTogglePin(); true },
            CustomAccessibilityAction("Assign room") { onAssignRoom(); true },
            CustomAccessibilityAction("More actions") { onLongClick(); true },
            CustomAccessibilityAction("Delete") { onDelete(); true },
        ),
        modifier = Modifier.heightIn(min = 64.dp),
    ) {
        ItemAvatarBadge(
            imagePath = item.imagePath,
            category = item.category,
            size = 32.dp,
            cornerRadius = 8.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!meta.isEmpty) {
                MetaLineView(meta = meta)
            }
            val noteLine = item.note?.trim()?.takeIf { it.isNotEmpty() }
            if (noteLine != null) {
                Text(
                    text = noteLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            DeviceQuickActionSlot(
                item = item,
                displayTitle = title,
                isActiveHce = isActiveHce,
                isActiveRootUid = isActiveRootUid,
                hasPhoneIr = hasPhoneIr,
                isFlipperInstalled = isFlipperInstalled,
                buttonSize = 38.dp,
                onQuickAction = onQuickAction,
            )
            IconButton(
                onClick = onLongClick,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = AppIcons.MoreVert,
                    contentDescription = "Manage $title",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun SegmentedSubGhzGroupRow(
    group: SubGhzRemoteGroup,
    index: Int,
    count: Int,
    onOpen: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = remember(group.displayName, group.category) {
        RemoteDisplayFormat.displayTitle(group.displayName, group.category)
    }
    val totalSlots = group.templateSlots.size.coerceAtLeast(group.buttons.size).coerceAtLeast(4)
    val isEmptyShell = group.buttons.isEmpty()

    SegmentedRowSurface(
        index = index,
        count = count,
        containerColor = if (isEmptyShell) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (isEmptyShell) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
        onClick = onOpen,
        onLongClick = onLongClick,
        accessibilityActions = listOf(
            CustomAccessibilityAction(if (group.isPinned) "Unpin" else "Pin") { onTogglePin(); true },
            CustomAccessibilityAction("More actions") { onLongClick(); true },
            CustomAccessibilityAction("Delete") { onDelete(); true },
        ),
        modifier = Modifier.heightIn(min = 64.dp),
    ) {
        ItemAvatarBadge(
            imagePath = group.imagePath,
            category = group.category,
            size = 32.dp,
            cornerRadius = 8.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (totalSlots <= 6) {
                    SubGhzSlotPips(filledCount = group.buttons.size, totalCount = totalSlots)
                    group.room?.let { room ->
                        Text(
                            text = "· $room",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    val suffix = buildString {
                        append("${group.buttons.size}/$totalSlots")
                        group.room?.let { append(" · ").append(it) }
                    }
                    Text(
                        text = suffix,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val noteLine = group.note?.trim()?.takeIf { it.isNotEmpty() }
            if (noteLine != null) {
                Text(
                    text = noteLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(
            onClick = onLongClick,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = AppIcons.MoreVert,
                contentDescription = "Manage $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
internal fun DeviceQuickActionSlot(
    item: SavedItem,
    displayTitle: String,
    isActiveHce: Boolean,
    isActiveRootUid: Boolean,
    hasPhoneIr: Boolean,
    isFlipperInstalled: Boolean = true,
    buttonSize: Dp,
    onQuickAction: () -> Unit,
) {
    when (item.kind) {
        ItemKind.IR -> {
            if (hasPhoneIr && (item.hasPowerSignal || item.acFamily != null)) {
                TransientQuickActionButton(
                    icon = AppIcons.PowerSettingsNew,
                    contentDescription = "Power $displayTitle",
                    size = buttonSize,
                    onClick = onQuickAction,
                )
            } else if (!hasPhoneIr && isFlipperInstalled) {
                TransientQuickActionButton(
                    icon = AppIcons.OpenInNew,
                    contentDescription = "Open in Flipper",
                    flashOnTap = false,
                    size = buttonSize,
                    onClick = onQuickAction,
                )
            }
        }

        ItemKind.NFC -> {
            val active = isActiveHce || isActiveRootUid
            TransientQuickActionButton(
                icon = if (active) AppIcons.Stop else AppIcons.Nfc,
                contentDescription = if (active) "Stop broadcast" else "Broadcast",
                isActiveTeal = isActiveHce,
                isActiveOrange = isActiveRootUid,
                flashOnTap = false,
                size = buttonSize,
                onClick = onQuickAction,
            )
        }

        ItemKind.SUB_GHZ, ItemKind.RFID, ItemKind.I_BUTTON -> {
            TransientQuickActionButton(
                icon = AppIcons.OpenInNew,
                contentDescription = "Open in Flipper",
                flashOnTap = false,
                size = buttonSize,
                onClick = onQuickAction,
            )
        }
    }
}

@Composable
internal fun MetaLineView(meta: RemoteMetaLine) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val prefixText = meta.prefixParts.joinToString(" · ")
        if (prefixText.isNotEmpty()) {
            Text(
                text = prefixText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (meta.liveLabel != null) {
            if (prefixText.isNotEmpty()) {
                Text("·", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (meta.liveIsOrange || meta.liveIsTeal) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (meta.liveIsTeal) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        ),
                )
            }
            Text(
                text = meta.liveLabel,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (meta.liveIsOrange || meta.liveIsTeal) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    meta.liveIsTeal -> MaterialTheme.colorScheme.secondary
                    meta.liveIsOrange -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val suffixText = meta.suffixParts.joinToString(" · ")
        if (suffixText.isNotEmpty()) {
            if (prefixText.isNotEmpty() || meta.liveLabel != null) {
                Text("·", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                text = suffixText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun HomeCatalogSuggestionStrip(
    suggestion: HomeCatalogSuggestion,
    onSelectEntry: (IrdbRemoteEntry) -> Unit,
    onViewAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Catalog",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = RemoteDisplayFormat.formatCount(suggestion.totalMatchedCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                TextButton(
                    onClick = onViewAll,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Text(
                        text = "View all",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        AppIcons.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            suggestion.items.forEach { item ->
                val entry = item.entry
                val isStateful = entry.isStatefulAcPreset
                Surface(
                    onClick = { onSelectEntry(entry) },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        1.dp,
                        if (isStateful) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PixelCategoryBadge(category = entry.deviceCategory, size = 30.dp, cornerRadius = 7.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isStateful) entry.brand else "${entry.brand} · ${entry.model}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (isStateful) {
                                    "Thermostat · Offline"
                                } else {
                                    buildString {
                                        append(entry.category)
                                        append(" · ${entry.totalButtonCount} keys")
                                        if (item.mirrorCount > 1) append(" · ${item.mirrorCount} copies")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isStateful) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ) {
                                Text(
                                    text = "Test",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            Icon(
                                AppIcons.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
