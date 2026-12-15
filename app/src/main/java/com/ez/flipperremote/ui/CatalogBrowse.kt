package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.recovery.IrRecoveryEngine

@Composable
internal fun CatalogCategoryLanding(
    ui: IrdbUiState,
    onSelectTile: (category: String?, categoryGroup: Set<String>?, label: String) -> Unit,
    onOpenMoreCategories: () -> Unit,
    onScanCodes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val catCounts = remember(ui.categories) { ui.categories.associate { it.name to it.remoteCount } }
    val audioCount = remember(catCounts) {
        IrdbIndexEngine.AUDIO_CATEGORY_GROUP.sumOf { catCounts[it] ?: 0 }
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "hdr_types") { SectionHeading(title = "Device type") }
        item(key = "grid_row_1") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CategoryTileCard("AC", "${AcProtocolFamily.entries.size} offline", DeviceCategory.AC, { onSelectTile("ACs", null, "ACs") }, Modifier.weight(1f))
                CategoryTileCard("TV", RemoteDisplayFormat.formatCount(catCounts["TVs"] ?: 0), DeviceCategory.TV, { onSelectTile("TVs", null, "TVs") }, Modifier.weight(1f))
                CategoryTileCard("Fan", "${RemoteDisplayFormat.formatCount(catCounts["Fans"] ?: 0)} + OEM", DeviceCategory.FAN, { onSelectTile("Fans", null, "Fans") }, Modifier.weight(1f))
            }
        }
        item(key = "grid_row_2") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CategoryTileCard("Light", RemoteDisplayFormat.formatCount(catCounts["LED Lighting"] ?: 0), DeviceCategory.LIGHT, { onSelectTile("LED Lighting", null, "Light") }, Modifier.weight(1f))
                CategoryTileCard("Audio", RemoteDisplayFormat.formatCount(audioCount), DeviceCategory.AUDIO, { onSelectTile(null, IrdbIndexEngine.AUDIO_CATEGORY_GROUP, "Audio") }, Modifier.weight(1f))
                CategoryTileCard("Projector", RemoteDisplayFormat.formatCount(catCounts["Projectors"] ?: 0), DeviceCategory.OTHER_IR, { onSelectTile("Projectors", null, "Projectors") }, Modifier.weight(1f))
            }
        }
        item(key = "more_cats_row") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "mc_dvd") {
                    AppChip(
                        label = "DVD · ${RemoteDisplayFormat.formatCount(catCounts["DVD Players"] ?: 0)}",
                        onClick = { onSelectTile("DVD Players", null, "DVD Players") },
                    )
                }
                item(key = "mc_stream") {
                    AppChip(
                        label = "Streaming · ${RemoteDisplayFormat.formatCount(catCounts["Streaming Devices"] ?: 0)}",
                        onClick = { onSelectTile("Streaming Devices", null, "Streaming Devices") },
                    )
                }
                item(key = "mc_purifier") {
                    AppChip(
                        label = "Air Purifiers · ${RemoteDisplayFormat.formatCount(catCounts["Air Purifiers"] ?: 0)}",
                        onClick = { onSelectTile("Air Purifiers", null, "Air Purifiers") },
                    )
                }
                item(key = "mc_all") {
                    AppChip(
                        label = "More · ${RemoteDisplayFormat.formatCount(ui.categories.count { !it.isConverted })}",
                        onClick = onOpenMoreCategories,
                    )
                }
            }
        }
        item(key = "missing_brand_card") {
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Unbranded or missing?", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("Sweep FanPWM12 or NEC codes directly", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalButton(onClick = onScanCodes, colors = appTonalButtonColors()) { Text("Scan codes") }
                }
            }
        }
    }
}

