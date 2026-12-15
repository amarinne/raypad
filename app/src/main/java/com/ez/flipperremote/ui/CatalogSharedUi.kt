package com.ez.flipperremote.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.ir.IrSignal

@Composable
fun SaveRemoteBottomSheet(
    defaultName: String,
    defaultPin: Boolean,
    presetRoomCount: Int,
    presetRoomAt: (Int) -> String,
    onDismiss: () -> Unit,
    onSave: (name: String, room: String?, pin: Boolean) -> Unit,
) {
    var name by remember(defaultName) { mutableStateOf(defaultName) }
    var selectedRoom by remember(defaultName) { mutableStateOf<String?>(null) }
    var pinned by remember(defaultName, defaultPin) { mutableStateOf(defaultPin) }

    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "Save", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = "Room", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item(key = "__room_none__") {
                        AppChip(label = "None", selected = selectedRoom == null, onClick = { selectedRoom = null })
                    }
                    items(presetRoomCount, key = { presetRoomAt(it) }) { idx ->
                        val room = presetRoomAt(idx)
                        AppChip(
                            label = room,
                            selected = selectedRoom == room,
                            onClick = { selectedRoom = if (selectedRoom == room) null else room },
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "Pin", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Switch(checked = pinned, onCheckedChange = { pinned = it })
            }
            Button(
                onClick = { onSave(name.trim(), selectedRoom, pinned) },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp),
            ) { Text("Save", fontWeight = FontWeight.SemiBold) }
        }
    }
}

private val WHITESPACE_REGEX = Regex("\\s+")

fun LazyListScope.catalogSignalInspectorItems(
    signals: List<IrSignal>,
    onTestSignal: (IrSignal) -> Unit,
    isSignalWorking: (String) -> Boolean = { false },
    isSignalHighlighted: (String) -> Boolean = { false },
    onToggleWorking: ((IrSignal) -> Unit)? = null,
    onCopyMessage: ((String) -> Unit)? = null,
) {
    itemsIndexed(signals, key = { idx, sig -> "sig_${idx}_${sig.name}" }) { _, sig ->
        CatalogSignalInspectorRow(
            sig = sig,
            isWorking = isSignalWorking(sig.name),
            isHighlighted = isSignalHighlighted(sig.name),
            onTestSignal = onTestSignal,
            onToggleWorking = onToggleWorking,
            onCopyMessage = onCopyMessage,
        )
    }
}

@Composable
fun CatalogSignalInspectorList(
    signalCount: Int,
    signalAt: (Int) -> IrSignal,
    onTestSignal: (IrSignal) -> Unit,
    modifier: Modifier = Modifier,
    isSignalWorking: (String) -> Boolean = { false },
    isSignalHighlighted: (String) -> Boolean = { false },
    onToggleWorking: ((IrSignal) -> Unit)? = null,
    onCopyMessage: ((String) -> Unit)? = null,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (idx in 0 until signalCount) {
            val sig = signalAt(idx)
            CatalogSignalInspectorRow(
                sig = sig,
                isWorking = isSignalWorking(sig.name),
                isHighlighted = isSignalHighlighted(sig.name),
                onTestSignal = onTestSignal,
                onToggleWorking = onToggleWorking,
                onCopyMessage = onCopyMessage,
            )
        }
    }
}

@Composable
private fun CatalogSignalInspectorRow(
    sig: IrSignal,
    isWorking: Boolean,
    isHighlighted: Boolean,
    onTestSignal: (IrSignal) -> Unit,
    onToggleWorking: ((IrSignal) -> Unit)? = null,
    onCopyMessage: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val specLine = remember(sig) { formatSignalSpecLine(sig) }
    val borderColor = if (isWorking || isHighlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(formatRemoteKeyLabel(sig.name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = specLine,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (sig is IrSignal.Raw) {
                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText(sig.name, sig.data))
                            onCopyMessage?.invoke("Copied ${sig.name} timings")
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(AppIcons.ContentCopy, contentDescription = "Copy raw timings for ${sig.name}", modifier = Modifier.size(16.dp))
                    }
                }
                if (onToggleWorking != null) {
                    AppChip(
                        label = if (isWorking) "Works" else "Mark",
                        selected = isWorking,
                        leadingIcon = if (isWorking) AppIcons.Check else null,
                        onClick = { onToggleWorking(sig) },
                    )
                }
                FilledTonalButton(
                    onClick = { onTestSignal(sig) },
                    colors = appTonalButtonColors(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.height(36.dp).semantics { contentDescription = "Test ${formatRemoteKeyLabel(sig.name)}" },
                ) { IconLabelContent(AppIcons.PlayArrow, "Test", iconSize = 16.dp, gap = 4.dp) }
            }
            if (sig is IrSignal.Raw && sig.data.isNotBlank()) {
                Text(
                    text = sig.data,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                )
            }
        }
    }
}

fun formatSignalSpecLine(sig: IrSignal): String = when (sig) {
    is IrSignal.Parsed -> "${sig.protocol} · ${sig.address} · ${sig.command}"
    is IrSignal.Raw -> {
        val freqK = sig.frequency.toIntOrNull()?.let { "${it / 1000} kHz" } ?: "${sig.frequency} Hz"
        val dutyPct = sig.dutyCycle.toDoubleOrNull()?.let { "${(it * 100).toInt()}%" } ?: sig.dutyCycle
        val count = sig.data.trim().takeIf { it.isNotEmpty() }?.split(WHITESPACE_REGEX)?.size ?: 0
        "$freqK · $dutyPct · $count timings"
    }
}
