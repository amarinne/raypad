package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzButtonRole
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteButton
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.subghz.SubGhzTemplateSlot

private sealed interface PadGridEntry {
    data class Filled(val button: SubGhzRemoteButton) : PadGridEntry
    data class EmptySlot(val slot: SubGhzTemplateSlot) : PadGridEntry
}

@Composable
fun SubGhzRemoteDetailScreen(
    group: SubGhzRemoteGroup,
    standaloneSubItems: List<SavedItem>,
    allSubItems: List<SavedItem>,
    presetRooms: List<String>,
    canPullFromFlipper: Boolean,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onSaveEdit: (name: String, room: String?, note: String?, imageChange: PendingImageChange) -> Unit,
    onDeleteGroup: () -> Unit,
    onSendButton: (SavedItem) -> Unit,
    onRenameButton: (SavedItem, String) -> Unit,
    onMergeKeyIntoGroup: (SavedItem) -> Unit,
    onAssignKeyToSlot: (SavedItem, String) -> Unit,
    onImportKeyForSlot: (String) -> Unit,
    onPullFromFlipper: () -> Unit,
    onRemoveKeyFromGroup: (SavedItem) -> Unit,
    onDeleteButton: (SavedItem) -> Unit,
    onCopySubRemMap: () -> Unit,
    onExportSubRemMap: () -> Unit,
    onCopyAsNewRemote: () -> Unit,
    onSaveAsTemplate: (String) -> Unit,
    onAddHomescreenShortcut: () -> Unit = {},
) {
    val displayTitle = remember(group.displayName, group.category) {
        RemoteDisplayFormat.displayTitle(group.displayName, group.category)
    }
    var manageMode by remember { mutableStateOf(false) }
    var showEditGroupSheet by remember { mutableStateOf(false) }
    var showFullImage by remember { mutableStateOf(false) }
    var showSaveTemplateDialog by remember { mutableStateOf(false) }
    var renameButtonTarget by remember { mutableStateOf<SubGhzRemoteButton?>(null) }
    var showMergePicker by remember { mutableStateOf(false) }
    var showDeleteGroupConfirm by remember { mutableStateOf(false) }
    var assignSlotTarget by remember { mutableStateOf<SubGhzTemplateSlot?>(null) }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            SubGhzDetailTopBar(
                group = group,
                manageMode = manageMode,
                hasStandaloneKeys = standaloneSubItems.isNotEmpty(),
                onBack = onBack,
                onTogglePin = onTogglePin,
                onToggleManage = { manageMode = !manageMode },
                onEditGroup = { showEditGroupSheet = true },
                onAddHomescreenShortcut = onAddHomescreenShortcut,
                onCopyAsNewRemote = onCopyAsNewRemote,
                onSaveAsTemplate = { showSaveTemplateDialog = true },
                onShowMergePicker = { showMergePicker = true },
                onCopySubRemMap = onCopySubRemMap,
                onExportSubRemMap = onExportSubRemMap,
                onDeleteGroup = { showDeleteGroupConfirm = true },
            )
        },
    ) { padding ->
        if (manageMode) {
            SubGhzManageKeysList(
                group = group,
                modifier = Modifier.fillMaxSize().padding(padding),
                onAssignSlot = { assignSlotTarget = it },
                onRenameButton = { renameButtonTarget = it },
                onRemoveKey = onRemoveKeyFromGroup,
                onDeleteButton = onDeleteButton,
            )
        } else {
            SubGhzPadContent(
                group = group,
                displayTitle = displayTitle,
                modifier = Modifier.fillMaxSize().padding(padding),
                onSendButton = onSendButton,
                onAssignSlot = { assignSlotTarget = it },
                onTapImage = { showFullImage = true },
                onEditGroup = { showEditGroupSheet = true },
            )
        }
    }

    assignSlotTarget?.let { slot ->
        val memberIdSet = remember(group.memberIds) { group.memberIds.toSet() }
        val candidates = remember(standaloneSubItems, allSubItems, memberIdSet) {
            val primary = standaloneSubItems.filterNot { it.id in memberIdSet }
            if (primary.isNotEmpty()) primary else allSubItems.filterNot { it.id in memberIdSet }
        }
        SubGhzAssignSlotDialog(
            group = group,
            slot = slot,
            candidateCount = candidates.size,
            candidateAt = { candidates[it] },
            canPullFromFlipper = canPullFromFlipper,
            onDismiss = { assignSlotTarget = null },
            onImportKeyForSlot = {
                assignSlotTarget = null
                onImportKeyForSlot(slot.label)
            },
            onPullFromFlipper = onPullFromFlipper,
            onAssignKey = { candidate ->
                onAssignKeyToSlot(candidate, slot.label)
                assignSlotTarget = null
            },
        )
    }

    if (showFullImage && group.imagePath != null) {
        FullScreenImageDialog(
            imagePath = group.imagePath,
            title = displayTitle,
            onDismiss = { showFullImage = false },
            onEdit = { showEditGroupSheet = true },
        )
    }

    if (showEditGroupSheet) {
        EditSubGhzGroupBottomSheet(
            group = group,
            presetRooms = presetRooms,
            onDismiss = { showEditGroupSheet = false },
            onSave = { name, room, note, imageChange ->
                showEditGroupSheet = false
                onSaveEdit(name, room, note, imageChange)
            },
            onRequestDelete = {
                showEditGroupSheet = false
                showDeleteGroupConfirm = true
            },
        )
    }

    if (showSaveTemplateDialog) {
        TextInputDialog(
            title = "Save template",
            label = "Name",
            initialValue = "${group.displayName} Template",
            confirmLabel = "Save",
            onDismiss = { showSaveTemplateDialog = false },
            onConfirm = { cleaned ->
                onSaveAsTemplate(cleaned)
                showSaveTemplateDialog = false
            },
        )
    }

    renameButtonTarget?.let { target ->
        TextInputDialog(
            title = "Rename Button",
            label = "Label",
            initialValue = target.label,
            confirmLabel = "Save",
            onDismiss = { renameButtonTarget = null },
            onConfirm = { cleaned ->
                onRenameButton(target.item, cleaned)
                renameButtonTarget = null
            },
        )
    }

    if (showMergePicker) {
        ItemPickerDialog(
            title = "Merge Key into '${group.displayName}'",
            count = standaloneSubItems.size,
            keyAt = { standaloneSubItems[it].id },
            titleAt = { standaloneSubItems[it].title },
            subtitleAt = { standaloneSubItems[it].subtitleDetail },
            onSelect = { idx ->
                standaloneSubItems.getOrNull(idx)?.let(onMergeKeyIntoGroup)
                showMergePicker = false
            },
            onDismiss = { showMergePicker = false },
        )
    }

    if (showDeleteGroupConfirm) {
        ConfirmDeleteDialog(
            title = "Delete ${group.displayName}?",
            message = if (group.buttons.isEmpty()) {
                "Removes this empty template fob."
            } else {
                "Removes ${group.buttons.size} saved .sub file${if (group.buttons.size == 1) "" else "s"}."
            },
            onDismiss = { showDeleteGroupConfirm = false },
            onConfirm = {
                showDeleteGroupConfirm = false
                onDeleteGroup()
            },
        )
    }
}

