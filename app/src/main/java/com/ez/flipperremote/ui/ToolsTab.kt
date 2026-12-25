package com.ez.flipperremote.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import com.ez.flipperremote.BuildConfig
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.VibrationConfig
import com.ez.flipperremote.VibrationStyle
import com.ez.flipperremote.flipper.OfficialFlipperStatus
import com.ez.flipperremote.ir.external.IrOutputMode
import com.ez.flipperremote.ir.external.IrTransportStatus
import com.ez.flipperremote.ir.external.WifiHubConfig
import com.ez.flipperremote.ir.external.WifiHubType
import com.ez.flipperremote.tile.LockScreenShortcutStatus
import com.ez.flipperremote.ui.theme.AppThemeMode

@Composable
fun ToolsTab(
    viewModel: MainViewModel,
    listState: LazyListState = rememberLazyListState(),
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val official by viewModel.officialStatus.collectAsState()
    val nfcCapabilities by viewModel.devices.nfcCapabilities.collectAsState()
    val keepIsoDepSak by viewModel.devices.keepIsoDepSak.collectAsState()
    val nfcBusy by viewModel.devices.nfcBusy.collectAsState()
    val pullBusy by viewModel.pullBusy.collectAsState()
    val miRemoteCanImport by viewModel.miRemoteCanImport.collectAsState()
    val miImportBusy by viewModel.miImportBusy.collectAsState()
    val rootRequestBusy by viewModel.rootRequestBusy.collectAsState()
    val backupBusy by viewModel.backupBusy.collectAsState()
    val themeMode by viewModel.themeMode.collectAsState()
    val activeAppIcon by viewModel.activeAppIcon.collectAsState()
    val deviceListNavMode by viewModel.deviceListNavMode.collectAsState()
    val deviceQuickNavPosition by viewModel.deviceQuickNavPosition.collectAsState()
    val deviceDockPosition by viewModel.deviceDockPosition.collectAsState()
    val deviceListAnchor by viewModel.deviceListAnchor.collectAsState()
    val lockScreenShortcut by viewModel.lockScreenShortcut.collectAsState()
    val lockScreenShortcutBusy by viewModel.lockScreenShortcutBusy.collectAsState()
    val irTransport by viewModel.irTransportStatus.collectAsState()
    val irHubDiscoverBusy by viewModel.irHubDiscoverBusy.collectAsState()
    val vibrationConfig by viewModel.vibrationConfig.collectAsState()
    val catalogTotalCount by viewModel.catalog.catalogTotalCount.collectAsState()
    val catalogCachedCount by viewModel.catalog.catalogCachedCount.collectAsState()

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) viewModel.exportBackupToUri(uri)
    }
    val restoreBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.restoreBackupFromUri(uri)
    }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onBluetoothPermissionResult(granted)
    }
    val requestBluetoothPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            viewModel.refreshIrTransportStatus()
        }
    }

    val hasSu = nfcCapabilities.hasSuBinary || official.hasSuBinary

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { AppTopBar(title = "Settings", onBack = onBack) },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
        ) {
            item(key = "remote_hdr") { SectionHeading(title = "Remote") }
            item(key = "ir_output_row") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ToolsIrOutputPanel(
                        index = 0,
                        count = 2,
                        status = irTransport,
                        discoverBusy = irHubDiscoverBusy,
                        onSelectMode = { mode ->
                            viewModel.setIrOutputMode(mode)
                            if (mode == IrOutputMode.FLIPPER_BLE && !irTransport.flipperBleHasPermission) {
                                requestBluetoothPermission()
                            }
                        },
                        onRefresh = viewModel::refreshIrTransportStatus,
                        onRequestBluetoothPermission = requestBluetoothPermission,
                        onRequestUsbPermission = viewModel::requestUsbIrPermission,
                        onSaveWifiHub = viewModel::setWifiHubConfig,
                        onDiscoverBroadLink = viewModel::discoverBroadLinkHub,
                        onTestPulse = viewModel::testIrOutput,
                    )
                }
            }
            item(key = "feedback_haptics") {
                Box(modifier = Modifier.padding(bottom = 4.dp)) {
                    ToolsVibrationPanel(
                        index = 1,
                        count = 2,
                        config = vibrationConfig,
                        onSetEnabled = viewModel::setVibrationEnabled,
                        onSelectStyle = viewModel::setVibrationStyle,
                        onDurationChange = { ms, preview -> viewModel.setVibrationDurationMs(ms, preview) },
                        onAmplitudeChange = { amp, preview -> viewModel.setVibrationAmplitude(amp, preview) },
                        onTest = viewModel::testVibration,
                    )
                }
            }

            item(key = "interface_hdr") { SectionHeading(title = "Interface") }
            item(key = "theme_picker") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ToolsThemePanel(
                        index = 0,
                        count = 3,
                        themeMode = themeMode,
                        onSelectThemeMode = viewModel::setThemeMode,
                    )
                }
            }
            item(key = "icon_picker") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ToolsAppIconRow(
                        index = 1,
                        count = 3,
                        activeAppIcon = activeAppIcon,
                        onSelectAppIcon = viewModel::selectAppIcon,
                    )
                }
            }
            item(key = "list_mode_picker") {
                Box(modifier = Modifier.padding(bottom = 4.dp)) {
                    ToolsDeviceListPanel(
                        index = 2,
                        count = 3,
                        navMode = deviceListNavMode,
                        quickNavPosition = deviceQuickNavPosition,
                        dockPosition = deviceDockPosition,
                        listAnchor = deviceListAnchor,
                        onNavMode = viewModel::setDeviceListNavMode,
                        onQuickNavPosition = viewModel::setDeviceQuickNavPosition,
                        onDockPosition = viewModel::setDeviceDockPosition,
                        onListAnchor = viewModel::setDeviceListAnchor,
                    )
                }
            }

            val shortcutRowCount = if (lockScreenShortcut.supported) 4 else 3
            item(key = "shortcuts_hdr") { SectionHeading(title = "Shortcuts") }
            item(key = "home_widget") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ShortcutAddRow(0, shortcutRowCount, R.drawable.ic_cat_remote, "Pinned widget", "IR, NFC & RFID", "Add pinned widget", viewModel::requestPinHomeWidget)
                }
            }
            item(key = "remote_pad_widget") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ShortcutAddRow(1, shortcutRowCount, R.drawable.ic_cat_fan, "Remote pad", "Up to 8 keys", "Add remote pad widget", viewModel::requestPinRemotePadWidget)
                }
            }
            item(key = "qs_tile") {
                val isXiaomiFamily = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
                    Build.BRAND.equals("Redmi", ignoreCase = true) ||
                    Build.BRAND.equals("POCO", ignoreCase = true)
                val qsSubtitle = if (isXiaomiFamily) "Control Center" else "Quick Settings"
                Box(modifier = Modifier.padding(bottom = if (lockScreenShortcut.supported) 2.dp else 4.dp)) {
                    ShortcutAddRow(2, shortcutRowCount, R.drawable.ic_cat_raygun, "Quick Settings tile", qsSubtitle, "Add Quick Settings tile", viewModel::requestAddQuickSettingsTile)
                }
            }
            if (lockScreenShortcut.supported) {
                item(key = "lockscreen_panel") {
                    Box(modifier = Modifier.padding(bottom = 4.dp)) {
                        LockScreenShortcutRow(
                            count = shortcutRowCount,
                            activeAppIcon = activeAppIcon,
                            lockScreenShortcut = lockScreenShortcut,
                            lockScreenShortcutBusy = lockScreenShortcutBusy,
                            onCopyAdb = viewModel::copyLockScreenShortcutAdbCommand,
                            onSetLockScreenPinned = viewModel::setLockScreenShortcutPinned,
                        )
                    }
                }
            }

            item(key = "nfc_hdr") { SectionHeading(title = "NFC") }
            val nfcRows = 3 + (if (nfcCapabilities.rootOverrideActive) 1 else 0)
            var nfcIdx = 0
            val sakIndex = nfcIdx++
            item(key = "nfc_sak") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    SegmentedRowSurface(
                        index = sakIndex,
                        count = nfcRows,
                        onClick = { viewModel.devices.setKeepIsoDepSak(!keepIsoDepSak) },
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Keep ISO-DEP SAK (0x20)", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text("Off: MIFARE UID · On: APDU", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = keepIsoDepSak, onCheckedChange = null)
                    }
                }
            }
            if (nfcCapabilities.rootOverrideActive) {
                val restoreIndex = nfcIdx++
                item(key = "nfc_restore") {
                    Box(modifier = Modifier.padding(bottom = 2.dp)) {
                        SegmentedRowSurface(index = restoreIndex, count = nfcRows, onClick = { if (!nfcBusy) viewModel.devices.restoreStockNfc() }) {
                            Icon(AppIcons.Restore, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Stop broadcast", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                                Text("Restore stock NFC", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            val rootAccessIndex = nfcIdx++
            item(key = "nfc_root_req") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    SegmentedRowSurface(
                        index = rootAccessIndex,
                        count = nfcRows,
                        onClick = if (rootRequestBusy) null else viewModel::requestRootAccess,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Root access", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                text = when {
                                    rootRequestBusy -> "Requesting"
                                    hasSu -> "Granted"
                                    else -> "Not granted"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasSu) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = viewModel::requestRootAccess,
                            enabled = !rootRequestBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(if (hasSu) "Check" else "Request", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            val sysNfcIndex = nfcIdx
            item(key = "nfc_sys") {
                Box(modifier = Modifier.padding(bottom = 4.dp)) {
                    SystemNfcSettingsRow(
                        index = sysNfcIndex,
                        count = nfcRows,
                        hasSu = hasSu,
                        hasNfcHardware = nfcCapabilities.hasNfcHardware,
                        isNfcEnabled = nfcCapabilities.isNfcEnabled,
                    ) {
                        if (!openAndroidNfcSettings(context, payment = false)) {
                            viewModel.notifyError("NFC settings unavailable")
                        }
                    }
                }
            }

            item(key = "flipper_hdr") { SectionHeading(title = "Library & catalog") }
            val libRowCount = 5
            item(key = "bridge_card") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    ToolsFlipperBridgePanel(
                        index = 0,
                        count = libRowCount,
                        official = official,
                        pullBusy = pullBusy,
                        onOpenOfficial = viewModel::openOfficialFlipper,
                        onOpenPlayStore = viewModel::openPlayStoreFlipper,
                        onPullKeys = viewModel::pullKeysFromOfficialFlipperRoot,
                        onOpenMfKey32 = viewModel::openOfficialMfKey32,
                        onOpenUpdate = viewModel::openOfficialUpdate,
                        onOpenFapHub = viewModel::openOfficialFapHub,
                    )
                }
            }
            item(key = "mi_remote_row") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    SegmentedRowSurface(
                        index = 1,
                        count = libRowCount,
                        onClick = if (miRemoteCanImport && !miImportBusy) viewModel::importMiRemotePresetsRoot else null,
                    ) {
                        Icon(AppIcons.Download, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Import from Mi Remote", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                text = when {
                                    miImportBusy -> "Importing Mi Remote presets"
                                    miRemoteCanImport -> "ACs, TVs & fans"
                                    else -> "Not installed"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = viewModel::importMiRemotePresetsRoot,
                            enabled = miRemoteCanImport && !miImportBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("Import", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            item(key = "backup_row") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    SegmentedPanelColumn(index = 2, count = libRowCount) {
                        Text("Backup & restore", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Remotes, cards, rooms, notes & photos (.zip)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    val stamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
                                    runCatching { exportBackupLauncher.launch("raypad-backup-$stamp.zip") }
                                        .onFailure { viewModel.notifyError("No file picker available") }
                                },
                                enabled = !backupBusy,
                                colors = appTonalButtonColors(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (backupBusy) "Working" else "Export", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching { restoreBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
                                        .onFailure { viewModel.notifyError("No file picker available") }
                                },
                                enabled = !backupBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Restore", maxLines = 1)
                            }
                        }
                    }
                }
            }
            item(key = "catalog_packs") {
                Box(modifier = Modifier.padding(bottom = 2.dp)) {
                    SegmentedRowSurface(index = 3, count = libRowCount, onClick = { viewModel.catalog.openFindRemote() }) {
                        PixelDrawableBadge(
                            drawableRes = R.drawable.ic_cat_remote,
                            contentDescription = null,
                            size = 34.dp,
                            cornerRadius = 8.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("IR catalog", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            if (catalogTotalCount > 0) {
                                Text(
                                    text = "${RemoteDisplayFormat.formatCount(catalogTotalCount)} presets · ${RemoteDisplayFormat.formatCount(catalogCachedCount)} cached",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Icon(
                            AppIcons.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item(key = "about_row") {
                val versionLabel = "RayPad ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                SegmentedRowSurface(
                    index = 4,
                    count = libRowCount,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(versionLabel, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text("GPL-3.0 · Offline IR & NFC", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/amarinne/raypad")).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { context.startActivity(intent) }
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("GitHub", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentedPanelColumn(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = segmentedRowShape(index, count)
    Surface(
        shape = shape,
        color = containerColor,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Immutable
private data class SettingsDropdownOption<T>(
    val value: T,
    val label: String,
    val status: String? = null,
    val statusHighlight: Boolean = false,
    val available: Boolean = true,
    @DrawableRes val badgeRes: Int? = null,
)

@Composable
private fun <T> SettingsDropdownField(
    selected: T,
    options: List<SettingsDropdownOption<T>>,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    triggerStatus: String? = null,
    triggerMinHeight: Dp = 46.dp,
    footerActionLabel: String? = null,
    onFooterAction: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    var anchorWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val selectedOption = remember(selected, options) {
        options.firstOrNull { it.value == selected } ?: options.firstOrNull()
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "dropdown_chevron",
    )

    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = !expanded },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(
                width = if (expanded) 2.dp else 1.dp,
                color = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = triggerMinHeight)
                .onGloballyPositioned { anchorWidthPx = it.size.width },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val badge = selectedOption?.badgeRes
                if (badge != null) {
                    PixelDrawableBadge(
                        drawableRes = badge,
                        contentDescription = null,
                        size = 24.dp,
                        cornerRadius = 6.dp,
                    )
                }
                Text(
                    text = selectedOption?.label.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!triggerStatus.isNullOrBlank()) {
                    Text(
                        text = triggerStatus,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Icon(
                    imageVector = AppIcons.KeyboardArrowDown,
                    contentDescription = null,
                    tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(18.dp)
                        .rotate(chevronRotation),
                )
            }
        }

        val menuMinWidth = with(density) { anchorWidthPx.toDp() }.coerceAtLeast(210.dp)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            offset = DpOffset(0.dp, 4.dp),
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(min = menuMinWidth, max = 320.dp),
        ) {
            options.forEach { option ->
                val isSelected = option.value == selected
                val itemAlpha = if (isSelected || option.available) 1f else 0.7f
                DropdownMenuItem(
                    onClick = {
                        expanded = false
                        onSelect(option.value)
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    text = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                )
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (option.badgeRes != null) {
                                PixelDrawableBadge(
                                    drawableRes = option.badgeRes,
                                    contentDescription = null,
                                    size = 24.dp,
                                    cornerRadius = 6.dp,
                                    modifier = Modifier.alpha(itemAlpha),
                                )
                            }
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .alpha(itemAlpha),
                            )
                            if (!option.status.isNullOrBlank()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (option.statusHighlight) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.secondary),
                                        )
                                    }
                                    Text(
                                        text = option.status,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (option.statusHighlight) {
                                            MaterialTheme.colorScheme.secondary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                    )
                                }
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = AppIcons.Check,
                                    contentDescription = "Selected",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                )
            }
            if (footerActionLabel != null && onFooterAction != null) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                DropdownMenuItem(
                    onClick = {
                        expanded = false
                        onFooterAction()
                    },
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    text = {
                        Text(
                            text = footerActionLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
        )
    }
}

@Composable
private fun <T> SettingsInlineDropdownRow(
    title: String,
    selected: T,
    options: List<SettingsDropdownOption<T>>,
    onSelect: (T) -> Unit,
    subtitle: String? = null,
    dropdownWidth: Dp = 152.dp,
    titleStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    titleWeight: FontWeight = FontWeight.Medium,
) {
    val compact = LocalDensity.current.fontScale <= 1.2f
    if (compact) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = titleStyle,
                    fontWeight = titleWeight,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SettingsDropdownField(
                selected = selected,
                options = options,
                onSelect = onSelect,
                triggerMinHeight = 40.dp,
                modifier = Modifier.width(dropdownWidth),
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column {
                Text(
                    text = title,
                    style = titleStyle,
                    fontWeight = titleWeight,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SettingsDropdownField(
                selected = selected,
                options = options,
                onSelect = onSelect,
                triggerMinHeight = 42.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SettingsBinaryToggleRow(
    title: String,
    selectedIndex: Int,
    firstLabel: String,
    secondLabel: String,
    onSelect: (Int) -> Unit,
) {
    val compact = LocalDensity.current.fontScale <= 1.2f
    if (compact) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            AppSegmentedBar(
                count = 2,
                selectedIndex = selectedIndex,
                labelFor = { if (it == 0) firstLabel else secondLabel },
                onSelect = onSelect,
                modifier = Modifier.width(164.dp),
            )
        }
    } else {
        SegmentedOptionPicker(
            title = title,
            count = 2,
            selectedIndex = selectedIndex,
            labelFor = { if (it == 0) firstLabel else secondLabel },
            onSelect = onSelect,
        )
    }
}

internal fun irOutputStatusLabel(status: IrTransportStatus): String = if (!status.isLoaded) {
    "Checking"
} else when (status.selectedMode) {
    IrOutputMode.AUTO -> when {
        status.needsUsbPermissionForActive -> "Permission needed"
        else -> when (status.resolvedMode) {
            IrOutputMode.BUILT_IN -> "Using Phone IR"
            IrOutputMode.FLIPPER_BLE -> "Using ${status.flipperBleName ?: "Flipper Bluetooth"}"
            IrOutputMode.FLIPPER_USB -> "Using ${status.flipperUsbName ?: "Flipper USB"}"
            IrOutputMode.USB_DONGLE -> "Using ${status.usbDongleName ?: "USB-C IR"}"
            IrOutputMode.WIFI_HUB -> "Using ${status.wifiHub.type.label}"
            IrOutputMode.AUDIO_JACK -> "Using Audio IR"
            IrOutputMode.AUTO, null -> "No IR output"
        }
    }
    IrOutputMode.BUILT_IN -> if (status.builtInAvailable) "Ready" else "Unavailable"
    IrOutputMode.FLIPPER_BLE -> status.flipperBleName ?: when {
        !status.flipperBleHasPermission -> "Permission needed"
        !status.bluetoothEnabled -> "Bluetooth off"
        else -> "Not paired"
    }
    IrOutputMode.FLIPPER_USB -> when {
        status.flipperUsbName == null -> "Not connected"
        !status.flipperUsbHasPermission -> "Permission needed"
        else -> status.flipperUsbName
    }
    IrOutputMode.USB_DONGLE -> when {
        status.usbDongleName == null -> "Not connected"
        !status.usbDongleHasPermission -> "Permission needed"
        else -> status.usbDongleName
    }
    IrOutputMode.WIFI_HUB -> if (status.wifiHub.isConfigured) {
        "${status.wifiHub.type.label} · ${status.wifiHub.host}"
    } else {
        "Enter hub IP"
    }
    IrOutputMode.AUDIO_JACK -> if (status.wiredAudioReady) "Wired ready" else "Plug in dongle"
}

@Composable
private fun ToolsIrOutputPanel(
    index: Int,
    count: Int,
    status: IrTransportStatus,
    discoverBusy: Boolean,
    onSelectMode: (IrOutputMode) -> Unit,
    onRefresh: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onRequestUsbPermission: () -> Unit,
    onSaveWifiHub: (WifiHubConfig) -> Unit,
    onDiscoverBroadLink: () -> Unit,
    onTestPulse: () -> Unit,
) {
    var hubType by remember(status.wifiHub.type) { mutableStateOf(status.wifiHub.type) }
    var hubHost by remember(status.wifiHub.host) { mutableStateOf(status.wifiHub.host) }

    val isReady = status.isActiveReady
    val statusLabel = irOutputStatusLabel(status)

    val modeOptions = remember(status) {
        IrOutputMode.entries.map { mode ->
            val modeReady = status.isModeReady(mode)
            val modeStatus = when (mode) {
                IrOutputMode.AUTO -> when {
                    status.needsUsbPermissionForActive -> "Permission needed"
                    else -> when (status.resolvedMode) {
                        IrOutputMode.BUILT_IN -> "Phone IR"
                        IrOutputMode.FLIPPER_BLE -> status.flipperBleName ?: "Flipper Bluetooth"
                        IrOutputMode.FLIPPER_USB -> status.flipperUsbName ?: "Flipper USB"
                        IrOutputMode.USB_DONGLE -> status.usbDongleName ?: "USB-C IR"
                        IrOutputMode.WIFI_HUB -> status.wifiHub.type.label
                        IrOutputMode.AUDIO_JACK -> "Audio IR"
                        IrOutputMode.AUTO, null -> "None"
                    }
                }
                IrOutputMode.BUILT_IN -> if (status.builtInAvailable) "Ready" else "Unavailable"
                IrOutputMode.FLIPPER_BLE -> status.flipperBleName ?: when {
                    !status.flipperBleHasPermission -> "Permission needed"
                    !status.bluetoothEnabled -> "Bluetooth off"
                    else -> "Not paired"
                }
                IrOutputMode.FLIPPER_USB -> when {
                    status.flipperUsbName == null -> "Not connected"
                    !status.flipperUsbHasPermission -> "Permission needed"
                    else -> status.flipperUsbName
                }
                IrOutputMode.USB_DONGLE -> when {
                    status.usbDongleName == null -> "Not connected"
                    !status.usbDongleHasPermission -> "Permission needed"
                    else -> status.usbDongleName
                }
                IrOutputMode.WIFI_HUB -> if (status.wifiHub.isConfigured) status.wifiHub.host else "Not configured"
                IrOutputMode.AUDIO_JACK -> if (status.wiredAudioReady) "Ready" else "Plug in dongle"
            }
            SettingsDropdownOption(
                value = mode,
                label = mode.label,
                status = modeStatus,
                statusHighlight = modeReady,
                available = mode == IrOutputMode.AUTO ||
                    mode == IrOutputMode.WIFI_HUB ||
                    mode == IrOutputMode.FLIPPER_BLE ||
                    status.isModeDetected(mode),
            )
        }
    }

    val hubTypeOptions = remember {
        WifiHubType.entries.map { type ->
            SettingsDropdownOption(value = type, label = type.label)
        }
    }

    val needsBlePermission = !status.flipperBleHasPermission &&
        (status.selectedMode == IrOutputMode.FLIPPER_BLE ||
            (status.selectedMode == IrOutputMode.AUTO && !status.builtInAvailable && status.bluetoothEnabled))

    val needsFlipperPerm = status.flipperUsbName != null && !status.flipperUsbHasPermission &&
        (status.selectedMode == IrOutputMode.FLIPPER_USB ||
            (status.selectedMode == IrOutputMode.AUTO && status.resolvedMode == IrOutputMode.FLIPPER_USB))

    val needsDonglePerm = status.usbDongleName != null && !status.usbDongleHasPermission &&
        (status.selectedMode == IrOutputMode.USB_DONGLE ||
            (status.selectedMode == IrOutputMode.AUTO && status.resolvedMode == IrOutputMode.USB_DONGLE))

    val needsUsbPermission = needsFlipperPerm || needsDonglePerm

    val showInlineScan = status.isLoaded &&
        !isReady &&
        !needsBlePermission &&
        !needsUsbPermission &&
        status.selectedMode != IrOutputMode.BUILT_IN &&
        status.selectedMode != IrOutputMode.WIFI_HUB

    SegmentedPanelColumn(index = index, count = count) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "IR output",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        if (isReady) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
            )
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.bodySmall,
                color = if (isReady) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsDropdownField(
                selected = status.selectedMode,
                options = modeOptions,
                onSelect = onSelectMode,
                footerActionLabel = "Scan for outputs",
                onFooterAction = onRefresh,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = onTestPulse,
                enabled = isReady,
                colors = appTonalButtonColors(),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                modifier = Modifier.height(46.dp),
            ) {
                Text("Test", style = MaterialTheme.typography.labelLarge)
            }
        }

        if (needsBlePermission) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Flipper Bluetooth",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onRequestBluetoothPermission,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Allow Bluetooth", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (needsUsbPermission) {
            val usbDeviceName = when {
                needsFlipperPerm -> status.flipperUsbName
                needsDonglePerm -> status.usbDongleName
                else -> "USB IR device"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = usbDeviceName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onRequestUsbPermission,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Grant USB", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (showInlineScan) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when {
                        status.selectedMode == IrOutputMode.AUDIO_JACK ->
                            "Plug in 3.5 mm or USB-C audio IR dongle"
                        status.selectedMode == IrOutputMode.FLIPPER_BLE && !status.bluetoothEnabled ->
                            "Turn on Bluetooth"
                        status.selectedMode == IrOutputMode.FLIPPER_BLE ->
                            "Pair Flipper in Bluetooth settings"
                        else -> "Connect output and scan"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onRefresh,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Scan", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (status.selectedMode == IrOutputMode.WIFI_HUB) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SettingsInlineDropdownRow(
                title = "Hub protocol",
                selected = hubType,
                options = hubTypeOptions,
                onSelect = { hubType = it },
                dropdownWidth = 152.dp,
            )
            OutlinedTextField(
                value = hubHost,
                onValueChange = { hubHost = it },
                singleLine = true,
                label = { Text("Host or IP") },
                placeholder = { Text("192.168.1.50") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        val sameHost = hubHost.trim() == status.wifiHub.host.trim() && hubType == status.wifiHub.type
                        onSaveWifiHub(
                            WifiHubConfig(
                                type = hubType,
                                host = hubHost.trim(),
                                macHex = if (sameHost) status.wifiHub.macHex else "",
                                deviceTypeHex = if (sameHost) status.wifiHub.deviceTypeHex else "",
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }
                if (hubType == WifiHubType.BROADLINK) {
                    OutlinedButton(
                        onClick = onDiscoverBroadLink,
                        enabled = !discoverBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (discoverBusy) "Scanning" else "Scan LAN")
                    }
                }
            }
            if (hubType == WifiHubType.BROADLINK && status.wifiHub.macHex.isNotBlank()) {
                Text(
                    text = buildList {
                        add("MAC ${status.wifiHub.macHex}")
                        if (status.wifiHub.deviceTypeHex.isNotBlank()) add(status.wifiHub.deviceTypeHex)
                    }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ToolsVibrationPanel(
    index: Int,
    count: Int,
    config: VibrationConfig,
    onSetEnabled: (Boolean) -> Unit,
    onSelectStyle: (VibrationStyle) -> Unit,
    onDurationChange: (Int, Boolean) -> Unit,
    onAmplitudeChange: (Int, Boolean) -> Unit,
    onTest: () -> Unit,
) {
    var showDurationDialog by remember { mutableStateOf(false) }
    var showAmplitudeDialog by remember { mutableStateOf(false) }
    var lastActiveStyle by remember {
        mutableStateOf(if (config.style != VibrationStyle.OFF) config.style else VibrationStyle.LIGHT)
    }
    LaunchedEffect(config.style) {
        if (config.style != VibrationStyle.OFF) {
            lastActiveStyle = config.style
        }
    }

    val styleOptions = remember(config.durationMs, config.amplitude) {
        VibrationStyle.activeEntries().map { style ->
            val detail = when (style) {
                VibrationStyle.CUSTOM -> "${config.durationMs} ms · ${config.amplitude}"
                else -> "${style.presetDurationMs} ms"
            }
            SettingsDropdownOption(
                value = style,
                label = style.label,
                status = detail,
            )
        }
    }

    val triggerDetail = when (lastActiveStyle) {
        VibrationStyle.OFF -> null
        VibrationStyle.CUSTOM -> "${config.durationMs} ms · ${config.amplitude}"
        else -> "${lastActiveStyle.presetDurationMs} ms"
    }

    SegmentedPanelColumn(index = index, count = count) {
        SettingsSwitchRow(
            title = "Vibration",
            checked = config.isEnabled,
            onCheckedChange = onSetEnabled,
        )

        AnimatedVisibility(visible = config.isEnabled) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsDropdownField(
                        selected = lastActiveStyle,
                        options = styleOptions,
                        onSelect = onSelectStyle,
                        triggerStatus = triggerDetail,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = onTest,
                        enabled = config.isEnabled,
                        colors = appTonalButtonColors(),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                        modifier = Modifier.height(46.dp),
                    ) {
                        Text("Test", style = MaterialTheme.typography.labelLarge)
                    }
                }

                AnimatedVisibility(visible = config.style == VibrationStyle.CUSTOM) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Duration",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                onClick = { showDurationDialog = true },
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text(
                                    text = "${config.durationMs} ms",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        val durationRange = VibrationConfig.SLIDER_MAX_DURATION_MS - VibrationConfig.MIN_DURATION_MS
                        AppStepSlider(
                            value = (config.durationMs - VibrationConfig.MIN_DURATION_MS).coerceIn(0, durationRange),
                            maxValue = durationRange,
                            onValueChange = { step -> onDurationChange(VibrationConfig.MIN_DURATION_MS + step, false) },
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Strength",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                onClick = { showAmplitudeDialog = true },
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text(
                                    text = "${config.amplitude} / ${VibrationConfig.MAX_AMPLITUDE}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        val ampRange = VibrationConfig.MAX_AMPLITUDE - VibrationConfig.MIN_AMPLITUDE
                        AppStepSlider(
                            value = (config.amplitude - VibrationConfig.MIN_AMPLITUDE).coerceIn(0, ampRange),
                            maxValue = ampRange,
                            onValueChange = { step -> onAmplitudeChange(VibrationConfig.MIN_AMPLITUDE + step, false) },
                        )
                    }
                }
            }
        }
    }

    if (showDurationDialog) {
        TextInputDialog(
            title = "Duration",
            label = "Milliseconds (${VibrationConfig.MIN_DURATION_MS}–${VibrationConfig.MAX_DURATION_MS})",
            initialValue = config.durationMs.toString(),
            confirmLabel = "Apply",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            validator = { raw ->
                val v = raw.toIntOrNull()
                when {
                    v == null -> "Enter a number"
                    v !in VibrationConfig.MIN_DURATION_MS..VibrationConfig.MAX_DURATION_MS ->
                        "Enter ${VibrationConfig.MIN_DURATION_MS}–${VibrationConfig.MAX_DURATION_MS}"
                    else -> null
                }
            },
            onDismiss = { showDurationDialog = false },
            onConfirm = { raw ->
                raw.trim().toIntOrNull()?.let { onDurationChange(it, true) }
                showDurationDialog = false
            },
        )
    }

    if (showAmplitudeDialog) {
        TextInputDialog(
            title = "Strength",
            label = "Amplitude (${VibrationConfig.MIN_AMPLITUDE}–${VibrationConfig.MAX_AMPLITUDE})",
            initialValue = config.amplitude.toString(),
            confirmLabel = "Apply",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            validator = { raw ->
                val v = raw.toIntOrNull()
                when {
                    v == null -> "Enter a number"
                    v !in VibrationConfig.MIN_AMPLITUDE..VibrationConfig.MAX_AMPLITUDE ->
                        "Enter ${VibrationConfig.MIN_AMPLITUDE}–${VibrationConfig.MAX_AMPLITUDE}"
                    else -> null
                }
            },
            onDismiss = { showAmplitudeDialog = false },
            onConfirm = { raw ->
                raw.trim().toIntOrNull()?.let { onAmplitudeChange(it, true) }
                showAmplitudeDialog = false
            },
        )
    }
}

@Composable
private fun ToolsThemePanel(
    index: Int,
    count: Int,
    themeMode: AppThemeMode,
    onSelectThemeMode: (AppThemeMode) -> Unit,
) {
    SegmentedPanelColumn(index = index, count = count) {
        Text(
            text = "Theme",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        AppSegmentedBar(
            count = AppThemeMode.entries.size,
            selectedIndex = themeMode.ordinal,
            labelFor = { AppThemeMode.entries[it].label },
            onSelect = { onSelectThemeMode(AppThemeMode.entries[it]) },
        )
    }
}

@Composable
private fun ToolsDeviceListPanel(
    index: Int,
    count: Int,
    navMode: DeviceListNavMode,
    quickNavPosition: DeviceDockPosition,
    dockPosition: DeviceDockPosition,
    listAnchor: DeviceListAnchor,
    onNavMode: (DeviceListNavMode) -> Unit,
    onQuickNavPosition: (DeviceDockPosition) -> Unit,
    onDockPosition: (DeviceDockPosition) -> Unit,
    onListAnchor: (DeviceListAnchor) -> Unit,
) {
    val navModeOptions = remember {
        DeviceListNavMode.entries.map { mode ->
            SettingsDropdownOption(value = mode, label = mode.label)
        }
    }

    SegmentedPanelColumn(index = index, count = count) {
        SettingsInlineDropdownRow(
            title = "Quick nav",
            selected = navMode,
            options = navModeOptions,
            onSelect = onNavMode,
            titleStyle = MaterialTheme.typography.titleSmall,
            titleWeight = FontWeight.SemiBold,
            dropdownWidth = 146.dp,
        )
        AnimatedVisibility(visible = navMode != DeviceListNavMode.OFF) {
            SettingsBinaryToggleRow(
                title = "Quick nav bar",
                selectedIndex = quickNavPosition.ordinal,
                firstLabel = DeviceDockPosition.TOP.label,
                secondLabel = DeviceDockPosition.BOTTOM.label,
                onSelect = { onQuickNavPosition(DeviceDockPosition.entries[it]) },
            )
        }
        SettingsBinaryToggleRow(
            title = "Search dock",
            selectedIndex = dockPosition.ordinal,
            firstLabel = DeviceDockPosition.TOP.label,
            secondLabel = DeviceDockPosition.BOTTOM.label,
            onSelect = { onDockPosition(DeviceDockPosition.entries[it]) },
        )
        SettingsBinaryToggleRow(
            title = "List anchor",
            selectedIndex = listAnchor.ordinal,
            firstLabel = DeviceListAnchor.TOP.label,
            secondLabel = DeviceListAnchor.BOTTOM.label,
            onSelect = { onListAnchor(DeviceListAnchor.entries[it]) },
        )
    }
}

@Composable
private fun ToolsAppIconRow(
    index: Int,
    count: Int,
    activeAppIcon: AppIconOption,
    onSelectAppIcon: (AppIconOption) -> Unit,
) {
    val iconOptions = remember {
        AppIconOption.entries.map { option ->
            SettingsDropdownOption(
                value = option,
                label = option.label,
                badgeRes = option.previewDrawableRes,
            )
        }
    }
    SegmentedPanelColumn(index = index, count = count) {
        SettingsInlineDropdownRow(
            title = "App icon",
            selected = activeAppIcon,
            options = iconOptions,
            onSelect = onSelectAppIcon,
            titleStyle = MaterialTheme.typography.titleSmall,
            titleWeight = FontWeight.SemiBold,
            dropdownWidth = 172.dp,
        )
    }
}

@Composable
private fun LockScreenShortcutRow(
    count: Int,
    activeAppIcon: AppIconOption,
    lockScreenShortcut: LockScreenShortcutStatus,
    lockScreenShortcutBusy: Boolean,
    onCopyAdb: () -> Unit,
    onSetLockScreenPinned: (Boolean) -> Unit,
) {
    SegmentedRowSurface(index = 3, count = count) {
        PixelDrawableBadge(
            drawableRes = activeAppIcon.previewDrawableRes,
            contentDescription = null,
            size = 36.dp,
            cornerRadius = 9.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text("Lock screen", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = if (lockScreenShortcut.isPinned) "Pinned" else "HyperOS left panel · Root or ADB",
                style = MaterialTheme.typography.bodySmall,
                color = if (lockScreenShortcut.isPinned) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!lockScreenShortcut.isPinned || !lockScreenShortcut.hasRoot) {
                OutlinedButton(
                    onClick = onCopyAdb,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) { Text("ADB") }
            }
            if (lockScreenShortcut.isPinned) {
                OutlinedButton(
                    onClick = { onSetLockScreenPinned(false) },
                    enabled = !lockScreenShortcutBusy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(if (lockScreenShortcutBusy) "Removing" else "Remove") }
            } else {
                FilledTonalButton(
                    onClick = { onSetLockScreenPinned(true) },
                    enabled = !lockScreenShortcutBusy,
                    colors = appTonalButtonColors(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(if (lockScreenShortcutBusy) "Pinning" else "Pin") }
            }
        }
    }
}

@Composable
private fun ShortcutAddRow(
    index: Int,
    count: Int,
    drawableRes: Int,
    title: String,
    subtitle: String,
    actionDescription: String,
    onClick: () -> Unit,
) {
    SegmentedRowSurface(index = index, count = count, onClick = onClick) {
        PixelDrawableBadge(drawableRes = drawableRes, contentDescription = null, size = 36.dp, cornerRadius = 9.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(38.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(AppIcons.Add, contentDescription = actionDescription, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ToolsFlipperBridgePanel(
    index: Int,
    count: Int,
    official: OfficialFlipperStatus,
    pullBusy: Boolean,
    onOpenOfficial: () -> Unit,
    onOpenPlayStore: () -> Unit,
    onPullKeys: () -> Unit,
    onOpenMfKey32: () -> Unit,
    onOpenUpdate: () -> Unit,
    onOpenFapHub: () -> Unit,
) {
    SegmentedPanelColumn(index = index, count = count) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PixelDrawableBadge(drawableRes = R.drawable.ic_cat_flipper, contentDescription = null, size = 36.dp, cornerRadius = 9.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (official.isInstalled) official.appLabel else "Flipper",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!official.isInstalled) {
                    Text(
                        text = "Sub-GHz, 125 kHz RFID & iButton",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = if (official.isInstalled) onOpenOfficial else onOpenPlayStore,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                IconLabelContent(AppIcons.OpenInNew, if (official.isInstalled) "Open" else "Install", iconSize = 16.dp, gap = 4.dp)
            }
        }

        if (pullBusy) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Syncing Flipper keys",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppLinearProgress()
            }
        }

        if (official.isInstalled) {
            FilledTonalButton(
                onClick = onPullKeys,
                enabled = !pullBusy,
                colors = appTonalButtonColors(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                IconLabelContent(AppIcons.Download, "Sync keys")
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = onOpenMfKey32,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(AppIcons.Key, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("MFKey32", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onOpenUpdate,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(AppIcons.SystemUpdate, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Update", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onOpenFapHub,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(AppIcons.Apps, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Apps", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun SystemNfcSettingsRow(
    index: Int,
    count: Int,
    hasSu: Boolean,
    hasNfcHardware: Boolean,
    isNfcEnabled: Boolean,
    onOpenSystemNfc: () -> Unit,
) {
    SegmentedRowSurface(
        index = index,
        count = count,
        onClick = if (hasNfcHardware) onOpenSystemNfc else null,
    ) {
        Icon(AppIcons.Settings, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(modifier = Modifier.weight(1f)) {
            Text("System settings", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = buildList {
                    add(
                        when {
                            !hasNfcHardware -> "Unavailable"
                            isNfcEnabled -> "On"
                            else -> "Off"
                        },
                    )
                    if (hasSu) add("Root")
                }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (hasNfcHardware) {
            Icon(
                AppIcons.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
