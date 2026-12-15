package com.ez.flipperremote.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.RfidKeyProfile
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import java.io.File

@Composable
fun RfidKeyDetailScreen(
    item: SavedItem,
    rfid: RfidKeyProfile?,
    presetRooms: List<String>,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onSaveEdit: (displayName: String?, room: String?, category: DeviceCategory?, note: String?, imageChange: PendingImageChange) -> Unit,
    onSendToFlipper: () -> Unit,
    onCopyId: (String) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val title = remember(item.title, item.category) {
        RemoteDisplayFormat.displayTitle(item.title, item.category)
    }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showFullImage by remember { mutableStateOf(false) }
    var deleting by remember(item.id) { mutableStateOf(false) }
    var inlineDraftNote by remember(item.id, item.note) { mutableStateOf(item.note) }
    val currentOnDelete by rememberUpdatedState(onDelete)

    LaunchedEffect(deleting) {
        if (deleting) currentOnDelete()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            ItemDetailTopBar(
                title = title,
                subtitle = listOfNotNull(item.room, "125 kHz RFID").joinToString(" · "),
                isPinned = item.isPinned,
                onBack = onBack,
                onTogglePin = onTogglePin,
                onEdit = { showEditSheet = true },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeroPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PixelCategoryBadge(
                        category = DeviceCategory.FLIPPER_KEYS,
                        size = 40.dp,
                        cornerRadius = 10.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = rfid?.keyType ?: "125 kHz RFID",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = rfid?.dataHex ?: item.subtitleDetail,
                            style = MaterialTheme.typography.titleLarge,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                        rfid?.decimalReference?.let { dec ->
                            Text(
                                text = dec,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Button(
                    onClick = onSendToFlipper,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    IconLabelContent(AppIcons.OpenInNew, "Open in Flipper", iconSize = 18.dp, gap = 8.dp)
                }

                if (rfid != null) {
                    OutlinedButton(
                        onClick = {
                            val clipText = buildString {
                                append(rfid.dataHex)
                                rfid.decimalReference?.let { append(" ($it)") }
                            }
                            copyToClipboard(context, title, clipText)
                            onCopyId(rfid.dataHex)
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        IconLabelContent(AppIcons.ContentCopy, "Copy")
                    }
                }
            }

            ItemInfoPanel(
                entryKey = item.id,
                imagePath = item.imagePath,
                note = item.note,
                title = title,
                onTapImage = { showFullImage = true },
                onSave = { note, imageChange -> onSaveEdit(item.title, item.room, null, note, imageChange) },
                onDraftChange = { inlineDraftNote = it.trim().ifEmpty { null } },
                suppressDisposeCommit = deleting,
            )
        }
    }

    if (showFullImage && item.imagePath != null) {
        FullScreenImageDialog(
            imagePath = item.imagePath,
            title = title,
            onDismiss = { showFullImage = false },
            onEdit = { showEditSheet = true },
        )
    }

    if (showEditSheet) {
        EditItemBottomSheet(
            item = item.copy(note = inlineDraftNote),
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
            title = "Delete $title?",
            message = item.fileName,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                deleting = true
            },
        )
    }
}

@Composable
fun FlipperKeyDetailScreen(
    item: SavedItem,
    existingGroups: List<SubGhzRemoteGroup>,
    presetRooms: List<String>,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onSaveEdit: (displayName: String?, room: String?, category: DeviceCategory?, note: String?, imageChange: PendingImageChange) -> Unit,
    onSendToFlipper: () -> Unit,
    onMergeIntoGroup: (SubGhzRemoteGroup) -> Unit,
    onCreateGroup: (String) -> Unit,
    onDelete: () -> Unit,
) {
    val title = remember(item.title, item.category) {
        RemoteDisplayFormat.displayTitle(item.title, item.category)
    }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showMergeDialog by remember { mutableStateOf(false) }
    var showFullImage by remember { mutableStateOf(false) }
    var deleting by remember(item.id) { mutableStateOf(false) }
    var inlineDraftNote by remember(item.id, item.note) { mutableStateOf(item.note) }
    val currentOnDelete by rememberUpdatedState(onDelete)

    LaunchedEffect(deleting) {
        if (deleting) currentOnDelete()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            ItemDetailTopBar(
                title = title,
                subtitle = listOfNotNull(item.room, item.kind.label).joinToString(" · "),
                isPinned = item.isPinned,
                onBack = onBack,
                onTogglePin = onTogglePin,
                onEdit = { showEditSheet = true },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeroPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PixelCategoryBadge(
                        category = DeviceCategory.FLIPPER_KEYS,
                        size = 40.dp,
                        cornerRadius = 10.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.subtitleDetail.ifBlank { item.fileName },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Button(
                    onClick = onSendToFlipper,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    IconLabelContent(AppIcons.OpenInNew, "Open in Flipper", iconSize = 18.dp, gap = 8.dp)
                }
                if (item.kind == ItemKind.SUB_GHZ) {
                    OutlinedButton(
                        onClick = { showMergeDialog = true },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        IconLabelContent(AppIcons.CallMerge, "Add to fob")
                    }
                }
            }

            ItemInfoPanel(
                entryKey = item.id,
                imagePath = item.imagePath,
                note = item.note,
                title = title,
                onTapImage = { showFullImage = true },
                onSave = { note, imageChange -> onSaveEdit(item.title, item.room, null, note, imageChange) },
                onDraftChange = { inlineDraftNote = it.trim().ifEmpty { null } },
                suppressDisposeCommit = deleting,
            )
        }
    }

    if (showFullImage && item.imagePath != null) {
        FullScreenImageDialog(
            imagePath = item.imagePath,
            title = title,
            onDismiss = { showFullImage = false },
            onEdit = { showEditSheet = true },
        )
    }

    if (showEditSheet) {
        EditItemBottomSheet(
            item = item.copy(note = inlineDraftNote),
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

    if (showMergeDialog) {
        AddToFobDialog(
            groupCount = existingGroups.size,
            groupAt = { existingGroups[it] },
            onDismiss = { showMergeDialog = false },
            onMergeIntoGroup = { grp ->
                showMergeDialog = false
                onMergeIntoGroup(grp)
            },
            onCreateGroup = { clean ->
                showMergeDialog = false
                onCreateGroup(clean)
            },
        )
    }

    if (showDeleteConfirm) {
        ConfirmDeleteDialog(
            title = "Delete $title?",
            message = item.fileName,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                deleting = true
            },
        )
    }
}

@Composable
private fun AddToFobDialog(
    groupCount: Int,
    groupAt: (Int) -> SubGhzRemoteGroup,
    onDismiss: () -> Unit,
    onMergeIntoGroup: (SubGhzRemoteGroup) -> Unit,
    onCreateGroup: (String) -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to fob") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (groupCount > 0) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (idx in 0 until groupCount) {
                            val grp = groupAt(idx)
                            SegmentedRowSurface(
                                index = idx,
                                count = groupCount,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                onClick = { onMergeIntoGroup(grp) },
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(grp.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Text(grp.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Fob name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val clean = newName.trim()
                    if (clean.isNotEmpty()) onCreateGroup(clean)
                },
                enabled = newName.isNotBlank(),
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun EditItemBottomSheet(
    item: SavedItem,
    presetRooms: List<String>,
    onDismiss: () -> Unit,
    onSave: (
        displayName: String?,
        room: String?,
        category: DeviceCategory?,
        note: String?,
        imageChange: PendingImageChange,
    ) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val displayTitle = remember(item.title, item.category) {
        RemoteDisplayFormat.displayTitle(item.title, item.category)
    }
    EditSavedEntryBottomSheet(
        entryKey = item.id,
        initialName = displayTitle,
        initialNote = item.note.orEmpty(),
        initialRoom = item.room.orEmpty(),
        initialImagePath = item.imagePath,
        category = item.category,
        allowCategoryEdit = item.kind == ItemKind.IR,
        presetRooms = presetRooms,
        onDismiss = onDismiss,
        onSave = { name, room, cat, note, imageChange ->
            onSave(name.trim().ifEmpty { null }, room, cat, note, imageChange)
        },
        onRequestDelete = onRequestDelete,
    )
}

@Composable
fun EditSubGhzGroupBottomSheet(
    group: SubGhzRemoteGroup,
    presetRooms: List<String>,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        room: String?,
        note: String?,
        imageChange: PendingImageChange,
    ) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val displayTitle = remember(group.displayName, group.category) {
        RemoteDisplayFormat.displayTitle(group.displayName, group.category)
    }
    EditSavedEntryBottomSheet(
        entryKey = group.groupKey,
        initialName = displayTitle,
        initialNote = group.note.orEmpty(),
        initialRoom = group.room.orEmpty(),
        initialImagePath = group.imagePath,
        category = group.category,
        allowCategoryEdit = false,
        presetRooms = presetRooms,
        onDismiss = onDismiss,
        onSave = { name, room, _, note, imageChange ->
            onSave(name.trim().ifEmpty { displayTitle }, room, note, imageChange)
        },
        onRequestDelete = onRequestDelete,
    )
}

@Composable
private fun EditSavedEntryBottomSheet(
    entryKey: String,
    initialName: String,
    initialNote: String,
    initialRoom: String,
    initialImagePath: String?,
    category: DeviceCategory,
    allowCategoryEdit: Boolean,
    presetRooms: List<String>,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        room: String?,
        category: DeviceCategory?,
        note: String?,
        imageChange: PendingImageChange,
    ) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val context = LocalContext.current
    var nameInput by rememberSaveable(entryKey) { mutableStateOf(initialName) }
    var noteInput by rememberSaveable(entryKey) { mutableStateOf(initialNote) }
    var roomInput by rememberSaveable(entryKey) { mutableStateOf(initialRoom) }
    var selectedCategoryName by rememberSaveable(entryKey) { mutableStateOf(category.name) }
    var imageAction by rememberSaveable(entryKey) { mutableStateOf("keep") }
    var pendingImageUriStr by rememberSaveable(entryKey) { mutableStateOf<String?>(null) }
    val pendingTempCameraPathState = rememberSaveable(entryKey) { mutableStateOf<String?>(null) }
    val savedWithPendingCamera = remember(entryKey) { mutableStateOf(false) }

    val selectedCategory = remember(selectedCategoryName) {
        DeviceCategory.entries.firstOrNull { it.name == selectedCategoryName } ?: category
    }
    val pendingImageChange = remember(imageAction, pendingImageUriStr) {
        when (imageAction) {
            "remove" -> PendingImageChange.Remove
            "replace" -> pendingImageUriStr?.let { PendingImageChange.Replace(Uri.parse(it)) } ?: PendingImageChange.Keep
            else -> PendingImageChange.Keep
        }
    }

    fun deleteUnusedCameraFile() {
        val path = pendingTempCameraPathState.value ?: return
        runCatching { File(path).delete() }
        pendingTempCameraPathState.value = null
    }

    DisposableEffect(entryKey) {
        onDispose {
            val isConfigChange = context.findActivity()?.isChangingConfigurations == true
            if (!savedWithPendingCamera.value && !isConfigChange) {
                pendingTempCameraPathState.value?.let { path -> runCatching { File(path).delete() } }
            }
        }
    }

    val imagePicker = rememberItemImagePicker { uri, tempPath ->
        val oldPath = pendingTempCameraPathState.value
        if (oldPath != null && oldPath != tempPath) {
            runCatching { File(oldPath).delete() }
        }
        pendingTempCameraPathState.value = tempPath
        pendingImageUriStr = uri.toString()
        imageAction = "replace"
    }

    val handleDismiss = {
        deleteUnusedCameraFile()
        onDismiss()
    }

    AppBottomSheet(onDismiss = handleDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Edit",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            ItemImageEditorRow(
                currentImagePath = initialImagePath,
                pendingChange = pendingImageChange,
                category = selectedCategory,
                onPickGallery = imagePicker.pickGallery,
                onTakePhoto = imagePicker.takePhoto,
                onRemove = {
                    deleteUnusedCameraFile()
                    pendingImageUriStr = null
                    imageAction = if (initialImagePath != null) "remove" else "keep"
                },
            )

            OutlinedTextField(
                value = nameInput,
                onValueChange = { nameInput = it },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = noteInput,
                onValueChange = { noteInput = it },
                label = { Text("Note") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            RoomSelectorField(
                value = roomInput,
                onValueChange = { roomInput = it },
                presetRooms = presetRooms,
            )

            if (allowCategoryEdit) {
                val irCats = remember {
                    listOf(
                        DeviceCategory.TV,
                        DeviceCategory.AC,
                        DeviceCategory.FAN,
                        DeviceCategory.AUDIO,
                        DeviceCategory.LIGHT,
                        DeviceCategory.OTHER_IR,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Type", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(irCats, key = { it.name }) { cat ->
                            AppChip(
                                label = cat.label,
                                selected = selectedCategory == cat,
                                onClick = { selectedCategoryName = cat.name },
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        deleteUnusedCameraFile()
                        onRequestDelete()
                    },
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = handleDismiss) { Text("Cancel") }
                    Button(
                        onClick = {
                            if (pendingImageChange is PendingImageChange.Replace && pendingTempCameraPathState.value != null) {
                                savedWithPendingCamera.value = true
                            } else {
                                deleteUnusedCameraFile()
                            }
                            onSave(
                                nameInput,
                                roomInput.trim().ifEmpty { null },
                                if (allowCategoryEdit) selectedCategory else null,
                                noteInput.trim().ifEmpty { null },
                                pendingImageChange,
                            )
                        },
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

@Composable
fun ConfirmDeleteDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

internal fun openAndroidNfcSettings(context: Context, payment: Boolean): Boolean {
    val actions = if (payment) {
        listOf(Settings.ACTION_NFC_PAYMENT_SETTINGS, Settings.ACTION_NFC_SETTINGS)
    } else {
        listOf(Settings.ACTION_NFC_SETTINGS)
    }
    for (action in actions) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
    }
    return false
}

internal fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
