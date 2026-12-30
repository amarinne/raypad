package com.ez.flipperremote.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.widget.HomeScreenWidgetPinHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val TOAST_SUCCESS_MS = 1400L
private const val TOAST_ERROR_MS = 2400L

@Composable
fun AppScaffold(viewModel: MainViewModel) {
    val backStack by viewModel.backStack.collectAsState()
    val currentRoute = backStack.current
    val deviceListAnchor by viewModel.deviceListAnchor.collectAsState()
    val shortcutPermissionPrompt by viewModel.shortcutPermissionPrompt.collectAsState()

    val devicesListState = rememberLazyListState()
    val matchListState = rememberLazyListState()
    val settingsListState = rememberLazyListState()
    var lastDeviceAnchor by remember { mutableStateOf(deviceListAnchor) }

    LaunchedEffect(deviceListAnchor) {
        if (deviceListAnchor != lastDeviceAnchor) {
            lastDeviceAnchor = deviceListAnchor
            devicesListState.scrollToItem(0)
        }
    }

    val batchImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importExternalUris(uris)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importUriForSubGhzSlot(uri)
        } else {
            viewModel.devices.clearPendingSubGhzSlotImport()
        }
    }

    val matchImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.matchRecovery.importIrForMatching(uri)
    }

    val context = LocalContext.current
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) viewModel.devices.refreshBroadcastNotification()
    }
    var promptedNotifPermission by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel) {
        viewModel.devices.notificationPermissionRequests.collect {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !promptedNotifPermission &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                promptedNotifPermission = true
                runCatching { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }

    AppBackHandlerSlot(
        viewModel = viewModel,
        canPop = backStack.canPop,
        currentRoute = currentRoute,
    )

    shortcutPermissionPrompt?.let {
        AlertDialog(
            onDismissRequest = viewModel::dismissShortcutPermissionPrompt,
            title = { Text("Allow Home screen shortcuts") },
            text = {
                Text(
                    text = "Turn on Home screen shortcuts in RayPad permissions, then return here.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissShortcutPermissionPrompt) {
                    Text("Cancel")
                }
            },
            confirmButton = {
                FilledTonalButton(
                    onClick = {
                        viewModel.onOpeningShortcutPermissions()
                        runCatching {
                            context.startActivity(HomeScreenWidgetPinHelper.buildShortcutPermissionIntent(context))
                        }.onFailure {
                            viewModel.dismissShortcutPermissionPrompt()
                            viewModel.notifyError("Could not open app permissions")
                        }
                    },
                    colors = appTonalButtonColors(),
                ) {
                    Text("Open permissions")
                }
            },
        )
    }

    Scaffold(
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
            ) {
                AppToastSlot(viewModel = viewModel)
                AppPersistentNfcSlot(
                    viewModel = viewModel,
                    currentRoute = currentRoute,
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            AnimatedContent(
                targetState = backStack,
                contentKey = { it.current },
                transitionSpec = {
                    val forward = isForwardNavigation(initialState, targetState)
                    val transform = if (forward) {
                        (slideInHorizontally(animationSpec = tween(180, easing = FastOutSlowInEasing)) { it / 6 } +
                            fadeIn(tween(150))) togetherWith
                            fadeOut(tween(110))
                    } else {
                        fadeIn(tween(150)) togetherWith
                            (slideOutHorizontally(animationSpec = tween(170, easing = FastOutSlowInEasing)) { it / 6 } +
                                fadeOut(tween(110)))
                    }
                    transform using null
                },
                label = "route_transition",
            ) { stack ->
                val route = stack.current
                val isCurrentRoute = route == currentRoute
                when (route) {
                    AppRoute.Devices -> RemotesTab(
                        viewModel = viewModel,
                        listState = devicesListState,
                        onImportFile = {
                            runCatching { batchImportLauncher.launch(arrayOf("*/*")) }
                                .onFailure { viewModel.notifyError("No file picker available") }
                        },
                    )

                    is AppRoute.Remote -> RemoteRouteHost(
                        viewModel = viewModel,
                        itemId = route.itemId,
                        isCurrentRoute = isCurrentRoute,
                    )

                    is AppRoute.Card -> CardRouteHost(
                        viewModel = viewModel,
                        itemId = route.itemId,
                        isCurrentRoute = isCurrentRoute,
                    )

                    is AppRoute.RfidKey -> RfidKeyRouteHost(
                        viewModel = viewModel,
                        itemId = route.itemId,
                        isCurrentRoute = isCurrentRoute,
                    )

                    is AppRoute.FlipperKey -> FlipperKeyRouteHost(
                        viewModel = viewModel,
                        itemId = route.itemId,
                        isCurrentRoute = isCurrentRoute,
                    )

                    is AppRoute.Fob -> FobRouteHost(
                        viewModel = viewModel,
                        groupKey = route.groupKey,
                        isCurrentRoute = isCurrentRoute,
                        onLaunchImport = {
                            runCatching { importLauncher.launch(arrayOf("*/*")) }
                                .onFailure {
                                    viewModel.devices.consumePendingSubGhzSlotImport()
                                    viewModel.notifyError("No file picker available")
                                }
                        },
                    )

                    AppRoute.FindRemote -> IrdbCatalogScreen(
                        viewModel = viewModel,
                        onBack = viewModel::navigateBack,
                        isCurrentRoute = isCurrentRoute,
                    )

                    AppRoute.IdentifyRemote -> MatchTab(
                        viewModel = viewModel,
                        listState = matchListState,
                        onBack = viewModel::navigateBack,
                        onImportIrFile = {
                            runCatching { matchImportLauncher.launch(arrayOf("*/*")) }
                                .onFailure { viewModel.notifyError("No file picker available") }
                        },
                    )

                    AppRoute.ScanCard -> ScanCardRouteHost(viewModel = viewModel)

                    AppRoute.Repair -> RecoveryScreen(
                        viewModel = viewModel,
                        onBack = viewModel::navigateBack,
                    )

                    AppRoute.Settings -> ToolsTab(
                        viewModel = viewModel,
                        listState = settingsListState,
                        onBack = viewModel::navigateBack,
                    )
                }
            }
        }
    }

    AppSubGhzTemplateDialogSlot(viewModel = viewModel)
}

@Composable
private fun AppBackHandlerSlot(
    viewModel: MainViewModel,
    canPop: Boolean,
    currentRoute: AppRoute,
) {
    val hasPreviewFlow = remember(viewModel, currentRoute) {
        when (currentRoute) {
            AppRoute.FindRemote -> viewModel.catalog.irdbUi
                .map { it.previewEntry != null }
                .distinctUntilChanged()
            AppRoute.IdentifyRemote -> viewModel.matchRecovery.matchUi
                .map { it.previewEntry != null || it.pivotMode }
                .distinctUntilChanged()
            else -> null
        }
    }
    val hasNestedPreview = hasPreviewFlow?.collectAsState(initial = false)?.value ?: false
    BackHandler(enabled = canPop || hasNestedPreview) {
        viewModel.navigateBack()
    }
}

@Composable
private fun AppToastSlot(viewModel: MainViewModel) {
    var activeToast by remember { mutableStateOf<ActionFeedback?>(null) }
    LaunchedEffect(viewModel) {
        viewModel.messages.collectLatest { feedback ->
            activeToast = feedback
            delay(if (feedback.isSuccess) TOAST_SUCCESS_MS else TOAST_ERROR_MS)
            activeToast = null
        }
    }
    TransientToastHost(
        feedback = activeToast,
        onDismiss = { activeToast = null },
    )
}

@Composable
private fun AppPersistentNfcSlot(
    viewModel: MainViewModel,
    currentRoute: AppRoute,
) {
    val nfcState by viewModel.devices.nfcState.collectAsState()
    val nfcCapabilities by viewModel.devices.nfcCapabilities.collectAsState()
    val persistentNfc = resolvePersistentNfcBanner(
        nfcState = nfcState,
        rootOverrideActive = nfcCapabilities.rootOverrideActive,
        currentRoute = currentRoute,
    )
    PersistentNfcBarHost(
        banner = persistentNfc,
        onOpenCard = { cardId -> viewModel.openCardById(cardId) },
        onOpenSettings = viewModel::openSettings,
        onStopHce = viewModel.devices::stopNfcEmulation,
        onRestoreStock = viewModel.devices::restoreStockNfc,
    )
}

@Composable
private fun AppSubGhzTemplateDialogSlot(viewModel: MainViewModel) {
    val req by viewModel.devices.subGhzTemplateRequest.collectAsState()
    val activeReq = req ?: return
    val subGhzTemplates by viewModel.devices.subGhzTemplates.collectAsState()
    val allItems by viewModel.items.collectAsState()
    val standaloneSubItems by viewModel.devices.standaloneSubGhzItems.collectAsState()
    val allSubItems = remember(allItems) { allItems.filter { it.kind == ItemKind.SUB_GHZ } }
    SubGhzTemplateDialog(
        request = activeReq,
        templates = subGhzTemplates,
        allSubItems = allSubItems,
        standaloneSubItems = standaloneSubItems,
        presetRooms = viewModel.presetRooms,
        onDismiss = viewModel.devices::closeSubGhzTemplateDialog,
        onCreateRemote = viewModel.devices::createSubGhzRemoteFromTemplate,
        onCopyMap = { name, slots -> viewModel.devices.copySubGhzTemplateMapToClipboard(name, slots) },
        onCopyNames = viewModel.devices::copySubGhzExpectedNamesToClipboard,
        onShareMap = { name, slots -> viewModel.devices.exportSubGhzTemplateMap(name, slots) },
        onDeleteCustomTemplate = viewModel.devices::deleteCustomSubGhzTemplate,
    )
}

internal fun shouldSyncRemoteRoute(
    isCurrentRoute: Boolean,
    hasBackingItem: Boolean,
    hasMatchingActiveRemote: Boolean,
): Boolean = isCurrentRoute && hasBackingItem && !hasMatchingActiveRemote

internal fun resolveDisplayedRemoteDetail(
    itemId: String,
    activeRemote: ActiveRemoteDetail?,
    lastRendered: ActiveRemoteDetail?,
): ActiveRemoteDetail? =
    activeRemote?.takeIf { it.item.id == itemId } ?: lastRendered?.takeIf { it.item.id == itemId }

@Composable
private fun RemoteRouteHost(
    viewModel: MainViewModel,
    itemId: String,
    isCurrentRoute: Boolean,
) {
    val allItems by viewModel.items.collectAsState()
    val libraryLoaded by viewModel.initialLibraryLoaded.collectAsState()
    val backingItem = remember(allItems, itemId) { allItems.firstOrNull { it.id == itemId } }
    val activeRemote by viewModel.devices.activeRemote.collectAsState()
    val irTransport by viewModel.irTransportStatus.collectAsState()
    val irTxPulseCount by viewModel.irTxPulseCount.collectAsState()
    val matchingActive = activeRemote?.takeIf { it.item.id == itemId }
    val lastRenderedRef = remember(itemId) { arrayOfNulls<ActiveRemoteDetail>(1) }
    if (matchingActive != null) {
        lastRenderedRef[0] = matchingActive
    }
    val openRemote = resolveDisplayedRemoteDetail(itemId, activeRemote, lastRenderedRef[0])

    LaunchedEffect(itemId, isCurrentRoute, libraryLoaded, backingItem, matchingActive != null) {
        if (!isCurrentRoute) return@LaunchedEffect
        if (shouldSyncRemoteRoute(
                isCurrentRoute = isCurrentRoute,
                hasBackingItem = backingItem != null,
                hasMatchingActiveRemote = matchingActive != null,
            )
        ) {
            viewModel.syncActiveRemoteForRoute(itemId)
        } else if (backingItem == null && libraryLoaded) {
            viewModel.pruneOrphanedRoute(AppRoute.Remote(itemId))
        }
    }

    if (openRemote == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    RemoteDetailScreen(
        detail = openRemote,
        hasPhoneIr = irTransport.hasAnyReady,
        irTxPulseCount = irTxPulseCount,
        presetRooms = viewModel.presetRooms,
        onBack = viewModel::navigateBack,
        onTogglePin = { viewModel.devices.togglePin(openRemote.item) },
        onSaveEdit = { name, room, cat, note, imageChange ->
            viewModel.devices.saveItemEdit(openRemote.item, name, room, cat, note, imageChange)
        },
        onDelete = { viewModel.devices.deleteItem(openRemote.item) },
        onToggleRawList = viewModel.devices::toggleRemoteRawList,
        onStartHold = viewModel.devices::startSignalHold,
        onStopHold = viewModel.devices::stopSignalHold,
        onTapOnce = viewModel.devices::transmitSignalOnce,
        onUpdateAcState = { transform -> viewModel.devices.updateActiveRemoteAcState(transform = transform) },
        onSendAcState = viewModel.devices::sendActiveRemoteAcState,
        onSendToFlipper = { viewModel.sendItemToOfficialFlipper(openRemote.item) },
        onMatchCatalogs = { viewModel.matchRecovery.matchSavedItem(openRemote.item) },
        onPivotByButtons = { selected, role ->
            viewModel.matchRecovery.pivotFromSavedRemote(
                item = openRemote.item,
                selectedSignals = selected,
                sourceSignals = openRemote.signals,
                expectedRole = role,
            )
        },
        onOpenRecovery = { viewModel.matchRecovery.openRecoveryForItem(openRemote.item) },
        onAddHomescreenShortcut = { viewModel.requestPinItemWidget(openRemote.item) },
        onOpenSettings = viewModel::openSettings,
    )
}

@Composable
private fun CardRouteHost(
    viewModel: MainViewModel,
    itemId: String,
    isCurrentRoute: Boolean,
) {
    val allItems by viewModel.items.collectAsState()
    val libraryLoaded by viewModel.initialLibraryLoaded.collectAsState()
    val liveItem = remember(allItems, itemId) { allItems.firstOrNull { it.id == itemId } }
    val lastItemRef = remember(itemId) { arrayOfNulls<com.ez.flipperremote.model.SavedItem>(1) }
    if (liveItem != null) lastItemRef[0] = liveItem
    val item = liveItem ?: lastItemRef[0]
    LaunchedEffect(itemId, isCurrentRoute, libraryLoaded, liveItem == null) {
        if (isCurrentRoute && liveItem == null && libraryLoaded) {
            viewModel.pruneOrphanedRoute(AppRoute.Card(itemId))
        }
    }
    if (item == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    val nfcCards by viewModel.devices.nfcCards.collectAsState()
    val card = remember(nfcCards, itemId) { nfcCards.firstOrNull { it.id == itemId } }
    val nfcState by viewModel.devices.nfcState.collectAsState()
    val nfcCapabilities by viewModel.devices.nfcCapabilities.collectAsState()
    val officialStatus by viewModel.officialStatus.collectAsState()
    val nfcBusy by viewModel.devices.nfcBusy.collectAsState()
    val nfcTransitionStage by viewModel.devices.nfcTransitionStage.collectAsState()
    val hasSu = nfcCapabilities.hasSuBinary || officialStatus.hasSuBinary
    CardDetailScreen(
        item = item,
        card = card,
        nfcState = nfcState,
        capabilities = nfcCapabilities,
        hasSu = hasSu,
        busy = nfcBusy,
        busyStage = nfcTransitionStage,
        presetRooms = viewModel.presetRooms,
        onBack = viewModel::navigateBack,
        onTogglePin = { viewModel.devices.togglePin(item) },
        onSaveEdit = { name, room, cat, note, imageChange ->
            viewModel.devices.saveItemEdit(item, name, room, cat, note, imageChange)
        },
        onStartRootUid = { card?.let(viewModel.devices::startRootUid) },
        onStartHce = { card?.let(viewModel.devices::startHce) },
        onStop = viewModel.devices::stopNfcEmulation,
        onRestoreStock = viewModel.devices::restoreStockNfc,
        onDismissError = viewModel.devices::dismissNfcError,
        onSendToFlipper = { viewModel.sendItemToOfficialFlipper(item) },
        onDelete = { viewModel.devices.deleteItem(item) },
        onCopyUid = viewModel::notifyCopied,
    )
}

@Composable
private fun RfidKeyRouteHost(
    viewModel: MainViewModel,
    itemId: String,
    isCurrentRoute: Boolean,
) {
    val allItems by viewModel.items.collectAsState()
    val libraryLoaded by viewModel.initialLibraryLoaded.collectAsState()
    val liveItem = remember(allItems, itemId) { allItems.firstOrNull { it.id == itemId } }
    val lastItemRef = remember(itemId) { arrayOfNulls<com.ez.flipperremote.model.SavedItem>(1) }
    if (liveItem != null) lastItemRef[0] = liveItem
    val item = liveItem ?: lastItemRef[0]
    LaunchedEffect(itemId, isCurrentRoute, libraryLoaded, liveItem == null) {
        if (isCurrentRoute && liveItem == null && libraryLoaded) {
            viewModel.pruneOrphanedRoute(AppRoute.RfidKey(itemId))
        }
    }
    if (item == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    val rfidKeys by viewModel.devices.rfidKeys.collectAsState()
    val rfid = remember(rfidKeys, itemId) { rfidKeys.firstOrNull { it.id == itemId } }
    RfidKeyDetailScreen(
        item = item,
        rfid = rfid,
        presetRooms = viewModel.presetRooms,
        onBack = viewModel::navigateBack,
        onTogglePin = { viewModel.devices.togglePin(item) },
        onSaveEdit = { name, room, cat, note, imageChange ->
            viewModel.devices.saveItemEdit(item, name, room, cat, note, imageChange)
        },
        onSendToFlipper = { viewModel.sendItemToOfficialFlipper(item) },
        onCopyId = viewModel::notifyCopied,
        onDelete = { viewModel.devices.deleteItem(item) },
    )
}

@Composable
private fun FlipperKeyRouteHost(
    viewModel: MainViewModel,
    itemId: String,
    isCurrentRoute: Boolean,
) {
    val allItems by viewModel.items.collectAsState()
    val libraryLoaded by viewModel.initialLibraryLoaded.collectAsState()
    val liveItem = remember(allItems, itemId) { allItems.firstOrNull { it.id == itemId } }
    val lastItemRef = remember(itemId) { arrayOfNulls<com.ez.flipperremote.model.SavedItem>(1) }
    if (liveItem != null) lastItemRef[0] = liveItem
    val item = liveItem ?: lastItemRef[0]
    LaunchedEffect(itemId, isCurrentRoute, libraryLoaded, liveItem == null) {
        if (isCurrentRoute && liveItem == null && libraryLoaded) {
            viewModel.pruneOrphanedRoute(AppRoute.FlipperKey(itemId))
        }
    }
    if (item == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    val subGhzGroups by viewModel.devices.subGhzGroups.collectAsState()
    FlipperKeyDetailScreen(
        item = item,
        existingGroups = subGhzGroups,
        presetRooms = viewModel.presetRooms,
        onBack = viewModel::navigateBack,
        onTogglePin = { viewModel.devices.togglePin(item) },
        onSaveEdit = { name, room, cat, note, imageChange ->
            viewModel.devices.saveItemEdit(item, name, room, cat, note, imageChange)
        },
        onSendToFlipper = { viewModel.sendItemToOfficialFlipper(item) },
        onMergeIntoGroup = { grp -> viewModel.devices.mergeSubGhzItemIntoGroup(item, grp) },
        onCreateGroup = { newName -> viewModel.devices.mergeSubGhzItemIntoNewGroup(item, newName) },
        onDelete = { viewModel.devices.deleteItem(item) },
    )
}

@Composable
private fun FobRouteHost(
    viewModel: MainViewModel,
    groupKey: String,
    isCurrentRoute: Boolean,
    onLaunchImport: () -> Unit,
) {
    val allItems by viewModel.items.collectAsState()
    val libraryLoaded by viewModel.initialLibraryLoaded.collectAsState()
    val subGhzGroups by viewModel.devices.subGhzGroups.collectAsState()
    val standaloneSubItems by viewModel.devices.standaloneSubGhzItems.collectAsState()
    val officialStatus by viewModel.officialStatus.collectAsState()
    val allSubItems = remember(allItems) { allItems.filter { it.kind == ItemKind.SUB_GHZ } }
    val liveGroup = remember(subGhzGroups, groupKey) { subGhzGroups.firstOrNull { it.groupKey == groupKey } }
    val lastGroupRef = remember(groupKey) { arrayOfNulls<com.ez.flipperremote.subghz.SubGhzRemoteGroup>(1) }
    if (liveGroup != null) lastGroupRef[0] = liveGroup
    val openGroup = liveGroup ?: lastGroupRef[0]
    LaunchedEffect(groupKey, isCurrentRoute, libraryLoaded, liveGroup == null) {
        if (isCurrentRoute && liveGroup == null && libraryLoaded) {
            viewModel.pruneOrphanedRoute(AppRoute.Fob(groupKey))
        }
    }
    if (openGroup == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    SubGhzRemoteDetailScreen(
        group = openGroup,
        standaloneSubItems = standaloneSubItems,
        allSubItems = allSubItems,
        presetRooms = viewModel.presetRooms,
        canPullFromFlipper = officialStatus.isInstalled && officialStatus.hasSuBinary,
        onBack = viewModel::navigateBack,
        onTogglePin = { viewModel.devices.toggleSubGhzGroupPin(openGroup) },
        onSaveEdit = { name, room, note, imageChange ->
            viewModel.devices.saveSubGhzGroupEdit(openGroup, name, room, note, imageChange)
        },
        onDeleteGroup = { viewModel.devices.deleteSubGhzGroup(openGroup) },
        onSendButton = viewModel::sendItemToOfficialFlipper,
        onRenameButton = viewModel.devices::renameSubGhzButton,
        onMergeKeyIntoGroup = { key -> viewModel.devices.mergeSubGhzItemIntoGroup(key, openGroup) },
        onAssignKeyToSlot = { key, slotLabel -> viewModel.devices.assignItemToSubGhzSlot(key, openGroup, slotLabel) },
        onImportKeyForSlot = { slotLabel ->
            viewModel.devices.prepareSubGhzSlotImport(openGroup.displayName, slotLabel)
            onLaunchImport()
        },
        onPullFromFlipper = viewModel::pullKeysFromOfficialFlipperRoot,
        onRemoveKeyFromGroup = { key -> viewModel.devices.removeSubGhzItemFromGroup(key, openGroup) },
        onDeleteButton = viewModel.devices::deleteItem,
        onCopySubRemMap = { viewModel.devices.copySubGhzGroupMapToClipboard(openGroup) },
        onExportSubRemMap = { viewModel.devices.exportSubGhzGroupMap(openGroup) },
        onCopyAsNewRemote = { viewModel.devices.openSubGhzTemplateFromGroup(openGroup) },
        onSaveAsTemplate = { tplName -> viewModel.devices.saveGroupAsSubGhzTemplate(openGroup, tplName) },
        onAddHomescreenShortcut = { viewModel.requestPinSubGhzGroupWidget(openGroup) },
    )
}

@Composable
private fun ScanCardRouteHost(viewModel: MainViewModel) {
    val isNfcScanning by viewModel.devices.isNfcScanning.collectAsState()
    val nfcCapabilities by viewModel.devices.nfcCapabilities.collectAsState()
    ScanCardScreen(
        isScanning = isNfcScanning,
        capabilities = nfcCapabilities,
        onBack = viewModel::navigateBack,
        onToggleScan = viewModel.devices::toggleNfcScan,
    )
}

@Composable
private fun TransientToastHost(
    feedback: ActionFeedback?,
    onDismiss: () -> Unit,
) {
    AnimatedVisibility(
        visible = feedback != null,
        enter = fadeIn(tween(120)) + expandVertically(tween(140)),
        exit = fadeOut(tween(110)) + shrinkVertically(tween(130)),
    ) {
        feedback?.let { active ->
            val isSuccess = active.isSuccess
            Surface(
                onClick = onDismiss,
                shape = RoundedCornerShape(14.dp),
                color = if (isSuccess) {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                } else {
                    MaterialTheme.colorScheme.errorContainer
                },
                contentColor = if (isSuccess) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onErrorContainer
                },
                border = BorderStroke(
                    1.dp,
                    if (isSuccess) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PixelDrawableBadge(
                        drawableRes = if (isSuccess) {
                            R.drawable.ic_dolphin_fingerguns
                        } else {
                            R.drawable.ic_dolphin_reject
                        },
                        contentDescription = if (isSuccess) "Action succeeded" else "Action failed",
                        size = 28.dp,
                        cornerRadius = 7.dp,
                    )
                    Text(
                        text = active.message,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PersistentNfcBarHost(
    banner: PersistentNfcBanner,
    onOpenCard: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onStopHce: () -> Unit,
    onRestoreStock: () -> Unit,
) {
    AnimatedVisibility(
        visible = banner != PersistentNfcBanner.None,
        enter = fadeIn(tween(140)) + expandVertically(tween(160)),
        exit = fadeOut(tween(120)) + shrinkVertically(tween(140)),
    ) {
        val barSpec: Triple<Pair<String, String>, Pair<Color, Color>, Pair<String, Pair<() -> Unit, () -> Unit>>>? =
            when (banner) {
                PersistentNfcBanner.None -> null

                is PersistentNfcBanner.ActiveRootUid -> Triple(
                    "Broadcasting · ${banner.state.card.title}" to "Hold to reader",
                    MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary,
                    "Stop" to ({ onOpenCard(banner.state.card.id) } to onRestoreStock),
                )

                is PersistentNfcBanner.ActiveHce -> Triple(
                    "Broadcasting · ${banner.state.card.title}" to "Hold to reader",
                    MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.secondary,
                    "Stop" to ({ onOpenCard(banner.state.card.id) } to onStopHce),
                )

                PersistentNfcBanner.OrphanRootOverride -> Triple(
                    "Broadcasting" to "Hold to reader",
                    MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary,
                    "Stop" to (onOpenSettings to onRestoreStock),
                )
            }

        barSpec?.let { (labels, colors, actions) ->
            val (title, subtitle) = labels
            val (containerColor, borderColor) = colors
            val (buttonText, callbacks) = actions
            val (onTapBar, onTapButton) = callbacks
            Surface(
                onClick = onTapBar,
                shape = RoundedCornerShape(14.dp),
                color = containerColor,
                border = BorderStroke(1.dp, borderColor.copy(alpha = 0.55f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(onClick = onTapButton, colors = appTonalButtonColors()) {
                        Text(buttonText)
                    }
                }
            }
        }
    }
}
