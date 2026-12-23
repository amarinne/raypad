package com.ez.flipperremote.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.storage.ItemImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Immutable
sealed interface PendingImageChange {
    @Immutable
    data object Keep : PendingImageChange

    @Immutable
    data object Remove : PendingImageChange

    @Immutable
    data class Replace(val uri: Uri) : PendingImageChange
}

internal object ItemImageBitmapCache {
    private const val MAX_CACHE_KB = 16 * 1024 // 16 MiB
    private val SIZE_BUCKETS = intArrayOf(128, 256, 640, 1280)

    private val lock = Any()
    private val cache = LinkedHashMap<String, ImageBitmap>(32, 0.75f, true)
    private var currentSizeKb = 0

    private fun sizeKbOf(value: ImageBitmap): Int {
        val bytes = value.width.toLong() * value.height.toLong() * 4L
        return (bytes / 1024L).toInt().coerceAtLeast(1)
    }

    fun key(path: String, bucketPx: Int): String = "$path@$bucketPx"

    fun get(path: String, bucketPx: Int): ImageBitmap? = synchronized(lock) {
        cache[key(path, bucketPx)]
    }

    fun put(path: String, bucketPx: Int, image: ImageBitmap) = synchronized(lock) {
        val k = key(path, bucketPx)
        val prev = cache.put(k, image)
        if (prev != null) {
            currentSizeKb -= sizeKbOf(prev)
        }
        currentSizeKb += sizeKbOf(image)
        val it = cache.entries.iterator()
        while (currentSizeKb > MAX_CACHE_KB && it.hasNext()) {
            val eldest = it.next()
            currentSizeKb -= sizeKbOf(eldest.value)
            it.remove()
        }
        if (currentSizeKb < 0) currentSizeKb = 0
    }

    fun evict(path: String) = synchronized(lock) {
        for (bucket in SIZE_BUCKETS) {
            val removed = cache.remove(key(path, bucket))
            if (removed != null) {
                currentSizeKb = (currentSizeKb - sizeKbOf(removed)).coerceAtLeast(0)
            }
        }
    }

    internal fun clear() = synchronized(lock) {
        cache.clear()
        currentSizeKb = 0
    }
}

private fun bucketImageEdgePx(requestedPx: Int): Int = when {
    requestedPx <= 128 -> 128
    requestedPx <= 256 -> 256
    requestedPx <= 640 -> 640
    else -> 1280
}

@Composable
internal fun rememberItemImageBitmap(
    imagePath: String?,
    maxEdgePx: Int,
): ImageBitmap? {
    val bucket = remember(maxEdgePx) { bucketImageEdgePx(maxEdgePx) }
    val cached = remember(imagePath, bucket) {
        if (imagePath != null) ItemImageBitmapCache.get(imagePath, bucket) else null
    }
    val state by produceState(initialValue = cached, key1 = imagePath, key2 = bucket) {
        if (imagePath == null) {
            value = null
            return@produceState
        }
        val hit = ItemImageBitmapCache.get(imagePath, bucket)
        value = hit
        if (hit != null) {
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            ItemImageStore.decodeSampledBitmapFromFile(imagePath, bucket)?.asImageBitmap()
        }
        if (decoded != null) {
            ItemImageBitmapCache.put(imagePath, bucket, decoded)
        }
        value = decoded
    }
    return state
}

@Composable
internal fun rememberUriPreviewBitmap(
    uriString: String?,
    maxEdgePx: Int,
): ImageBitmap? {
    val context = LocalContext.current
    val state by produceState<ImageBitmap?>(initialValue = null, key1 = uriString, key2 = maxEdgePx) {
        value = null
        if (uriString.isNullOrBlank()) {
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return@withContext null
            ItemImageStore.decodeSampledBitmapFromUri(context, parsed, maxEdgePx)?.asImageBitmap()
        }
    }
    return state
}

/**
 * Displays a user-assigned item photo in the standard rounded badge slot,
 * falling back seamlessly to [PixelCategoryBadge] when no photo is set.
 */
