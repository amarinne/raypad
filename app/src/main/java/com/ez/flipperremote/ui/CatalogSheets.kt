package com.ez.flipperremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.catalog.IrdbCategorySummary
import com.ez.flipperremote.catalog.IrdbIndexEngine

@Composable
internal fun CatalogFilterBottomSheet(
    ui: IrdbUiState,
    onDismiss: () -> Unit,
    onSelectSource: (Int?) -> Unit,
    onSelectProtocol: (String?, Boolean) -> Unit,
    onSetDedup: (Boolean) -> Unit,
    onSetCachedOnly: (Boolean) -> Unit,
    onSetIncludeConverted: (Boolean) -> Unit,
    onDownloadCategoryPack: (String) -> Unit,
    onReset: () -> Unit,
) {
    val convertedCount = remember(ui.categories) {
        ui.categories.filter { it.isConverted }.sumOf { it.remoteCount }
    }
    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Filters", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                TextButton(onClick = onReset) { Text("Reset") }
            }

            Text("Source", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item(key = "fs_all") {
                    AppChip(label = "All", selected = ui.selectedSourceId == null, onClick = { onSelectSource(null) })
                }
                items(ui.sources, key = { it.id }) { src ->
                    AppChip(label = src.name, selected = ui.selectedSourceId == src.id, onClick = { onSelectSource(src.id) })
                }
            }

            Text("Protocol", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item(key = "fp_all") {
                    AppChip(label = "All", selected = ui.protocolFilter == null && !ui.rawOnlyFilter, onClick = { onSelectProtocol(null, false) })
                }
                item(key = "fp_raw") {
                    AppChip(label = "Raw only", selected = ui.rawOnlyFilter, onClick = { onSelectProtocol(null, !ui.rawOnlyFilter) })
                }
                items(IrdbIndexEngine.SUPPORTED_PROTOCOLS, key = { it }) { proto ->
                    AppChip(
                        label = proto,
                        selected = ui.protocolFilter == proto && !ui.rawOnlyFilter,
                        onClick = {
                            if (ui.protocolFilter == proto) onSelectProtocol(null, false)
                            else onSelectProtocol(proto, false)
                        },
                    )
                }
            }

            FilterSwitchRow("Collapse exact mirrors", ui.dedupMirrors, onSetDedup)
            FilterSwitchRow("Offline cached only", ui.cachedOnlyFilter, onSetCachedOnly)
            FilterSwitchRow(
                label = if (convertedCount > 0) {
                    "Include Converted (${RemoteDisplayFormat.formatCount(convertedCount)})"
                } else {
                    "Include Converted"
                },
                checked = ui.includeConverted,
                onCheckedChange = onSetIncludeConverted,
            )

            ui.selectedCategory?.let { selectedCat ->
                FilledTonalButton(
                    onClick = { onDownloadCategoryPack(selectedCat) },
                    colors = appTonalButtonColors(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IconLabelContent(AppIcons.Download, "Download $selectedCat offline pack", iconSize = 18.dp, gap = 6.dp)
                }
            }
        }
    }
}

@Composable
private fun FilterSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun MoreCategoriesBottomSheet(
    categoryCount: Int,
    categoryAt: (Int) -> IrdbCategorySummary,
    includeConverted: Boolean,
    onDismiss: () -> Unit,
    onSelectCategory: (String) -> Unit,
) {
    val visible = remember(categoryCount, categoryAt, includeConverted) {
        buildList {
            for (i in 0 until categoryCount) {
                val cat = categoryAt(i)
                if (includeConverted || !cat.isConverted) add(cat)
            }
        }
    }
    AppBottomSheet(onDismiss = onDismiss) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item(key = "mc_hdr") {
                Text("Categories", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
            }
            items(visible, key = { it.name }) { cat ->
                Surface(
                    onClick = { onSelectCategory(cat.name) },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(cat.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            text = RemoteDisplayFormat.formatCount(cat.remoteCount) +
                                if (cat.cachedCount > 0) " · ${RemoteDisplayFormat.formatCount(cat.cachedCount)} offline" else "",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
