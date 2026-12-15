package com.ez.flipperremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import com.ez.flipperremote.subghz.SubGhzTemplateSlot

private const val CLONED_TEMPLATE_ID = "__cloned_layout__"

@Composable
fun SubGhzTemplateDialog(
    request: SubGhzTemplateRequest,
    templates: List<SubGhzRemoteTemplate>,
    allSubItems: List<SavedItem>,
    standaloneSubItems: List<SavedItem>,
    presetRooms: List<String>,
    onDismiss: () -> Unit,
    onCreateRemote: (
        remoteName: String,
        templateId: String,
        slots: List<SubGhzTemplateSlot>,
        room: String?,
        slotItemIds: Map<String, String>,
        customSlotsOverride: List<SubGhzTemplateSlot>,
    ) -> Unit,
    onCopyMap: (String, List<SubGhzTemplateSlot>) -> Unit,
    onCopyNames: (String, List<SubGhzTemplateSlot>) -> Unit,
    onShareMap: (String, List<SubGhzTemplateSlot>) -> Unit,
    onDeleteCustomTemplate: (String) -> Unit,
) {
    val hasCloned = request.clonedSlots.isNotEmpty()
    var selectedTemplateId by remember(request) {
        mutableStateOf(if (hasCloned) CLONED_TEMPLATE_ID else request.initialTemplateId)
    }
    var remoteName by remember(request) { mutableStateOf(request.suggestedName) }
    var selectedRoom by remember(request) { mutableStateOf<String?>("Garage") }
    val slotAssignments = remember(request) { mutableStateMapOf<Int, SavedItem>() }
    var pickingSlotIndex by remember(request) { mutableStateOf<Int?>(null) }
    var creating by remember(request) { mutableStateOf(false) }

    val selectedTemplate = remember(selectedTemplateId, templates) {
        templates.firstOrNull { it.id == selectedTemplateId } ?: templates.first()
    }
    val activeSlots = remember(selectedTemplateId, selectedTemplate, request) {
        if (selectedTemplateId == CLONED_TEMPLATE_ID && hasCloned) request.clonedSlots else selectedTemplate.slots
    }
    val effectiveName = remoteName.trim().ifEmpty { "Garage_New" }
    val pickerCandidates = remember(allSubItems, standaloneSubItems) {
        if (standaloneSubItems.isNotEmpty()) standaloneSubItems else allSubItems
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Key fob template") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                TemplateSelectorRow(
                    hasCloned = hasCloned,
                    clonedLabel = request.clonedLabel,
                    templateCount = templates.size,
                    templateAt = { templates[it] },
                    selectedTemplateId = selectedTemplateId,
                    onSelectTemplate = { id ->
                        selectedTemplateId = id
                        slotAssignments.clear()
                        pickingSlotIndex = null
                    },
                    onDeleteCustomTemplate = { id ->
                        onDeleteCustomTemplate(id)
                        selectedTemplateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID
                        slotAssignments.clear()
                        pickingSlotIndex = null
                    },
                )
                if (selectedTemplateId != CLONED_TEMPLATE_ID) {
                    Text(
                        text = selectedTemplate.description,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = remoteName,
                    onValueChange = { remoteName = it },
                    label = { Text("New Remote Name") },
                    placeholder = { Text("e.g. Garage_2, Gate_Main") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item(key = "__no_room__") {
                        AppChip(label = "No room", selected = selectedRoom == null, onClick = { selectedRoom = null })
                    }
                    items(presetRooms, key = { it }) { room ->
                        AppChip(
                            label = room,
                            selected = selectedRoom == room,
                            onClick = { selectedRoom = if (selectedRoom == room) null else room },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Button Slots (${slotAssignments.size}/${activeSlots.size} bound)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (standaloneSubItems.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                val matched = SubGhzGroupEngine.autoMatchCandidatesToSlots(
                                    remoteName = effectiveName,
                                    slots = activeSlots,
                                    candidates = standaloneSubItems,
                                    allowLooseMatch = true,
                                )
                                slotAssignments.clear()
                                val consumedLabels = mutableSetOf<String>()
                                activeSlots.forEachIndexed { idx, slot ->
                                    if (slot.label !in consumedLabels) {
                                        matched[slot.label]?.let { item ->
                                            slotAssignments[idx] = item
                                            consumedLabels.add(slot.label)
                                        }
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            IconLabelContent(AppIcons.AutoFixHigh, "Auto-Match", iconSize = 16.dp, gap = 4.dp)
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    activeSlots.forEachIndexed { idx, slot ->
                        TemplateSlotRow(
                            slot = slot,
                            assigned = slotAssignments[idx],
                            expectedFile = SubGhzGroupEngine.expectedFileName(effectiveName, slot),
                            onPick = { pickingSlotIndex = idx },
                            onClear = { slotAssignments.remove(idx) },
                        )
                    }
                }
                }
                AppDivider()
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { onCopyMap(effectiveName, activeSlots) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) { IconLabelContent(AppIcons.ContentCopy, "Copy map", iconSize = 14.dp, gap = 4.dp) }
                    OutlinedButton(
                        onClick = { onCopyNames(effectiveName, activeSlots) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("Names", maxLines = 1) }
                    OutlinedButton(
                        onClick = { onShareMap(effectiveName, activeSlots) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) { IconLabelContent(AppIcons.Share, ".txt", iconSize = 14.dp, gap = 4.dp) }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !creating,
                onClick = {
                    if (creating) return@Button
                    creating = true
                    val finalName = remoteName.trim().ifEmpty { "Garage_New" }
                    val customSlots = if (selectedTemplateId == CLONED_TEMPLATE_ID && hasCloned) {
                        request.clonedSlots
                    } else {
                        emptyList()
                    }
                    val slotItemIds = buildMap {
                        slotAssignments.forEach { (idx, item) ->
                            val slot = activeSlots.getOrNull(idx) ?: return@forEach
                            put(slot.label, item.id)
                        }
                    }
                    onCreateRemote(
                        finalName,
                        selectedTemplateId,
                        activeSlots,
                        selectedRoom,
                        slotItemIds,
                        customSlots,
                    )
                },
            ) { Text("Create Remote") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )

    pickingSlotIndex?.let { slotIdx ->
        val slot = activeSlots.getOrNull(slotIdx)
        if (slot != null) {
            ItemPickerDialog(
                title = "Assign .sub Key to '${slot.label}'",
                count = pickerCandidates.size,
                keyAt = { pickerCandidates[it].id },
                titleAt = { pickerCandidates[it].title },
                subtitleAt = { pickerCandidates[it].subtitleDetail },
                emptyText = "No .sub keys in your library yet. Create the template remote now, then capture '${SubGhzGroupEngine.expectedFileName(effectiveName, slot).removeSuffix(".sub")}' on Flipper Zero and import or pull it later.",
                onSelect = { idx ->
                    pickerCandidates.getOrNull(idx)?.let { slotAssignments[slotIdx] = it }
                    pickingSlotIndex = null
                },
                onDismiss = { pickingSlotIndex = null },
            )
        }
    }
}

@Composable
private fun TemplateSelectorRow(
    hasCloned: Boolean,
    clonedLabel: String?,
    templateCount: Int,
    templateAt: (Int) -> SubGhzRemoteTemplate,
    selectedTemplateId: String,
    onSelectTemplate: (String) -> Unit,
    onDeleteCustomTemplate: (String) -> Unit,
) {
    LazyRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasCloned) {
            item(key = CLONED_TEMPLATE_ID) {
                AppChip(
                    label = clonedLabel ?: "Cloned Layout",
                    selected = selectedTemplateId == CLONED_TEMPLATE_ID,
                    onClick = { onSelectTemplate(CLONED_TEMPLATE_ID) },
                )
            }
        }
        items(templateCount, key = { templateAt(it).id }) { idx ->
            val tpl = templateAt(idx)
            val showDel = !tpl.builtIn && selectedTemplateId == tpl.id
            AppChip(
                label = tpl.name,
                selected = selectedTemplateId == tpl.id,
                onClick = { onSelectTemplate(tpl.id) },
                trailingIcon = if (showDel) AppIcons.Delete else null,
                trailingContentDescription = "Delete custom template",
                onTrailingClick = if (showDel) {
                    { onDeleteCustomTemplate(tpl.id) }
                } else null,
            )
        }
    }
}

@Composable
private fun TemplateSlotRow(
    slot: SubGhzTemplateSlot,
    assigned: SavedItem?,
    expectedFile: String,
    onPick: () -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        onClick = onPick,
        shape = RoundedCornerShape(12.dp),
        color = if (assigned != null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(slot.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (slot.subRemKey.isNotEmpty()) {
                        Text("SubRem ${slot.subRemKey}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Text(
                    text = if (assigned != null) "Bound: ${assigned.fileName}" else "Auto-matches $expectedFile · Tap to pick",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (assigned != null) {
                IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) {
                    Icon(AppIcons.Clear, contentDescription = "Clear slot", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