@Composable
private fun CategoryTileCard(
    title: String,
    subtitle: String,
    badge: DeviceCategory,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PixelCategoryBadge(category = badge, size = 34.dp, cornerRadius = 8.dp)
            Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(text = subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun AcCategoryBrowseList(
    ui: IrdbUiState,
    showStaticPresets: Boolean,
    onToggleStaticPresets: () -> Unit,
    onSelectEntry: (IrdbRemoteEntry) -> Unit,
    onQuickBlast: (IrdbRemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val statefulItems = remember(ui.results) { ui.results.filter { it.entry.isStatefulAcPreset } }
    val staticItems = remember(ui.results) { ui.results.filterNot { it.entry.isStatefulAcPreset } }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "ac_stateful_hdr") { SectionHeading(title = "Offline AC thermostats", count = statefulItems.size) }
        items(statefulItems, key = { it.entry.uniqueKey }) { item ->
            CatalogResultRow(
                item = item,
                isCached = true,
                isBlasting = ui.quickBlastingKey == item.entry.uniqueKey,
                onClick = { onSelectEntry(item.entry) },
                onQuickBlast = { onQuickBlast(item.entry) },
            )
        }
        item(key = "ac_static_toggle") {
            OutlinedButton(
                onClick = onToggleStaticPresets,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    if (showStaticPresets) "Hide static AC snapshots · ${RemoteDisplayFormat.formatCount(staticItems.size)}"
                    else "Static AC snapshots · ${RemoteDisplayFormat.formatCount(staticItems.size)}",
                )
            }
        }
        if (showStaticPresets) {
            items(staticItems, key = { it.entry.uniqueKey }) { item ->
                CatalogResultRow(
                    item = item,
                    isCached = item.entry.uniqueKey in ui.cachedUniqueKeys,
                    isBlasting = ui.quickBlastingKey == item.entry.uniqueKey,
                    onClick = { onSelectEntry(item.entry) },
                    onQuickBlast = { onQuickBlast(item.entry) },
                )
            }
        }
    }
}

@Composable
internal fun FanCategoryBrowseList(
    ui: IrdbUiState,
    onBlastFanPrefix: (String) -> Unit,
    onOpenFanScanner: (String) -> Unit,
    onSelectBrand: (String) -> Unit,
    onSelectEntry: (IrdbRemoteEntry) -> Unit,
    onQuickBlast: (IrdbRemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val verifiedOemFans = remember(ui.results) {
        ui.results.filter { item ->
            val b = item.entry.brand.lowercase()
            b == "senko" || b == "igenix"
        }.take(4)
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "fan_oem_card") {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("No brand / Asian OEM", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text("Offline FanPWM12 · 64 codes (0x00–0x3F)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(
                            onClick = { onOpenFanScanner("36") },
                            colors = appTonalButtonColors(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("Scan 64") }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(IrRecoveryEngine.fanPwm12PrefixPresets, key = { it.first }) { (hex, label) ->
                            AppChip(label = label, onClick = { onBlastFanPrefix(hex) })
                        }
                    }
                }
            }
        }

        if (verifiedOemFans.isNotEmpty()) {
            item(key = "fan_oem_verified_hdr") { SectionHeading(title = "Verified OEM fans") }
            items(verifiedOemFans, key = { "oem_${it.entry.uniqueKey}" }) { item ->
                CatalogResultRow(
                    item = item,
                    isCached = item.entry.uniqueKey in ui.cachedUniqueKeys,
                    isBlasting = ui.quickBlastingKey == item.entry.uniqueKey,
                    onClick = { onSelectEntry(item.entry) },
                    onQuickBlast = { onQuickBlast(item.entry) },
                )
            }
        }

        item(key = "fan_brands_hdr") { SectionHeading(title = "Brands", count = ui.brands.size) }
        items(ui.brands, key = { "fb_${it.brand}" }) { brand ->
            BrandSummaryRow(
                brand = brand.brand,
                uniqueCount = brand.uniqueCount,
                badge = DeviceCategory.FAN,
                onClick = { onSelectBrand(brand.brand) },
            )
        }
    }
}

@Composable
internal fun BrandBrowseList(
    ui: IrdbUiState,
    onSelectBrand: (String) -> Unit,
    onScanCodes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val badge = remember(ui.selectedCategory, ui.selectedCategoryGroup) {
        when {
            ui.selectedCategoryGroup != null -> DeviceCategory.AUDIO
            ui.selectedCategory != null -> DeviceCategory.fromCatalogCategory(ui.selectedCategory)
            else -> DeviceCategory.OTHER_IR
        }
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "brands_hdr") { SectionHeading(title = "Brands", count = ui.brands.size) }
        items(ui.brands, key = { "br_${it.brand}" }) { brand ->
            BrandSummaryRow(
                brand = brand.brand,
                uniqueCount = brand.uniqueCount,
                badge = badge,
                onClick = { onSelectBrand(brand.brand) },
            )
        }
        item(key = "brands_scan_footer") {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = onScanCodes,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Missing brand? Scan codes") }
        }
    }
}

@Composable
internal fun BrandSummaryRow(
    brand: String,
    uniqueCount: Int,
    badge: DeviceCategory,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PixelCategoryBadge(category = badge, size = 32.dp, cornerRadius = 8.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(text = brand, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${RemoteDisplayFormat.formatCount(uniqueCount)} remote${if (uniqueCount == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(AppIcons.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