@Composable
private fun SubGhzDetailTopBar(
    group: SubGhzRemoteGroup,
    manageMode: Boolean,
    hasStandaloneKeys: Boolean,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleManage: () -> Unit,
    onEditGroup: () -> Unit,
    onAddHomescreenShortcut: () -> Unit,
    onCopyAsNewRemote: () -> Unit,
    onSaveAsTemplate: () -> Unit,
    onShowMergePicker: () -> Unit,
    onCopySubRemMap: () -> Unit,
    onExportSubRemMap: () -> Unit,
    onDeleteGroup: () -> Unit,
) {
    var topMenuExpanded by remember { mutableStateOf(false) }
    AppTopBar(
        title = RemoteDisplayFormat.displayTitle(group.displayName, group.category),
        subtitle = group.summary,
        onBack = onBack,
        actions = {
            IconButton(onClick = onTogglePin) {
                Icon(
                    imageVector = AppIcons.PushPin,
                    contentDescription = if (group.isPinned) "Unpin" else "Pin",
                    tint = if (group.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onToggleManage) {
                Icon(
                    imageVector = if (manageMode) AppIcons.GridView else AppIcons.List,
                    contentDescription = "Manage keys",
                )
            }
            Box {
                IconButton(onClick = { topMenuExpanded = true }) {
                    Icon(AppIcons.MoreVert, contentDescription = "More actions")
                }
                DropdownMenu(expanded = topMenuExpanded, onDismissRequest = { topMenuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        leadingIcon = { Icon(AppIcons.Edit, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onEditGroup() },
                    )
                    DropdownMenuItem(
                        text = { Text("Add homescreen shortcut") },
                        leadingIcon = { Icon(AppIcons.Home, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onAddHomescreenShortcut() },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy as new fob") },
                        leadingIcon = { Icon(AppIcons.ContentCopy, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onCopyAsNewRemote() },
                    )
                    DropdownMenuItem(
                        text = { Text("Save template") },
                        leadingIcon = { Icon(AppIcons.BookmarkAdd, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onSaveAsTemplate() },
                    )
                    if (hasStandaloneKeys) {
                        DropdownMenuItem(
                            text = { Text("Add saved .sub key") },
                            leadingIcon = { Icon(AppIcons.Add, contentDescription = null) },
                            onClick = { topMenuExpanded = false; onShowMergePicker() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Copy map") },
                        leadingIcon = { Icon(AppIcons.ContentCopy, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onCopySubRemMap() },
                    )
                    DropdownMenuItem(
                        text = { Text("Share map .txt") },
                        leadingIcon = { Icon(AppIcons.Share, contentDescription = null) },
                        onClick = { topMenuExpanded = false; onExportSubRemMap() },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(AppIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { topMenuExpanded = false; onDeleteGroup() },
                    )
                }
            }
        },
    )
}

@Composable
private fun SubGhzManageKeysList(
    group: SubGhzRemoteGroup,
    modifier: Modifier,
    onAssignSlot: (SubGhzTemplateSlot) -> Unit,
    onRenameButton: (SubGhzRemoteButton) -> Unit,
    onRemoveKey: (SavedItem) -> Unit,
    onDeleteButton: (SavedItem) -> Unit,
) {
    val unassignedSlots = remember(group) {
        group.templateSlots.filter { group.buttonForSlot(it) == null }
    }
    var deleteButtonTarget by remember(group.groupKey) { mutableStateOf<SubGhzRemoteButton?>(null) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                text = "${group.displayName} keys",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (unassignedSlots.isNotEmpty()) {
            itemsIndexed(unassignedSlots, key = { idx, slot -> "empty_${idx}_${slot.label}" }) { _, slot ->
                Surface(
                    onClick = { onAssignSlot(slot) },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(slot.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "Empty slot · expects ${SubGhzGroupEngine.expectedFileName(group.displayName, slot)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(onClick = { onAssignSlot(slot) }, colors = appTonalButtonColors()) { Text("Assign") }
                    }
                }
            }
        }
        items(group.buttons, key = { it.item.id }) { btn ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(btn.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${btn.item.fileName} · ${btn.info.shortSummary()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { onRenameButton(btn) }) {
                        Icon(AppIcons.Edit, contentDescription = "Rename button")
                    }
                    IconButton(onClick = { onRemoveKey(btn.item) }) {
                        Icon(AppIcons.CallSplit, contentDescription = "Split out of group")
                    }
                    IconButton(onClick = { deleteButtonTarget = btn }) {
                        Icon(AppIcons.Delete, contentDescription = "Delete .sub file")
                    }
                }
            }
        }
    }
    deleteButtonTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "Delete ${target.label}?",
            message = target.item.fileName,
            onDismiss = { deleteButtonTarget = null },
            onConfirm = {
                deleteButtonTarget = null
                onDeleteButton(target.item)
            },
        )
    }
}

@Composable
private fun SubGhzPadContent(
    group: SubGhzRemoteGroup,
    displayTitle: String,
    modifier: Modifier,
    onSendButton: (SavedItem) -> Unit,
    onAssignSlot: (SubGhzTemplateSlot) -> Unit,
    onTapImage: () -> Unit,
    onEditGroup: () -> Unit,
) {
    val upBtn = remember(group.buttons) { group.buttons.firstOrNull { it.role == SubGhzButtonRole.UP } }
    val stopBtn = remember(group.buttons) { group.buttons.firstOrNull { it.role == SubGhzButtonRole.STOP } }
    val downBtn = remember(group.buttons) { group.buttons.firstOrNull { it.role == SubGhzButtonRole.DOWN } }
    val unlockBtn = remember(group.buttons) { group.buttons.firstOrNull { it.role == SubGhzButtonRole.UNLOCK } }
    val lockBtn = remember(group.buttons) { group.buttons.firstOrNull { it.role == SubGhzButtonRole.LOCK } }

    val upSlot = remember(group.templateSlots) { group.templateSlots.firstOrNull { it.role == SubGhzButtonRole.UP } }
    val stopSlot = remember(group.templateSlots) { group.templateSlots.firstOrNull { it.role == SubGhzButtonRole.STOP } }
    val downSlot = remember(group.templateSlots) { group.templateSlots.firstOrNull { it.role == SubGhzButtonRole.DOWN } }
    val unlockSlot = remember(group.templateSlots) { group.templateSlots.firstOrNull { it.role == SubGhzButtonRole.UNLOCK } }
    val lockSlot = remember(group.templateSlots) { group.templateSlots.firstOrNull { it.role == SubGhzButtonRole.LOCK } }

    val remainingRows = remember(group, upBtn, stopBtn, downBtn, unlockBtn, lockBtn, upSlot, stopSlot, downSlot, unlockSlot, lockSlot) {
        val shutter = group.hasShutterLayout()
        val usedIds = if (shutter) listOfNotNull(upBtn, stopBtn, downBtn, unlockBtn, lockBtn).map { it.item.id }.toSet() else emptySet()
        val usedSlotLabels = if (shutter) listOfNotNull(upSlot, stopSlot, downSlot, unlockSlot, lockSlot).map { it.label.lowercase() }.toSet() else emptySet()
        val entries = mutableListOf<PadGridEntry>()
        val matchedBtnIds = usedIds.toMutableSet()
        for (slot in group.templateSlots) {
            if (slot.label.lowercase() in usedSlotLabels) continue
            val bound = group.buttonForSlot(slot)
            if (bound != null && bound.item.id !in matchedBtnIds) {
                matchedBtnIds.add(bound.item.id)
                entries.add(PadGridEntry.Filled(bound))
            } else {
                entries.add(PadGridEntry.EmptySlot(slot))
            }
        }
        group.buttons.filterNot { it.item.id in matchedBtnIds }.forEach { entries.add(PadGridEntry.Filled(it)) }
        entries.chunked(2)
    }

    BoxWithConstraints(modifier = modifier) {
        val minBodyHeight = (maxHeight - 32.dp).coerceAtLeast(0.dp)
        val hasMediaOrNote = group.imagePath != null || !group.note.isNullOrBlank()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .heightIn(min = minBodyHeight),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (hasMediaOrNote) {
                ItemMediaNoteCard(
                    imagePath = group.imagePath,
                    note = group.note,
                    title = displayTitle,
                    onTapImage = onTapImage,
                    onEdit = onEditGroup,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (group.hasShutterLayout()) {
                SubGhzShutterCard(
                    upBtn = upBtn,
                    stopBtn = stopBtn,
                    downBtn = downBtn,
                    unlockBtn = unlockBtn,
                    lockBtn = lockBtn,
                    upSlot = upSlot,
                    stopSlot = stopSlot,
                    downSlot = downSlot,
                    unlockSlot = unlockSlot,
                    lockSlot = lockSlot,
                    onSendButton = onSendButton,
                    onAssignSlot = onAssignSlot,
                )
            }
            remainingRows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    row.forEach { entry ->
                        when (entry) {
                            is PadGridEntry.Filled -> FilledTonalButton(
                                onClick = { onSendButton(entry.button.item) },
                                colors = appTonalButtonColors(),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).height(64.dp),
                            ) {
                                Text(
                                    entry.button.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            is PadGridEntry.EmptySlot -> EmptySlotButton(
                                label = entry.slot.label,
                                onClick = { onAssignSlot(entry.slot) },
                                modifier = Modifier.weight(1f).height(64.dp),
                                radius = 16.dp,
                            )
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            if (!hasMediaOrNote) {
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun SubGhzShutterCard(
    upBtn: SubGhzRemoteButton?,
    stopBtn: SubGhzRemoteButton?,
    downBtn: SubGhzRemoteButton?,
    unlockBtn: SubGhzRemoteButton?,
    lockBtn: SubGhzRemoteButton?,
    upSlot: SubGhzTemplateSlot?,
    stopSlot: SubGhzTemplateSlot?,
    downSlot: SubGhzTemplateSlot?,
    unlockSlot: SubGhzTemplateSlot?,
    lockSlot: SubGhzTemplateSlot?,
    onSendButton: (SavedItem) -> Unit,
    onAssignSlot: (SubGhzTemplateSlot) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shellShape = RoundedCornerShape(28.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shellShape)
            .background(Brush.verticalGradient(listOf(colors.surfaceContainerHigh, colors.surfaceContainerLow)))
            .border(1.dp, colors.outlineVariant, shellShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        when {
            upBtn != null -> Button(
                onClick = { onSendButton(upBtn.item) },
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth().height(84.dp),
            ) {
                Icon(AppIcons.KeyboardArrowUp, contentDescription = null, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(8.dp))
                Text(upBtn.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            upSlot != null -> EmptySlotButton(upSlot.label, { onAssignSlot(upSlot) }, Modifier.fillMaxWidth().height(76.dp), 20.dp)
        }
        when {
            stopBtn != null -> FilledTonalButton(
                onClick = { onSendButton(stopBtn.item) },
                colors = appTonalButtonColors(),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) {
                Icon(AppIcons.Stop, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(stopBtn.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            stopSlot != null -> EmptySlotButton(stopSlot.label, { onAssignSlot(stopSlot) }, Modifier.fillMaxWidth().height(60.dp), 18.dp)
        }
        when {
            downBtn != null -> FilledTonalButton(
                onClick = { onSendButton(downBtn.item) },
                shape = RoundedCornerShape(20.dp),
                colors = appTonalButtonColors(),
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.fillMaxWidth().height(84.dp),
            ) {
                Icon(AppIcons.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(8.dp))
                Text(downBtn.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            downSlot != null -> EmptySlotButton(downSlot.label, { onAssignSlot(downSlot) }, Modifier.fillMaxWidth().height(76.dp), 20.dp)
        }
        if (unlockBtn != null || unlockSlot != null || lockBtn != null || lockSlot != null) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                when {
                    unlockBtn != null -> FilledTonalButton(
                        onClick = { onSendButton(unlockBtn.item) },
                        colors = appTonalButtonColors(),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.weight(1f).height(72.dp),
                    ) {
                        IconLabelContent(AppIcons.LockOpen, unlockBtn.label, iconSize = 22.dp, gap = 6.dp)
                    }
                    unlockSlot != null -> EmptySlotButton(unlockSlot.label, { onAssignSlot(unlockSlot) }, Modifier.weight(1f).height(68.dp), 18.dp)
                }
                when {
                    lockBtn != null -> FilledTonalButton(
                        onClick = { onSendButton(lockBtn.item) },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.errorContainer,
                            contentColor = colors.onErrorContainer,
                        ),
                        modifier = Modifier.weight(1f).height(72.dp),
                    ) {
                        IconLabelContent(AppIcons.Lock, lockBtn.label, iconSize = 22.dp, gap = 6.dp)
                    }
                    lockSlot != null -> EmptySlotButton(lockSlot.label, { onAssignSlot(lockSlot) }, Modifier.weight(1f).height(68.dp), 18.dp)
                }
            }
        }
    }
}

@Composable
private fun EmptySlotButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier,
    radius: Dp,
) {
    OutlinedButton(onClick = onClick, shape = RoundedCornerShape(radius), modifier = modifier) {
        IconLabelContent(AppIcons.Add, label, iconSize = 18.dp, gap = 4.dp)
    }
}

@Composable
private fun SubGhzAssignSlotDialog(
    group: SubGhzRemoteGroup,
    slot: SubGhzTemplateSlot,
    candidateCount: Int,
    candidateAt: (Int) -> SavedItem,
    canPullFromFlipper: Boolean,
    onDismiss: () -> Unit,
    onImportKeyForSlot: () -> Unit,
    onPullFromFlipper: () -> Unit,
    onAssignKey: (SavedItem) -> Unit,
) {
    val expectedStem = SubGhzGroupEngine.expectedFileName(group.displayName, slot).removeSuffix(".sub")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Assign '${slot.label}' Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Files named '$expectedStem' auto-assign on pull.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onImportKeyForSlot, colors = appTonalButtonColors(), modifier = Modifier.weight(1f)) {
                        IconLabelContent(AppIcons.FileOpen, "Import .sub", iconSize = 16.dp, gap = 4.dp)
                    }
                    if (canPullFromFlipper) {
                        OutlinedButton(onClick = onPullFromFlipper, modifier = Modifier.weight(1f)) {
                            IconLabelContent(AppIcons.Download, "Pull Flipper", iconSize = 16.dp, gap = 4.dp)
                        }
                    }
                }
                if (candidateCount > 0) {
                    Text(
                        text = "Saved .sub keys",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 240.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(candidateCount, key = { candidateAt(it).id }) { idx ->
                            val candidate = candidateAt(idx)
                            Surface(
                                onClick = { onAssignKey(candidate) },
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(candidate.title, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        candidate.subtitleDetail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
