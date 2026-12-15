package com.ez.flipperremote.ui

import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzRemoteGroup

internal sealed interface RemoteListEntry {
    val stableKey: String
    val category: DeviceCategory
    val isPinned: Boolean
    val sortTitle: String
    val sortTitleLower: String
    val searchTextLower: String
    val room: String?

    data class Single(val item: SavedItem) : RemoteListEntry {
        override val stableKey: String get() = item.id
        override val category: DeviceCategory get() = item.category
        override val isPinned: Boolean get() = item.isPinned
        override val sortTitle: String = RemoteDisplayFormat.displayTitle(item.title, item.category)
        override val sortTitleLower: String = sortTitle.lowercase()
        override val searchTextLower: String = buildString {
            append(item.title.lowercase())
            append('\n')
            append(sortTitleLower)
            append('\n')
            append(item.subtitleDetail.lowercase())
            if (!item.room.isNullOrEmpty()) {
                append('\n')
                append(item.room.lowercase())
            }
            if (!item.note.isNullOrEmpty()) {
                append('\n')
                append(item.note.lowercase())
            }
            append('\n')
            append(item.category.label.lowercase())
            append('\n')
            append(item.kind.label.lowercase())
        }
        override val room: String? get() = item.room
    }

    data class SubGhzGroup(val group: SubGhzRemoteGroup) : RemoteListEntry {
        override val stableKey: String get() = "subgrp:${group.groupKey}"
        override val category: DeviceCategory get() = group.category
        override val isPinned: Boolean get() = group.isPinned
        override val sortTitle: String = RemoteDisplayFormat.displayTitle(group.displayName, group.category)
        override val sortTitleLower: String = sortTitle.lowercase()
        override val searchTextLower: String = buildString {
            append(group.displayName.lowercase())
            append('\n')
            append(group.summary.lowercase())
            if (!group.room.isNullOrEmpty()) {
                append('\n')
                append(group.room.lowercase())
            }
            if (!group.note.isNullOrEmpty()) {
                append('\n')
                append(group.note.lowercase())
            }
            append('\n')
            append(group.category.label.lowercase())
            for (btn in group.buttons) {
                append('\n')
                append(btn.label.lowercase())
                append('\n')
                append(btn.item.title.lowercase())
            }
        }
        override val room: String? get() = group.room
    }
}

internal data class RemoteListSection(
    val key: String,
    val title: String,
    val entries: List<RemoteListEntry>,
)

internal data class RemoteListLayout(
    val pinnedEntries: List<RemoteListEntry>,
    val pinnedRows: List<List<RemoteListEntry>>,
    val groupedSections: List<RemoteListSection>,
    val scrollAnchors: List<ScrollSectionAnchor>,
)

internal fun buildRemoteListLayout(
    filtered: List<RemoteListEntry>,
    isUnfilteredHome: Boolean,
    navMode: DeviceListNavMode,
): RemoteListLayout {
    val pinnedEntries = if (isUnfilteredHome) {
        filtered.filter { it.isPinned }.sortedBy { it.sortTitleLower }
    } else {
        emptyList()
    }
    val pinnedRows = pinnedEntries.chunked(2)
    val (groupedSections, scrollAnchors) = if (navMode == DeviceListNavMode.AZ_INDEX) {
        val alphaGroups = filtered
            .sortedBy { it.sortTitleLower }
            .groupBy { SectionScrollMath.alphaBucket(it.sortTitle) }
            .toList()
            .sortedWith(compareBy<Pair<String, List<RemoteListEntry>>> { it.first == "#" }.thenBy { it.first })
        val sections = alphaGroups.map { (letter, entries) ->
            RemoteListSection("alpha_$letter", letter, entries)
        }
        val anchors = SectionScrollMath.buildAlphaAnchors(
            pinnedEntryCount = pinnedEntries.size,
            pinnedRowCount = pinnedRows.size,
            letterSections = alphaGroups.map { (letter, entries) -> letter to entries.size },
        ).first
        sections to anchors
    } else {
        val catSource = if (isUnfilteredHome) filtered.sortedBy { it.sortTitleLower } else filtered
        val catGroups = catSource
            .groupBy { it.category }
            .toList()
            .sortedBy { (cat, _) -> cat.sortOrder }
        val sections = catGroups.map { (cat, entries) ->
            RemoteListSection("cat_${cat.name}", cat.label, entries)
        }
        val anchors = SectionScrollMath.buildCategoryAnchors(
            pinnedEntryCount = pinnedEntries.size,
            pinnedRowCount = pinnedRows.size,
            categorySections = catGroups.map { (cat, entries) -> cat to entries.size },
        ).first
        sections to anchors
    }
    return RemoteListLayout(
        pinnedEntries = pinnedEntries,
        pinnedRows = pinnedRows,
        groupedSections = groupedSections,
        scrollAnchors = scrollAnchors,
    )
}
