package com.ez.flipperremote.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ez.flipperremote.R
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.NfcBroadcastNotifier
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcCapabilities
import com.ez.flipperremote.nfc.PhoneNfcState

@Composable
fun CardDetailScreen(
    item: SavedItem,
    card: NfcCardProfile?,
    nfcState: PhoneNfcState,
    capabilities: PhoneNfcCapabilities,
    hasSu: Boolean,
    busy: Boolean,
    busyStage: String? = null,
    presetRooms: List<String>,
    onBack: () -> Unit,
    onTogglePin: () -> Unit,
    onSaveEdit: (displayName: String?, room: String?, category: DeviceCategory?, note: String?, imageChange: PendingImageChange) -> Unit,
    onStartRootUid: () -> Unit,
    onStartHce: () -> Unit,
    onStop: () -> Unit,
    onRestoreStock: () -> Unit,
    onDismissError: () -> Unit,
    onSendToFlipper: () -> Unit,
    onDelete: () -> Unit,
    onCopyUid: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var notifCheckTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) notifCheckTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var inlineDraftNote by remember(item.id, item.note) { mutableStateOf(item.note) }
    val title = remember(item.title, item.category) {
        RemoteDisplayFormat.displayTitle(item.title, item.category)
    }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showFullImage by remember { mutableStateOf(false) }
    var showModeSheet by remember { mutableStateOf(false) }
    var userChosenMode by remember(item.id) { mutableStateOf<NfcCardEmulationMode?>(null) }
    var pendingAction by remember(item.id) { mutableStateOf<PendingNfcAction?>(null) }
    var deleting by remember(item.id) { mutableStateOf(false) }
    val currentOnDelete by rememberUpdatedState(onDelete)

    LaunchedEffect(busy) {
        if (!busy) pendingAction = null
    }
    LaunchedEffect(deleting) {
        if (deleting) currentOnDelete()
    }

    val isActiveRoot = nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == item.id
    val isActiveHce = nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == item.id
    val canPostNotifications = remember(notifCheckTick, isActiveRoot, isActiveHce) {
        NfcBroadcastNotifier.canPostNotifications(context)
    }
    val effectiveMode = when {
        isActiveRoot -> NfcCardEmulationMode.Broadcast
        isActiveHce -> NfcCardEmulationMode.Hce
        userChosenMode != null -> userChosenMode!!
        else -> resolveDefaultNfcCardMode(hasSu = hasSu, hasEmbeddedNdef = card?.hasEmbeddedNdef == true)
    }

    fun triggerModeAction(mode: NfcCardEmulationMode, stopping: Boolean, action: () -> Unit) {
        pendingAction = PendingNfcAction(mode = mode, stopping = stopping)
        action()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            val sub = buildList {
                item.room?.let(::add)
                card?.deviceType?.let(::add)
            }.joinToString(" · ")
            ItemDetailTopBar(
                title = title,
                subtitle = sub.ifEmpty { null },
                isPinned = item.isPinned,
                onBack = onBack,
                onTogglePin = onTogglePin,
                onEdit = {
                    focusManager.clearFocus()
                    showEditSheet = true
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // NFC restarts during root transitions and loads async on cold start; hide until settled.
            if (shouldShowNfcHardwareAbsentBanner(capabilities, busy)) {
                item(key = "nfc_absent") {
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Text("No NFC hardware", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else if (shouldShowNfcDisabledBanner(capabilities, busy)) {
                item(key = "nfc_off") {
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("NFC off", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            OutlinedButton(onClick = { openAndroidNfcSettings(context, payment = false) }) {
                                Text("Enable")
                            }
                        }
                    }
                }
            }

            if ((isActiveRoot || isActiveHce) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !canPostNotifications
            ) {
                item(key = "notif_off") {
                    HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Notifications off", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("Lock-screen Stop card hidden", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            OutlinedButton(
                                onClick = {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    runCatching { context.startActivity(intent) }
                                },
                            ) {
                                Text("Enable")
                            }
                        }
                    }
                }
            }

            item(key = "hero") {
                CardDetailHeroCard(
                    title = title,
                    item = item,
                    card = card,
                    nfcState = nfcState,
                    capabilities = capabilities,
                    isActiveRoot = isActiveRoot,
                    isActiveHce = isActiveHce,
                    selectedMode = effectiveMode,
                    hasSu = hasSu,
                    busy = busy,
                    busyStage = busyStage,
                    pendingAction = pendingAction,
                    onPrimaryTap = {
                        when {
                            isActiveRoot -> triggerModeAction(NfcCardEmulationMode.Broadcast, stopping = true, action = onRestoreStock)
                            isActiveHce -> triggerModeAction(NfcCardEmulationMode.Hce, stopping = true, action = onStop)
                            effectiveMode == NfcCardEmulationMode.Broadcast ->
                                triggerModeAction(NfcCardEmulationMode.Broadcast, stopping = false, action = onStartRootUid)
                            else -> triggerModeAction(NfcCardEmulationMode.Hce, stopping = false, action = onStartHce)
                        }
                    },
                    onOpenModes = { showModeSheet = true },
                    onSendToFlipper = onSendToFlipper,
                    onDismissError = onDismissError,
                    onCopyUid = onCopyUid,
                )
            }

            if (hasSu && capabilities.rootOverrideActive && !isActiveRoot) {
                item(key = "restore_orphan") {
                    SegmentedRowSurface(index = 0, count = 1, onClick = onRestoreStock) {
                        Icon(AppIcons.Stop, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Stop broadcast", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                            Text("Another card active", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            item(key = "info") {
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
    }

    if (showModeSheet) {
        NfcModeSheet(
            hasSu = hasSu,
            selectedMode = effectiveMode,
            isActiveRoot = isActiveRoot,
            isActiveHce = isActiveHce,
            onSelectBroadcast = {
                userChosenMode = NfcCardEmulationMode.Broadcast
                showModeSheet = false
                if (!isActiveRoot && !busy) {
                    triggerModeAction(NfcCardEmulationMode.Broadcast, stopping = false, action = onStartRootUid)
                }
            },
            onSelectHce = {
                userChosenMode = NfcCardEmulationMode.Hce
                showModeSheet = false
                if (!isActiveHce && !busy) {
                    triggerModeAction(NfcCardEmulationMode.Hce, stopping = false, action = onStartHce)
                }
            },
            onSelectFlipper = {
                showModeSheet = false
                onSendToFlipper()
            },
            onDismiss = { showModeSheet = false },
        )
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
private fun CardDetailHeroCard(
    title: String,
    item: SavedItem,
    card: NfcCardProfile?,
    nfcState: PhoneNfcState,
    capabilities: PhoneNfcCapabilities,
    isActiveRoot: Boolean,
    isActiveHce: Boolean,
    selectedMode: NfcCardEmulationMode,
    hasSu: Boolean,
    busy: Boolean,
    busyStage: String?,
    pendingAction: PendingNfcAction?,
    onPrimaryTap: () -> Unit,
    onOpenModes: () -> Unit,
    onSendToFlipper: () -> Unit,
    onDismissError: () -> Unit,
    onCopyUid: (String) -> Unit,
) {
    val context = LocalContext.current
    val activeBorder = when {
        isActiveRoot -> MaterialTheme.colorScheme.primary
        isActiveHce -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    HeroPanel(borderColor = activeBorder) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PixelCategoryBadge(
                category = DeviceCategory.NFC,
                size = 40.dp,
                cornerRadius = 10.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = card?.uidHex ?: item.subtitleDetail.ifBlank { "NFC card" },
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
                val statusText = when {
                    isActiveRoot -> "Broadcasting · Hold to reader"
                    isActiveHce && nfcState is PhoneNfcState.EmulatingHce -> {
                        val taps = nfcState.tapCount
                        "HCE on · $taps tap${if (taps == 1) "" else "s"}"
                    }
                    card != null -> buildList {
                        card.atqaHex?.let { add("ATQA $it") }
                        card.sakHex?.let { add("SAK $it") }
                        if (card.hasEmbeddedNdef) add("NDEF")
                    }.joinToString(" · ")
                    else -> item.fileName
                }
                if (statusText.isNotEmpty()) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            isActiveRoot -> MaterialTheme.colorScheme.primary
                            isActiveHce -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            if (card != null) {
                IconButton(
                    onClick = {
                        copyToClipboard(context, title, card.uidHex)
                        onCopyUid("Copied UID")
                    },
                ) {
                    Icon(AppIcons.ContentCopy, contentDescription = "Copy UID")
                }
            }
        }

        if (card != null) {
            SplitBroadcastButton(
                selectedMode = selectedMode,
                isActiveRoot = isActiveRoot,
                isActiveHce = isActiveHce,
                hasSu = hasSu,
                hasEmbeddedNdef = card.hasEmbeddedNdef,
                enabled = !capabilities.isLoaded || capabilities.hasNfcHardware,
                busy = busy,
                busyStage = busyStage,
                pendingAction = pendingAction,
                onPrimaryTap = onPrimaryTap,
                onOpenModes = onOpenModes,
            )
        } else {
            Button(
                onClick = onSendToFlipper,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                IconLabelContent(AppIcons.OpenInNew, "Open in Flipper", iconSize = 18.dp, gap = 8.dp)
            }
        }

        if (nfcState is PhoneNfcState.Error) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PixelDrawableBadge(
                    drawableRes = R.drawable.ic_dolphin_reject,
                    contentDescription = null,
                    size = 28.dp,
                    cornerRadius = 8.dp,
                )
                Text(
                    text = nfcState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismissError) {
                    Text("Dismiss")
                }
            }
        }

        if (isActiveHce && capabilities.offHostWalletBlockingHce != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${capabilities.offHostWalletBlockingHce} blocks HCE.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                OutlinedButton(onClick = { openAndroidNfcSettings(context, payment = true) }) {
                    Text("NFC Settings")
                }
            }
        }
    }
}

internal fun shouldShowNfcHardwareAbsentBanner(
    capabilities: PhoneNfcCapabilities,
    busy: Boolean,
): Boolean = capabilities.isLoaded && !busy && !capabilities.hasNfcHardware

internal fun shouldShowNfcDisabledBanner(
    capabilities: PhoneNfcCapabilities,
    busy: Boolean,
): Boolean = capabilities.isLoaded && !busy && capabilities.hasNfcHardware && !capabilities.isNfcEnabled

internal enum class NfcCardEmulationMode {
    Broadcast,
    Hce,
}

internal fun resolveDefaultNfcCardMode(
    hasSu: Boolean,
    hasEmbeddedNdef: Boolean,
): NfcCardEmulationMode = when {
    hasSu -> NfcCardEmulationMode.Broadcast
    hasEmbeddedNdef -> NfcCardEmulationMode.Hce
    else -> NfcCardEmulationMode.Hce
}

private data class PendingNfcAction(val mode: NfcCardEmulationMode, val stopping: Boolean)

private val SplitButtonHeight = 52.dp

/** Full-width split primary CTA with attached mode chevron; start, stop, and progress keep one footprint. */
@Composable
private fun SplitBroadcastButton(
    selectedMode: NfcCardEmulationMode,
    isActiveRoot: Boolean,
    isActiveHce: Boolean,
    hasSu: Boolean,
    hasEmbeddedNdef: Boolean,
    enabled: Boolean = true,
    busy: Boolean,
    busyStage: String?,
    pendingAction: PendingNfcAction?,
    onPrimaryTap: () -> Unit,
    onOpenModes: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isActive = isActiveRoot || isActiveHce
    val isProminent = selectedMode == NfcCardEmulationMode.Broadcast || hasEmbeddedNdef
    val container = when {
        isActive -> scheme.secondary
        isProminent -> scheme.primary
        else -> scheme.surfaceContainerHigh
    }
    val content = when {
        isActive -> scheme.onSecondary
        isProminent -> scheme.onPrimary
        else -> scheme.onSurface
    }
    val border = if (isActive || isProminent) null else BorderStroke(1.dp, scheme.outline)
    val label = when {
        busy -> busyStage ?: if (pendingAction?.stopping == true) "Stopping" else "Starting"
        isActiveRoot -> "Stop"
        isActiveHce -> "Stop HCE"
        selectedMode == NfcCardEmulationMode.Broadcast -> "Broadcast"
        hasEmbeddedNdef -> "HCE"
        else -> "Emulate HCE"
    }
    val showRootBadge = !busy && !isActive && selectedMode == NfcCardEmulationMode.Broadcast && !hasSu
    val showLeadingIcon = busy || isActive || selectedMode == NfcCardEmulationMode.Broadcast || hasEmbeddedNdef

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(SplitButtonHeight),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onPrimaryTap,
            enabled = enabled && !busy,
            shape = RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp, topEnd = 6.dp, bottomEnd = 6.dp),
            color = container,
            contentColor = content,
            border = border,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                if (showLeadingIcon) {
                    Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = content, strokeWidth = 2.dp)
                        } else {
                            Icon(
                                imageVector = if (isActive) AppIcons.Stop else AppIcons.Nfc,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showRootBadge) {
                    RootTag(color = content)
                }
            }
        }
        Surface(
            onClick = onOpenModes,
            enabled = !busy,
            shape = RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 14.dp, bottomEnd = 14.dp),
            color = container,
            contentColor = content,
            border = border,
            modifier = Modifier
                .width(50.dp)
                .fillMaxHeight(),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = AppIcons.KeyboardArrowDown,
                    contentDescription = "NFC modes",
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun RootTag(color: Color, label: String = "Root") {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = color,
        maxLines = 1,
        modifier = Modifier
            .border(1.dp, color.copy(alpha = color.alpha * 0.6f), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp),
    )
}

