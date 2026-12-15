package com.ez.flipperremote.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzRemoteGroup

@Composable
internal fun AddRemoteBottomSheet(
    canSyncFlipper: Boolean,
    canImportMiRemote: Boolean,
    pullBusy: Boolean = false,
    miImportBusy: Boolean = false,
    onDismiss: () -> Unit,
    onFindRemote: () -> Unit,
    onIdentifyRemote: () -> Unit,
    onScanNfc: () -> Unit,
    onSubGhzTemplate: () -> Unit,
    onImportFile: () -> Unit,
    onSyncFlipper: () -> Unit,
    onImportMiRemote: () -> Unit,
    onScanCodes: () -> Unit,
) {
    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Add",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp),
            )

            Surface(
                onClick = onFindRemote,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PixelCategoryBadge(category = DeviceCategory.OTHER_IR, size = 40.dp, cornerRadius = 10.dp)
                    Text(
                        text = "Find remote",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = AppIcons.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AddSecondaryTile(
                    title = "Identify",
                    drawableBadge = R.drawable.ic_cat_raygun,
                    onClick = onIdentifyRemote,
                    modifier = Modifier.weight(1f),
                )
                AddSecondaryTile(
                    title = "Scan NFC",
                    categoryBadge = DeviceCategory.NFC,
                    onClick = onScanNfc,
                    modifier = Modifier.weight(1f),
                )
                AddSecondaryTile(
                    title = "Key fob",
                    categoryBadge = DeviceCategory.FLIPPER_KEYS,
                    onClick = onSubGhzTemplate,
                    modifier = Modifier.weight(1f),
                )
            }

            Text(
                text = "Import & tools",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val rootImportBusy = pullBusy || miImportBusy
                data class SheetExtraRow(
                    val icon: ImageVector,
                    val title: String,
                    val subtitle: String,
                    val enabled: Boolean,
                    val action: () -> Unit,
                )
                val extraRows = listOf(
                    SheetExtraRow(
                        icon = AppIcons.Download,
                        title = "Import from Mi Remote",
                        subtitle = when {
                            miImportBusy -> "Importing"
                            canImportMiRemote -> "ACs, TVs & fans"
                            else -> "Not installed"
                        },
                        enabled = canImportMiRemote && !rootImportBusy,
                        action = onImportMiRemote,
                    ),
                    SheetExtraRow(
                        icon = AppIcons.Sync,
                        title = "Import from Flipper",
                        subtitle = when {
                            pullBusy -> "Importing"
                            canSyncFlipper -> "IR, NFC, Sub-GHz & RFID"
                            else -> "Not installed"
                        },
                        enabled = canSyncFlipper && !rootImportBusy,
                        action = onSyncFlipper,
                    ),
                    SheetExtraRow(
                        icon = AppIcons.FileOpen,
                        title = "Import files",
                        subtitle = ".ir, .nfc, .sub, .rfid, .ibtn",
                        enabled = true,
                        action = onImportFile,
                    ),
                    SheetExtraRow(
                        icon = AppIcons.Tune,
                        title = "Scan codes",
                        subtitle = "FanPWM12 & NEC sweep",
                        enabled = true,
                        action = onScanCodes,
                    ),
                )
                extraRows.forEachIndexed { idx, row ->
                    SheetOptionRow(
                        index = idx,
                        count = extraRows.size,
                        icon = row.icon,
                        title = row.title,
                        subtitle = row.subtitle,
                        enabled = row.enabled,
                        onClick = row.action,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AddSecondaryTile(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    categoryBadge: DeviceCategory? = null,
    @DrawableRes drawableBadge: Int? = null,
    icon: ImageVector? = null,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.heightIn(min = 82.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                categoryBadge != null -> PixelCategoryBadge(
                    category = categoryBadge,
                    size = 32.dp,
                    cornerRadius = 8.dp,
                )
                drawableBadge != null -> PixelDrawableBadge(
                    drawableRes = drawableBadge,
                    contentDescription = title,
                    size = 32.dp,
                    cornerRadius = 8.dp,
                )
                icon != null -> Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(32.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun ActionMenuBottomSheet(
    category: DeviceCategory,
    imagePath: String? = null,
    title: String,
    subtitle: String,
    count: Int,
    iconAt: (Int) -> ImageVector,
    labelAt: (Int) -> String,
    onClickAt: (Int) -> Unit,
    onDismiss: () -> Unit,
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(start = 4.dp, bottom = 10.dp),
            ) {
                ItemAvatarBadge(
                    imagePath = imagePath,
                    category = category,
                    size = 30.dp,
                    cornerRadius = 7.dp,
                )
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            for (idx in 0 until count) {
                SheetOptionRow(
                    index = idx,
                    count = count,
                    icon = iconAt(idx),
                    title = labelAt(idx),
                    isDestructive = idx == count - 1,
                    onClick = { onClickAt(idx) },
                )
            }
        }
    }
}

@Composable
internal fun ItemActionsBottomSheet(
    item: SavedItem,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onAddHomescreenShortcut: () -> Unit,
    onAssignCategory: () -> Unit,
    onAssignRoom: () -> Unit,
    onMergeSubGhz: () -> Unit,
    onSendToFlipper: () -> Unit,
    onMatchCatalogs: () -> Unit,
    onRecover: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = RemoteDisplayFormat.displayTitle(item.title, item.category)
    val actions = buildList<Triple<ImageVector, String, () -> Unit>> {
        add(Triple(AppIcons.Edit, "Edit", onEdit))
        add(Triple(AppIcons.PushPin, if (item.isPinned) "Unpin" else "Pin", onTogglePin))
        add(Triple(AppIcons.Home, "Add homescreen shortcut", onAddHomescreenShortcut))
        add(Triple(AppIcons.Room, "Room", onAssignRoom))
        if (item.kind == ItemKind.IR) {
            add(Triple(AppIcons.Category, "Type", onAssignCategory))
            add(Triple(AppIcons.TrackChanges, "Match catalog", onMatchCatalogs))
            add(Triple(AppIcons.Tune, "Missing buttons", onRecover))
        }
        if (item.kind == ItemKind.SUB_GHZ) {
            add(Triple(AppIcons.CallMerge, "Add to fob", onMergeSubGhz))
        }
        add(Triple(AppIcons.OpenInNew, "Open in Flipper", onSendToFlipper))
        add(Triple(AppIcons.Delete, "Delete", onDelete))
    }
    ActionMenuBottomSheet(
        category = item.category,
        imagePath = item.imagePath,
        title = title,
        subtitle = item.fileName,
        count = actions.size,
        iconAt = { actions[it].first },
        labelAt = { actions[it].second },
        onClickAt = { actions[it].third() },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun SubGhzGroupActionsBottomSheet(
    group: SubGhzRemoteGroup,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onCopyAsNew: () -> Unit,
    onSaveAsTemplate: () -> Unit,
    onTogglePin: () -> Unit,
    onAddHomescreenShortcut: () -> Unit,
    onAssignRoom: () -> Unit,
    onCopyMap: () -> Unit,
    onExportMap: () -> Unit,
    onUngroup: () -> Unit,
    onDelete: () -> Unit,
) {
    val actions = listOf(
        Triple(AppIcons.Edit, "Edit", onEdit),
        Triple(AppIcons.PushPin, if (group.isPinned) "Unpin" else "Pin", onTogglePin),
        Triple(AppIcons.Home, "Add homescreen shortcut", onAddHomescreenShortcut),
        Triple(AppIcons.Room, "Room", onAssignRoom),
        Triple(AppIcons.ContentCopy, "Duplicate", onCopyAsNew),
        Triple(AppIcons.BookmarkAdd, "Save template", onSaveAsTemplate),
        Triple(AppIcons.ContentCopy, "Copy map", onCopyMap),
        Triple(AppIcons.Share, "Share map", onExportMap),
        Triple(
            AppIcons.CallSplit,
            if (group.buttons.isEmpty()) "Remove template" else "Ungroup",
            onUngroup,
        ),
        Triple(
            AppIcons.Delete,
            if (group.buttons.isEmpty()) "Delete" else "Delete ${group.buttons.size} keys",
            onDelete,
        ),
    )
    ActionMenuBottomSheet(
        category = group.category,
        imagePath = group.imagePath,
        title = RemoteDisplayFormat.displayTitle(group.displayName, group.category),
        subtitle = group.summary,
        count = actions.size,
        iconAt = { actions[it].first },
        labelAt = { actions[it].second },
        onClickAt = { actions[it].third() },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun SheetOptionRow(
    index: Int,
    count: Int,
    title: String,
    subtitle: String? = null,
    categoryBadge: DeviceCategory? = null,
    icon: ImageVector? = null,
    isDestructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.45f
    SegmentedRowSurface(
        index = index,
        count = count,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        onClick = if (enabled) onClick else null,
    ) {
        when {
            categoryBadge != null -> PixelCategoryBadge(category = categoryBadge, size = 30.dp, cornerRadius = 7.dp)
            icon != null -> Icon(
                imageVector = icon,
                contentDescription = null,
                tint = (if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    .copy(alpha = contentAlpha),
                modifier = Modifier.size(22.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = (if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    .copy(alpha = contentAlpha),
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                )
            }
        }
    }
}

@Composable
internal fun CategoryAssignDialog(
    item: SavedItem,
    onDismiss: () -> Unit,
    onSelectCategory: (DeviceCategory?) -> Unit,
) {
    val categories = remember(item.kind) {
        if (item.kind == ItemKind.IR) {
            listOf(
                DeviceCategory.TV,
                DeviceCategory.AC,
                DeviceCategory.FAN,
                DeviceCategory.AUDIO,
                DeviceCategory.LIGHT,
                DeviceCategory.OTHER_IR,
            )
        } else {
            DeviceCategory.entries
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Type") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                categories.forEachIndexed { idx, cat ->
                    val selected = item.category == cat
                    SegmentedRowSurface(
                        index = idx,
                        count = categories.size,
                        containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        onClick = { onSelectCategory(cat) },
                    ) {
                        PixelCategoryBadge(category = cat, size = 26.dp, cornerRadius = 6.dp)
                        Text(
                            text = cat.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(
                                imageVector = AppIcons.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = { TextButton(onClick = { onSelectCategory(null) }) { Text("Auto") } },
    )
}

@Composable
internal fun RoomAssignDialog(
    initialRoom: String?,
    presetCount: Int,
    presetAt: (Int) -> String,
    onDismiss: () -> Unit,
    onSelectRoom: (String?) -> Unit,
) {
    var room by remember(initialRoom) { mutableStateOf(initialRoom.orEmpty()) }
    val presets = remember(presetCount, presetAt) { List(presetCount) { presetAt(it) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Room") },
        text = {
            RoomSelectorField(
                value = room,
                onValueChange = { room = it },
                presetRooms = presets,
            )
        },
        confirmButton = {
            Button(onClick = { onSelectRoom(room.trim().ifEmpty { null }) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun RenameSubGhzGroupDialog(
    initialName: String,
    title: String = "Rename",
    fieldLabel: String = "Name",
    confirmLabel: String = "Save",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var input by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(fieldLabel) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    val clean = input.trim()
                    if (clean.isNotEmpty()) onConfirm(clean)
                },
                enabled = input.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun MergeSubGhzDialog(
    item: SavedItem,
    groupCount: Int,
    groupAt: (Int) -> SubGhzRemoteGroup,
    onDismiss: () -> Unit,
    onMergeExisting: (SubGhzRemoteGroup) -> Unit,
    onCreateGroup: (String) -> Unit,
) {
    var newGroupName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Merge ${RemoteDisplayFormat.displayTitle(item.title, item.category)}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (groupCount > 0) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (idx in 0 until groupCount) {
                            val grp = groupAt(idx)
                            SegmentedRowSurface(
                                index = idx,
                                count = groupCount,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                onClick = { onMergeExisting(grp) },
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(grp.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        grp.summary,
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
                OutlinedTextField(
                    value = newGroupName,
                    onValueChange = { newGroupName = it },
                    label = { Text("New fob") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val clean = newGroupName.trim()
                    if (clean.isNotEmpty()) onCreateGroup(clean)
                },
                enabled = newGroupName.isNotBlank(),
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
