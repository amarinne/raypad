package com.ez.flipperremote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.catalog.CatalogDisplayItem
import com.ez.flipperremote.catalog.IrdbRemoteEntry

@Composable
internal fun IrStatusBeacon(
    active: Boolean,
    hasIrOutput: Boolean = true,
    onOpenSettings: (() -> Unit)? = null,
) {
    val label = when {
        !hasIrOutput -> "No IR output"
        active -> "IR sent"
        else -> "IR ready"
    }
    val containerColor = when {
        !hasIrOutput -> MaterialTheme.colorScheme.surfaceContainer
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val borderColor = when {
        !hasIrOutput -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val dotColor = when {
        !hasIrOutput -> MaterialTheme.colorScheme.primary
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }
    val textColor = when {
        !hasIrOutput -> MaterialTheme.colorScheme.primary
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = { if (!hasIrOutput) onOpenSettings?.invoke() },
        enabled = !hasIrOutput && onOpenSettings != null,
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.padding(end = 12.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = textColor,
            )
        }
    }
}

@Composable
internal fun CatalogResultsList(
    ui: IrdbUiState,
    onSelectEntry: (IrdbRemoteEntry) -> Unit,
    onQuickBlast: (IrdbRemoteEntry) -> Unit,
    onScanCodes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (ui.results.isEmpty() && !ui.loading) {
            item(key = "empty_results") {
                HeroPanel(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Text(text = "No matching presets", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = onScanCodes, modifier = Modifier.fillMaxWidth()) { Text("Scan codes") }
                }
            }
        } else {
            itemsIndexed(ui.results, key = { _, item -> item.entry.uniqueKey }) { index, item ->
                val isCached = item.entry.isStatefulAcPreset || item.entry.uniqueKey in ui.cachedUniqueKeys
                CatalogResultRow(
                    item = item,
                    listOrdinal = index,
                    isCached = isCached,
                    isBlasting = ui.quickBlastingKey == item.entry.uniqueKey,
                    hideBrandPrefix = ui.selectedBrand != null,
                    onClick = { onSelectEntry(item.entry) },
                    onQuickBlast = { onQuickBlast(item.entry) },
                )
            }
            item(key = "results_scan_footer") {
                OutlinedButton(
                    onClick = onScanCodes,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    val label = ui.parsedQuery.normalizedChip ?: ui.protocolFilter ?: "codes"
                    Text("Scan $label")
                }
            }
        }
    }
}

@Composable
internal fun CatalogResultRow(
    item: CatalogDisplayItem,
    isCached: Boolean,
    isBlasting: Boolean,
    hideBrandPrefix: Boolean = false,
    listOrdinal: Int = -1,
    onClick: () -> Unit,
    onQuickBlast: () -> Unit,
) {
    val entry = item.entry
    val formattedModel = remember(entry.uniqueKey, listOrdinal) {
        CatalogPresetLabel.displayModel(entry, listOrdinal)
    }
    val specLine = remember(entry.uniqueKey, isCached, item.mirrorCount) {
        if (entry.isStatefulAcPreset) {
            "${entry.model} · Offline"
        } else {
            buildString {
                append("${entry.totalButtonCount} keys")
                append(" · ${entry.sourceName}")
                val fp = entry.fingerprints.firstOrNull()
                if (fp != null) {
                    val proto = fp.substringBefore(':')
                    if (proto.isNotBlank()) append(" · $proto")
                } else if (entry.rawSignatures.isNotEmpty()) {
                    append(" · Raw")
                }
                if (item.mirrorCount > 1) append(" · ${item.mirrorCount} copies")
                if (isCached) append(" · Offline")
            }
        }
    }
    val actionLabel = when {
        entry.isStatefulAcPreset -> "Cool 25°"
        isBlasting -> "Fetching"
        else -> "Try"
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (entry.isStatefulAcPreset) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PixelCategoryBadge(category = entry.deviceCategory, size = 34.dp, cornerRadius = 8.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        entry.isStatefulAcPreset -> entry.brand
                        hideBrandPrefix -> formattedModel
                        else -> "${entry.brand} · $formattedModel"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = specLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isCached || entry.isStatefulAcPreset) {
                Button(
                    onClick = onQuickBlast,
                    enabled = !isBlasting,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(36.dp)
                        .semantics { contentDescription = "$actionLabel ${entry.brand} $formattedModel" },
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            } else {
                FilledTonalButton(
                    onClick = onQuickBlast,
                    enabled = !isBlasting,
                    colors = appTonalButtonColors(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(36.dp)
                        .semantics { contentDescription = "Try ${entry.brand} $formattedModel" },
                ) {
                    if (isBlasting) {
                        AppSpinner(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(AppIcons.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Try", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
        }
    }
}