@Composable
private fun NfcModeSheet(
    hasSu: Boolean,
    selectedMode: NfcCardEmulationMode,
    isActiveRoot: Boolean,
    isActiveHce: Boolean,
    onSelectBroadcast: () -> Unit,
    onSelectHce: () -> Unit,
    onSelectFlipper: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "NFC modes",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            ModeSheetRow(
                icon = AppIcons.Nfc,
                iconTint = scheme.primary,
                title = "Broadcast",
                tag = "Root",
                tagColor = if (hasSu) scheme.primary else scheme.onSurfaceVariant,
                statusLabel = when {
                    isActiveRoot -> "Active"
                    selectedMode == NfcCardEmulationMode.Broadcast -> "Default"
                    else -> null
                },
                statusColor = if (isActiveRoot) scheme.secondary else scheme.primary,
                selected = isActiveRoot || selectedMode == NfcCardEmulationMode.Broadcast,
                description = "Door and elevator readers that only check the UID.",
                onClick = onSelectBroadcast,
            )
            ModeSheetRow(
                icon = AppIcons.Nfc,
                iconTint = scheme.secondary,
                title = "HCE",
                tag = null,
                tagColor = scheme.onSurfaceVariant,
                statusLabel = when {
                    isActiveHce -> "Active"
                    selectedMode == NfcCardEmulationMode.Hce -> "Default"
                    else -> null
                },
                statusColor = scheme.secondary,
                selected = isActiveHce || selectedMode == NfcCardEmulationMode.Hce,
                description = "Sharing links, contacts, or Wi-Fi as an NDEF tag.",
                onClick = onSelectHce,
            )
            ModeSheetRow(
                icon = AppIcons.OpenInNew,
                iconTint = scheme.onSurfaceVariant,
                title = "Open in Flipper",
                tag = null,
                tagColor = scheme.onSurfaceVariant,
                statusLabel = null,
                statusColor = scheme.onSurfaceVariant,
                selected = false,
                description = "Encrypted cards and readers that check card memory.",
                onClick = onSelectFlipper,
            )
        }
    }
}