@Composable
fun ItemAvatarBadge(
    imagePath: String?,
    category: DeviceCategory,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    cornerRadius: Dp = 8.dp,
    contentDescription: String? = category.label,
) {
    val targetPx = with(LocalDensity.current) { (size.toPx() * 1.5f).toInt().coerceAtLeast(64) }
    val bitmap = rememberItemImageBitmap(imagePath = imagePath, maxEdgePx = targetPx)
    if (bitmap != null) {
        val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
        Surface(
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = modifier.size(size),
        ) {
            Image(
                bitmap = bitmap,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        PixelCategoryBadge(
            category = category,
            modifier = modifier,
            size = size,
            cornerRadius = cornerRadius,
        )
    }
}

@Composable
internal fun ItemImageEditorRow(
    currentImagePath: String?,
    pendingChange: PendingImageChange,
    category: DeviceCategory,
    onPickGallery: () -> Unit,
    onTakePhoto: () -> Unit,
    onRemove: () -> Unit,
) {
    val previewPx = with(LocalDensity.current) { 128.dp.roundToPx() }
    val existingBitmap = rememberItemImageBitmap(
        imagePath = if (pendingChange is PendingImageChange.Keep) currentImagePath else null,
        maxEdgePx = previewPx,
    )
    val replacementUriString = (pendingChange as? PendingImageChange.Replace)?.uri?.toString()
    val replacementBitmap = rememberUriPreviewBitmap(uriString = replacementUriString, maxEdgePx = previewPx)
    val previewBitmap = when (pendingChange) {
        PendingImageChange.Keep -> existingBitmap
        PendingImageChange.Remove -> null
        is PendingImageChange.Replace -> replacementBitmap
    }
    val hasActiveImage = when (pendingChange) {
        PendingImageChange.Keep -> !currentImagePath.isNullOrBlank()
        PendingImageChange.Remove -> false
        is PendingImageChange.Replace -> true
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Image",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (previewBitmap != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.size(64.dp),
                    ) {
                        Image(
                            bitmap = previewBitmap,
                            contentDescription = "Assigned image",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    PixelCategoryBadge(
                        category = category,
                        size = 64.dp,
                        cornerRadius = 12.dp,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(
                            onClick = onPickGallery,
                            colors = appTonalButtonColors(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            IconLabelContent(AppIcons.Image, "Gallery", iconSize = 16.dp, gap = 5.dp)
                        }
                        OutlinedButton(
                            onClick = onTakePhoto,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            IconLabelContent(AppIcons.PhotoCamera, "Camera", iconSize = 16.dp, gap = 5.dp)
                        }
                    }
                    if (hasActiveImage) {
                        AppChip(
                            label = "Remove",
                            leadingIcon = AppIcons.Close,
                            onClick = onRemove,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-width photo & note panel for NFC cards, RFID keys, Sub-GHz fobs, and Flipper keys.
 */
@Composable
internal fun ItemMediaNoteCard(
    imagePath: String?,
    note: String?,
    title: String,
    onTapImage: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cleanNote = note?.trim()?.takeIf { it.isNotEmpty() }
    if (imagePath.isNullOrBlank() && cleanNote == null) return

    val targetPx = with(LocalDensity.current) { 360.dp.roundToPx() }
    val bitmap = rememberItemImageBitmap(imagePath = imagePath, maxEdgePx = targetPx)
    if (bitmap == null && cleanNote == null) return

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            if (bitmap != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp, max = 210.dp)
                        .clickable(onClick = onTapImage),
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "$title photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(190.dp),
                    )
                }
            }
            if (cleanNote != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onEdit)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = AppIcons.Notes,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp).size(18.dp),
                    )
                    Text(
                        text = cleanNote,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Immutable
internal class ItemImagePicker(
    val pickGallery: () -> Unit,
    val takePhoto: () -> Unit,
)

/** Gallery and camera launchers that hand a picked image URI (and optional camera temp file path) straight to [onPicked]. */
@Composable
internal fun rememberItemImagePicker(onPicked: (uri: Uri, tempFilePath: String?) -> Unit): ItemImagePicker {
    val context = LocalContext.current
    val currentOnPicked by rememberUpdatedState(onPicked)
    var cameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) currentOnPicked(uri, null)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captured ->
        val uri = cameraUri
        val path = cameraPath
        cameraUri = null
        cameraPath = null
        if (captured && uri != null) {
            currentOnPicked(Uri.parse(uri), path)
        } else if (path != null) {
            runCatching { File(path).delete() }
        }
    }
    return remember(context, gallery, camera) {
        ItemImagePicker(
            pickGallery = {
                if (runCatching {
                        gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }.isFailure
                ) {
                    android.widget.Toast.makeText(context, "No gallery app available", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            takePhoto = {
                cameraPath?.let { stale -> runCatching { File(stale).delete() } }
                cameraPath = null
                cameraUri = null
                val target = runCatching { ItemImageStore.createCameraCaptureTarget(context) }.getOrNull()
                if (target != null) {
                    val (file, uri) = target
                    cameraPath = file.absolutePath
                    cameraUri = uri.toString()
                    if (runCatching { camera.launch(uri) }.isFailure) {
                        file.delete()
                        cameraPath = null
                        cameraUri = null
                        android.widget.Toast.makeText(context, "No camera app available", android.widget.Toast.LENGTH_SHORT).show()
                    }
                } else {
                    android.widget.Toast.makeText(context, "Could not prepare camera capture", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

/**
 * Photo and note panel for detail screens with free space below the hero card.
 * Both fields edit in place: picking an image saves at once, the note saves on focus loss or leave.
 */
@Composable
internal fun ItemInfoPanel(
    entryKey: String,
    imagePath: String?,
    note: String?,
    title: String,
    onTapImage: () -> Unit,
    onSave: (note: String?, imageChange: PendingImageChange) -> Unit,
    modifier: Modifier = Modifier,
    onDraftChange: ((String) -> Unit)? = null,
    suppressDisposeCommit: Boolean = false,
) {
    val savedNote = note?.trim().orEmpty()
    var draft by remember(entryKey) { mutableStateOf(savedNote) }
    var lastSent by remember(entryKey) { mutableStateOf(savedNote) }
    var focused by remember { mutableStateOf(false) }
    val currentDraft by rememberUpdatedState(draft)
    val currentOnSave by rememberUpdatedState(onSave)
    val currentSuppressDisposeCommit by rememberUpdatedState(suppressDisposeCommit)

    // Follow edits made elsewhere (Edit sheet) unless the user is typing here.
    LaunchedEffect(savedNote) {
        lastSent = savedNote
        if (!focused) {
            draft = savedNote
            onDraftChange?.invoke(savedNote)
        }
    }

    fun commitNote() {
        val clean = currentDraft.trim()
        if (clean != lastSent) {
            lastSent = clean
            currentOnSave(clean.ifEmpty { null }, PendingImageChange.Keep)
        }
    }

    DisposableEffect(entryKey) {
        onDispose {
            if (!currentSuppressDisposeCommit) commitNote()
        }
    }

    val picker = rememberItemImagePicker { uri, _ ->
        val clean = currentDraft.trim()
        lastSent = clean
        currentOnSave(clean.ifEmpty { null }, PendingImageChange.Replace(uri))
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            if (imagePath != null) {
                val targetPx = with(LocalDensity.current) { 360.dp.roundToPx() }
                val bitmap = rememberItemImageBitmap(imagePath = imagePath, maxEdgePx = targetPx)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clickable(onClick = onTapImage),
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "$title photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = AppIcons.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(40.dp),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        FilledTonalButton(
                            onClick = picker.pickGallery,
                            colors = appTonalButtonColors(),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            IconLabelContent(AppIcons.Image, "Gallery")
                        }
                        OutlinedButton(
                            onClick = picker.takePhoto,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            IconLabelContent(AppIcons.PhotoCamera, "Camera")
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TextField(
                value = draft,
                onValueChange = {
                    draft = it
                    onDraftChange?.invoke(it)
                },
                placeholder = { Text("Note") },
                leadingIcon = {
                    Icon(
                        imageVector = AppIcons.Notes,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = if (draft.trim() != lastSent) {
                    {
                        IconButton(onClick = { commitNote() }) {
                            Icon(AppIcons.Check, contentDescription = "Save note")
                        }
                    }
                } else {
                    null
                },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged {
                        if (focused && !it.isFocused) commitNote()
                        focused = it.isFocused
                    },
            )
        }
    }
}

/**
 * Compact horizontal photo & note strip for IR remote screens so handheld buttons remain above the fold.
 */
@Composable
internal fun CompactItemMediaNoteStrip(
    imagePath: String?,
    note: String?,
    title: String,
    onTapImage: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cleanNote = note?.trim()?.takeIf { it.isNotEmpty() }
    if (imagePath.isNullOrBlank() && cleanNote == null) return

    val targetPx = with(LocalDensity.current) { 96.dp.roundToPx() }
    val bitmap = rememberItemImageBitmap(imagePath = imagePath, maxEdgePx = targetPx)
    if (bitmap == null && cleanNote == null) return

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = if (bitmap != null && cleanNote == null) onTapImage else onEdit)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (bitmap != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onTapImage),
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "$title photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                Icon(
                    imageVector = AppIcons.Notes,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp).size(18.dp),
                )
            }
            Text(
                text = cleanNote ?: "View photo",
                style = MaterialTheme.typography.bodyMedium,
                color = if (cleanNote != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onEdit,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Edit,
                    contentDescription = "Edit $title",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@Composable
internal fun FullScreenImageDialog(
    imagePath: String,
    title: String,
    onDismiss: () -> Unit,
    onEdit: (() -> Unit)? = null,
) {
    val bitmap = rememberItemImageBitmap(imagePath = imagePath, maxEdgePx = 1280)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .clickable(onClick = onDismiss),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "$title photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 72.dp),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 8.dp, end = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (onEdit != null) {
                        Surface(
                            onClick = {
                                onDismiss()
                                onEdit()
                            },
                            shape = CircleShape,
                            color = Color.White.copy(alpha = 0.14f),
                            contentColor = Color.White,
                        ) {
                            Icon(
                                imageVector = AppIcons.Edit,
                                contentDescription = "Edit",
                                modifier = Modifier.padding(10.dp).size(20.dp),
                            )
                        }
                    }
                    Surface(
                        onClick = onDismiss,
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.14f),
                        contentColor = Color.White,
                    ) {
                        Icon(
                            imageVector = AppIcons.Close,
                            contentDescription = "Close",
                            modifier = Modifier.padding(10.dp).size(20.dp),
                        )
                    }
                }
            }
        }
    }
}
