package com.ez.flipperremote.ui

import com.ez.flipperremote.catalog.IrdbRemoteEntry

/**
 * Formats catalog preset labels so raw Mi Remote numeric dump IDs (e.g. `125 xm 1 131`)
 * read cleanly in lists, headers, and default save names without altering lookup keys.
 */
internal object CatalogPresetLabel {
    private val RAW_DUMP_MODEL_REGEX = Regex("^\\d+[\\s_]+(xm|kk|mx)[\\s_]+\\d+[\\s_]+\\d+$", RegexOption.IGNORE_CASE)

    fun isRawDumpModel(model: String): Boolean = RAW_DUMP_MODEL_REGEX.matches(model.trim())

    fun singularCategory(category: String): String = when (category.trim()) {
        "TVs" -> "TV"
        "ACs" -> "AC"
        "Fans" -> "Fan"
        "Lights" -> "Light"
        "Projectors" -> "Projector"
        "Audio" -> "Audio"
        "DVDs" -> "DVD"
        "Streaming" -> "Streaming"
        "Air Purifiers" -> "Air Purifier"
        else -> category.trim().removeSuffix("s").ifEmpty { "Remote" }
    }

    fun displayModel(entry: IrdbRemoteEntry, listOrdinal: Int = -1): String {
        if (entry.isStatefulAcPreset) return entry.brand
        if (!isRawDumpModel(entry.model)) return entry.model
        val suffix = if (listOrdinal >= 0) {
            (listOrdinal + 1).toString()
        } else {
            entry.model.trim().split(' ', '_').lastOrNull().orEmpty().ifEmpty { "1" }
        }
        return "${singularCategory(entry.category)} #$suffix"
    }

    fun defaultSaveName(entry: IrdbRemoteEntry): String {
        if (entry.isStatefulAcPreset) return "${entry.brand} AC"
        if (isRawDumpModel(entry.model)) return "${entry.brand} ${singularCategory(entry.category)}"
        return "${entry.brand} ${entry.model}"
    }
}
