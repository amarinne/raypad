package com.ez.flipperremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.R
import com.ez.flipperremote.model.DeviceCategory

@Composable
internal fun EmptyRemotesState(
    hasItems: Boolean,
    hasIrOutput: Boolean = true,
    catalogCount: Int,
    canSyncFlipper: Boolean,
    isOfficialFlipperInstalled: Boolean,
    canImportMiRemote: Boolean,
    pullBusy: Boolean,
    miImportBusy: Boolean,
    onClearFilters: () -> Unit,
    onFindRemote: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onImportMiRemote: () -> Unit,
    onSyncFlipper: () -> Unit,
    onImportFiles: () -> Unit,
    onOpenFlipper: () -> Unit,
    onIdentifyRemote: () -> Unit,
    onScanNfc: () -> Unit,
    onSubGhzTemplate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (hasItems) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            PixelCategoryBadge(category = DeviceCategory.OTHER_IR, size = 52.dp, cornerRadius = 14.dp)
            Spacer(Modifier.height(14.dp))
            Text(text = "No matches", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(14.dp))
            FilledTonalButton(onClick = onClearFilters, colors = appTonalButtonColors()) { Text("Clear") }
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        PixelCategoryBadge(category = DeviceCategory.OTHER_IR, size = 56.dp, cornerRadius = 14.dp)
        Spacer(Modifier.height(12.dp))
        Text(text = "No devices", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(18.dp))

        if (!hasIrOutput) {
            HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "No IR output",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    OutlinedButton(onClick = onOpenSettings) {
                        Text("IR output")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        Button(
            onClick = onFindRemote,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            Icon(AppIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Find remote (${RemoteDisplayFormat.formatCount(catalogCount)})",
                fontWeight = FontWeight.SemiBold,
            )
        }

        Spacer(Modifier.height(16.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Import existing remotes",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
            )
            val rootImportBusy = miImportBusy || pullBusy
            val importRows = buildList<@Composable (Int, Int) -> Unit> {
                add { idx, count ->
                    OnboardingImportRow(
                        index = idx,
                        count = count,
                        icon = AppIcons.Download,
                        title = "Import from Mi Remote",
                        subtitle = if (canImportMiRemote) "ACs, TVs & fans" else "Not installed",
                        busy = miImportBusy,
                        enabled = canImportMiRemote && !rootImportBusy,
                        onClick = onImportMiRemote,
                    )
                }
                add { idx, count ->
                    OnboardingImportRow(
                        index = idx,
                        count = count,
                        icon = AppIcons.Sync,
                        title = "Import from Flipper",
                        subtitle = if (canSyncFlipper) "IR, NFC, Sub-GHz & RFID" else "Not installed",
                        busy = pullBusy,
                        enabled = canSyncFlipper && !rootImportBusy,
                        onClick = onSyncFlipper,
                    )
                }
                add { idx, count ->
                    OnboardingImportRow(
                        index = idx,
                        count = count,
                        icon = AppIcons.FileOpen,
                        title = "Import files",
                        subtitle = ".ir, .nfc, .sub, .rfid, .ibtn",
                        busy = false,
                        onClick = onImportFiles,
                    )
                }
                if (isOfficialFlipperInstalled) {
                    add { idx, count ->
                        OnboardingImportRow(
                            index = idx,
                            count = count,
                            icon = AppIcons.OpenInNew,
                            title = "Open Flipper",
                            subtitle = "Share keys back to RayPad",
                            busy = false,
                            onClick = onOpenFlipper,
                        )
                    }
                }
            }
            importRows.forEachIndexed { idx, renderRow -> renderRow(idx, importRows.size) }
        }

        Spacer(Modifier.height(14.dp))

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
    }
}

@Composable
internal fun OnboardingImportRow(
    index: Int,
    count: Int,
    icon: ImageVector,
    title: String,
    subtitle: String,
    busy: Boolean,
    enabled: Boolean = !busy,
    onClick: () -> Unit,
) {
    SegmentedRowSurface(
        index = index,
        count = count,
        onClick = if (enabled && !busy) onClick else null,
    ) {
        if (busy) {
            AppSpinner(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = AppIcons.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}
