package com.ez.flipperremote.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.catalog.ButtonRole
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.RemoteButtonGrouper
import com.ez.flipperremote.model.DeviceCategory

@Composable
fun RemoteDetailScreen(
    detail: ActiveRemoteDetail,
    hasPhoneIr: Boolean,
    irTxPulseCount: Long = 0L,
    presetRooms: List<String>,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onSaveEdit: (displayName: String?, room: String?, category: DeviceCategory?, note: String?, imageChange: PendingImageChange) -> Unit,
    onDelete: () -> Unit,
    onToggleRawList: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
    onTapOnce: (IrSignal) -> Unit,
    onUpdateAcState: ((AcState) -> AcState) -> Unit,
    onSendAcState: () -> Unit,
    onSendToFlipper: () -> Unit,
    onMatchCatalogs: () -> Unit,
    onPivotByButtons: (List<IrSignal>, ButtonRole?) -> Unit = { _, _ -> },
    onOpenRecovery: () -> Unit,
    onAddHomescreenShortcut: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val grouped = remember(detail.signals, detail.item.category) {
        RemoteButtonGrouper.group(detail.signals, detail.item.category)
    }
    val acFamily = detail.acFamily

    val displayTitle = remember(detail.item.title, detail.item.category) {
        RemoteDisplayFormat.displayTitle(detail.item.title, detail.item.category)
    }
    var menuExpanded by remember { mutableStateOf(false) }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showPivotSheet by remember { mutableStateOf(false) }
    var showFullImage by remember { mutableStateOf(false) }
    var lastPressedSignal by remember(detail.item.id) { mutableStateOf<IrSignal?>(null) }
    val hasMediaOrNote = detail.item.imagePath != null || !detail.item.note.isNullOrBlank()

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            val sub = buildList {
                detail.item.room?.let(::add)
                when {
                    acFamily != null && !detail.showRawList -> {
                        if (!displayTitle.contains(acFamily.displayName, ignoreCase = true)) add(acFamily.displayName)
                    }
                    !hasPhoneIr -> add("No IR output")
                    detail.showRawList -> add("${detail.signals.size} keys")
                }
            }.joinToString(" · ")
            AppTopBar(
                title = displayTitle,
                subtitle = sub.ifEmpty { null },
                onBack = onBack,
                actions = {
                    IconButton(onClick = onTogglePin) {
                        Icon(
                            imageVector = AppIcons.PushPin,
                            contentDescription = if (detail.item.isPinned) "Unpin" else "Pin",
                            tint = if (detail.item.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onToggleRawList) {
                        Icon(
                            imageVector = if (detail.showRawList) AppIcons.GridView else AppIcons.List,
                            contentDescription = if (detail.showRawList) "Pad layout" else "All buttons",
                        )
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(AppIcons.MoreVert, contentDescription = "More actions")
                        }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("Edit") },
                                leadingIcon = { Icon(AppIcons.Edit, contentDescription = null) },
                                onClick = { menuExpanded = false; showEditSheet = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Add homescreen shortcut") },
                                leadingIcon = { Icon(AppIcons.Home, contentDescription = null) },
                                onClick = { menuExpanded = false; onAddHomescreenShortcut() },
                            )
                            if (detail.signals.isNotEmpty() && acFamily == null) {
                                DropdownMenuItem(
                                    text = { Text("Match button") },
                                    leadingIcon = { Icon(AppIcons.TrackChanges, contentDescription = null) },
                                    onClick = { menuExpanded = false; showPivotSheet = true },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Match remote") },
                                leadingIcon = { Icon(AppIcons.TrackChanges, contentDescription = null) },
                                onClick = { menuExpanded = false; onMatchCatalogs() },
                            )
                            DropdownMenuItem(
                                text = { Text("Missing buttons") },
                                leadingIcon = { Icon(AppIcons.Tune, contentDescription = null) },
                                onClick = { menuExpanded = false; onOpenRecovery() },
                            )
                            DropdownMenuItem(
                                text = { Text("Open in Flipper") },
                                leadingIcon = { Icon(AppIcons.OpenInNew, contentDescription = null) },
                                onClick = { menuExpanded = false; onSendToFlipper() },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(AppIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                onClick = { menuExpanded = false; showDeleteConfirm = true },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!hasPhoneIr) {
                HeroPanel(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("No IR output", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(onClick = onOpenSettings) {
                            Text("IR output")
                        }
                    }
                }
            }
        if (detail.showRawList) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (hasMediaOrNote) {
                    item(key = "media_note") {
                        CompactItemMediaNoteStrip(
                            imagePath = detail.item.imagePath,
                            note = detail.item.note,
                            title = displayTitle,
                            onTapImage = { showFullImage = true },
                            onEdit = { showEditSheet = true },
                            modifier = Modifier.padding(bottom = 10.dp),
                        )
                    }
                }
                itemsIndexed(detail.signals, key = { idx, s -> "$idx:${s.name}" }) { idx, sig ->
                    SegmentedRowSurface(
                        index = idx,
                        count = detail.signals.size,
                        onClick = { onTapOnce(sig) },
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(sig.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            val sub = when (sig) {
                                is IrSignal.Parsed -> "${sig.protocol} · ${sig.address} · ${sig.command}"
                                is IrSignal.Raw -> "RAW · ${sig.frequency} Hz"
                            }
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(
                            onClick = { onPivotByButtons(listOf(sig), null) },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = AppIcons.TrackChanges,
                                contentDescription = "Match remotes sharing ${sig.name}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        } else if (acFamily != null) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val minShellHeight = (maxHeight - 24.dp).coerceAtLeast(0.dp)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (hasMediaOrNote) {
                        CompactItemMediaNoteStrip(
                            imagePath = detail.item.imagePath,
                            note = detail.item.note,
                            title = displayTitle,
                            onTapImage = { showFullImage = true },
                            onEdit = { showEditSheet = true },
                        )
                    }
                    AcRemoteController(
                        state = detail.acState,
                        capabilities = acFamily.capabilities,
                        minTempC = acFamily.minTempC,
                        maxTempC = acFamily.maxTempC,
                        txCount = detail.acTxCount,
                        onUpdate = onUpdateAcState,
                        onResend = onSendAcState,
                        modifier = Modifier.heightIn(min = if (hasMediaOrNote) 0.dp else minShellHeight),
                    )
                }
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val minShellHeight = (maxHeight - 24.dp).coerceAtLeast(0.dp)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (hasMediaOrNote) {
                        CompactItemMediaNoteStrip(
                            imagePath = detail.item.imagePath,
                            note = detail.item.note,
                            title = displayTitle,
                            onTapImage = { showFullImage = true },
                            onEdit = { showEditSheet = true },
                        )
                    }
                    key(detail.item.id, detail.item.category) {
                        CategoryHandheldRemoteBody(
                            category = detail.item.category,
                            grouped = grouped,
                            onStartHold = onStartHold,
                            onStopHold = onStopHold,
                            externalTxCount = irTxPulseCount,
                            onSignalPressed = { lastPressedSignal = it },
                            modifier = Modifier.heightIn(min = if (hasMediaOrNote) 0.dp else minShellHeight),
                        )
                    }
                }
            }
        }
        }
    }

    if (showFullImage && detail.item.imagePath != null) {
        FullScreenImageDialog(
            imagePath = detail.item.imagePath,
            title = displayTitle,
            onDismiss = { showFullImage = false },
            onEdit = { showEditSheet = true },
        )
    }

    if (showEditSheet) {
        EditItemBottomSheet(
            item = detail.item,
            presetRooms = presetRooms,
            onDismiss = { showEditSheet = false },
            onSave = { name, room, cat, note, imageChange ->
                showEditSheet = false
                onSaveEdit(name, room, cat, note, imageChange)
            },
            onRequestDelete = {
                showEditSheet = false
                showDeleteConfirm = true
            },
        )
    }

    if (showDeleteConfirm) {
        ConfirmDeleteDialog(
            title = "Delete $displayTitle?",
            message = detail.item.fileName,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
        )
    }

    if (showPivotSheet && detail.signals.isNotEmpty()) {
        ButtonPivotPickerSheet(
            signals = detail.signals,
            initialSelected = lastPressedSignal,
            onDismiss = { showPivotSheet = false },
            onScan = { picked, role ->
                showPivotSheet = false
                onPivotByButtons(picked, role)
            },
        )
    }
}

@Composable
private fun ButtonPivotPickerSheet(
    signals: List<IrSignal>,
    initialSelected: IrSignal?,
    onDismiss: () -> Unit,
    onScan: (List<IrSignal>, ButtonRole?) -> Unit,
) {
    var selectedIndices by remember(signals, initialSelected) {
        val initIdx = initialSelected?.let { sel -> signals.indexOfFirst { it.name == sel.name } }
            ?.takeIf { it >= 0 }
        mutableStateOf(if (initIdx != null) setOf(initIdx) else setOf(0))
    }
    var selectedRole by remember { mutableStateOf<ButtonRole?>(null) }
    val quickRoles = remember {
        listOf(
            ButtonRole.POWER,
            ButtonRole.OFF,
            ButtonRole.ON_SPEED,
            ButtonRole.SPEED,
            ButtonRole.SWING,
            ButtonRole.MODE,
            ButtonRole.TIMER,
            ButtonRole.LIGHT,
            ButtonRole.COOL,
        )
    }

    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "Match button", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
            ) {
                items(signals.indices.toList(), key = { it }) { idx ->
                    val sig = signals[idx]
                    val isSelected = idx in selectedIndices
                    AppChip(
                        label = formatRemoteKeyLabel(sig.name),
                        selected = isSelected,
                        onClick = {
                            selectedIndices = if (isSelected) selectedIndices - idx else selectedIndices + idx
                        },
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                    )
                }
            }

            if (selectedIndices.size == 1) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item(key = "role_any") {
                        AppChip(label = "Any", selected = selectedRole == null, onClick = { selectedRole = null })
                    }
                    items(quickRoles, key = { it.name }) { role ->
                        AppChip(
                            label = role.label,
                            selected = selectedRole == role,
                            onClick = { selectedRole = if (selectedRole == role) null else role },
                        )
                    }
                }
            }

            Button(
                onClick = {
                    val picked = selectedIndices.sorted().mapNotNull { signals.getOrNull(it) }
                    if (picked.isNotEmpty()) {
                        onScan(picked, if (picked.size == 1) selectedRole else null)
                    }
                },
                enabled = selectedIndices.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                val countSuffix = if (selectedIndices.size > 1) " (${selectedIndices.size})" else ""
                Text("Scan$countSuffix")
            }
        }
    }
}