@Composable
private fun ModeSheetRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    tag: String?,
    tagColor: Color,
    statusLabel: String?,
    statusColor: Color,
    selected: Boolean,
    description: String,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) statusColor.copy(alpha = 0.08f) else scheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) statusColor.copy(alpha = 0.5f) else scheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (tag != null) {
                        RootTag(color = tagColor, label = tag)
                    }
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (statusLabel != null) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
            }
        }
    }
}

@Composable
fun ScanCardScreen(
    isScanning: Boolean,
    capabilities: PhoneNfcCapabilities,
    onBack: () -> Unit,
    onToggleScan: () -> Unit,
) {
    val context = LocalContext.current
    var showFrequencyHint by remember { mutableStateOf(false) }
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { AppTopBar(title = "Scan NFC", onBack = onBack) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HeroPanel(
                containerColor = if (isScanning) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                borderColor = if (isScanning) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outlineVariant,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PixelCategoryBadge(category = DeviceCategory.NFC, size = 42.dp, cornerRadius = 10.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isScanning) "Hold card to back" else "13.56 MHz NFC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    IconButton(onClick = { showFrequencyHint = true }) {
                        Icon(
                            imageVector = AppIcons.HelpOutline,
                            contentDescription = "Card not detected?",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isScanning) {
                    AppLinearProgress(color = MaterialTheme.colorScheme.secondary)
                }
                if (capabilities.isLoaded && !capabilities.hasNfcHardware) {
                    Text(
                        text = "No NFC hardware on this device",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (capabilities.isLoaded && !capabilities.isNfcEnabled) {
                    Button(
                        onClick = { openAndroidNfcSettings(context, payment = false) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        IconLabelContent(AppIcons.Settings, "Enable", iconSize = 18.dp, gap = 8.dp)
                    }
                } else {
                    Button(
                        onClick = onToggleScan,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = if (isScanning) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                    ) {
                        IconLabelContent(
                            icon = if (isScanning) AppIcons.Stop else AppIcons.Sensors,
                            label = if (isScanning) "Stop" else "Scan",
                            iconSize = 18.dp,
                            gap = 8.dp,
                        )
                    }
                }
            }
        }
    }
    if (showFrequencyHint) {
        AlertDialog(
            onDismissRequest = { showFrequencyHint = false },
            title = { Text("Card not detected?") },
            text = {
                Text("Phones only read 13.56 MHz NFC cards. Unreadable cards are typically 125 kHz RFID and need an external reader such as a Flipper Zero.")
            },
            confirmButton = {
                TextButton(onClick = { showFrequencyHint = false }) { Text("Close") }
            },
        )
    }
}
