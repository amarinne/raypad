package com.ez.flipperremote.subghz

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.FlipperFileFormat
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.Locale
import java.util.UUID

@Immutable
data class SubGhzKeyInfo(
    val frequencyHz: Long? = null,
    val protocol: String? = null,
    val bits: Int? = null,
    val teUs: Int? = null,
    val isRaw: Boolean = false,
) {
    val frequencyMhzLabel: String?
        get() {
            val hz = frequencyHz ?: return null
            if (hz <= 0L) return null
            return when (hz) {
                433_920_000L -> "433.92 MHz"
                315_000_000L -> "315.00 MHz"
                868_350_000L -> "868.35 MHz"
                390_000_000L -> "390.00 MHz"
                else -> {
                    val hundredths = kotlin.math.round(hz / 10_000.0).toLong()
                    val whole = hundredths / 100L
                    val frac = (hundredths % 100L).toInt()
                    val sb = StringBuilder(12)
                    sb.append(whole).append('.')
                    if (frac < 10) sb.append('0')
                    sb.append(frac).append(" MHz")
                    sb.toString()
                }
            }
        }

    fun shortSummary(): String {
        val freq = frequencyMhzLabel
        val proto = when {
            isRaw -> "RAW"
            !protocol.isNullOrBlank() -> protocol
            else -> null
        }
        val bitVal = if (!isRaw && bits != null && bits > 0) bits else null
        if (freq == null && proto == null && bitVal == null) return "Sub-GHz · Flipper"
        val sb = StringBuilder(32)
        if (freq != null) sb.append(freq)
        if (proto != null) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(proto)
        }
        if (bitVal != null) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(bitVal).append("-bit")
        }
        return sb.toString()
    }
}

@Serializable
enum class SubGhzButtonRole(val sortOrder: Int) {
    UP(0),
    STOP(1),
    DOWN(2),
    UNLOCK(3),
    LOCK(4),
    POWER(5),
    LIGHT(6),
    SPEED(7),
    OTHER(8),
}

@Serializable
@Immutable
data class SubGhzTemplateSlot(
    val label: String,
    val suffix: String,
    val role: SubGhzButtonRole,
    val subRemKey: String = "",
)

@Serializable
@Immutable
data class SubGhzRemoteTemplate(
    val id: String,
    val name: String,
    val description: String,
    val slots: List<SubGhzTemplateSlot>,
    val builtIn: Boolean = false,
)

@Serializable
@Immutable
data class SubGhzRemoteShell(
    val name: String,
    val templateId: String,
    val room: String? = null,
    val pinned: Boolean = false,
    val customSlots: List<SubGhzTemplateSlot> = emptyList(),
    val note: String? = null,
    val imageFileName: String? = null,
    @Transient val resolvedImagePath: String? = null,
)

@Immutable
data class SubGhzRemoteButton(
    val item: SavedItem,
    val label: String,
    val role: SubGhzButtonRole,
    val info: SubGhzKeyInfo,
)

@Immutable
data class SubGhzRemoteGroup(
    val groupKey: String,
    val displayName: String,
    val buttons: List<SubGhzRemoteButton>,
    val isPinned: Boolean,
    val room: String?,
    val category: DeviceCategory,
    val summary: String,
    val isExplicitGroup: Boolean,
    val templateId: String? = null,
    val templateSlots: List<SubGhzTemplateSlot> = emptyList(),
    val isShell: Boolean = false,
    val note: String? = null,
    val imagePath: String? = null,
) {
    val memberIds: List<String> get() = buttons.map { it.item.id }
    val primaryCategory: DeviceCategory get() = category

    fun hasShutterLayout(): Boolean {
        val roles = (buttons.map { it.role } + templateSlots.map { it.role }).toSet()
        return (SubGhzButtonRole.UP in roles && SubGhzButtonRole.DOWN in roles) ||
            (SubGhzButtonRole.LOCK in roles && SubGhzButtonRole.UNLOCK in roles)
    }

    fun buttonForSlot(slot: SubGhzTemplateSlot): SubGhzRemoteButton? {
        if (templateSlots.isNotEmpty() && slot in templateSlots) {
            return SubGhzGroupEngine.matchButtonsToSlots(templateSlots, buttons)[slot]
        }
        buttons.firstOrNull { SubGhzGroupEngine.buttonMatchesSlotExact(it, slot) }?.let { return it }
        if (slot.role != SubGhzButtonRole.OTHER) {
            val sameRoleSlots = templateSlots.count { it.role == slot.role }
            if (sameRoleSlots <= 1) {
                buttons.firstOrNull { it.role == slot.role }?.let { return it }
            }
        }
        return null
    }
}

/**
 * Pure-Kotlin parser, auto-grouper, reusable 4-button template engine, and Momentum Sub-GHz Remote
 * map exporter for `.sub` keys.
 *
 * Groups single-action captures (e.g. `Home_garage_door_up`, `Home_garage_door_down`, `Home_garage_door_lock`,
 * `Home_garage_door_unlock`) into clean multi-button remotes and lets users stamp reusable 4-button
 * templates while keeping every underlying `.sub` file standard and lossless for Official Flipper.
 */
object SubGhzGroupEngine {
    const val UNGROUPED_SENTINEL = "__SINGLE__"
    const val TEMPLATE_GARAGE_4_ID = "builtin_garage_4"
    const val TEMPLATE_GATE_STOP_4_ID = "builtin_gate_stop_4"
    const val TEMPLATE_ABCD_4_ID = "builtin_abcd_4"

    val builtInTemplates: List<SubGhzRemoteTemplate> = listOf(
        SubGhzRemoteTemplate(
            id = TEMPLATE_GARAGE_4_ID,
            name = "4-Key Garage / Shutter",
            description = "Up · Down · Unlock · Lock (common 433 MHz rolling shutter & garage keyfob)",
            slots = listOf(
                SubGhzTemplateSlot("Up", "up", SubGhzButtonRole.UP, "UP"),
                SubGhzTemplateSlot("Down", "down", SubGhzButtonRole.DOWN, "DOWN"),
                SubGhzTemplateSlot("Unlock", "unlock", SubGhzButtonRole.UNLOCK, "LEFT"),
                SubGhzTemplateSlot("Lock", "lock", SubGhzButtonRole.LOCK, "RIGHT"),
            ),
            builtIn = true,
        ),
        SubGhzRemoteTemplate(
            id = TEMPLATE_GATE_STOP_4_ID,
            name = "4-Key Gate + Stop",
            description = "Up · Stop · Down · Lock (motorized gate / awning remote)",
            slots = listOf(
                SubGhzTemplateSlot("Up", "up", SubGhzButtonRole.UP, "UP"),
                SubGhzTemplateSlot("Stop", "stop", SubGhzButtonRole.STOP, "OK"),
                SubGhzTemplateSlot("Down", "down", SubGhzButtonRole.DOWN, "DOWN"),
                SubGhzTemplateSlot("Lock", "lock", SubGhzButtonRole.LOCK, "RIGHT"),
            ),
            builtIn = true,
        ),
        SubGhzRemoteTemplate(
            id = TEMPLATE_ABCD_4_ID,
            name = "4-Key Fob A / B / C / D",
            description = "A · B · C · D (generic 4-channel 433 MHz keyfob)",
            slots = listOf(
                SubGhzTemplateSlot("A", "a", SubGhzButtonRole.OTHER, "UP"),
                SubGhzTemplateSlot("B", "b", SubGhzButtonRole.OTHER, "DOWN"),
                SubGhzTemplateSlot("C", "c", SubGhzButtonRole.OTHER, "LEFT"),
                SubGhzTemplateSlot("D", "d", SubGhzButtonRole.OTHER, "RIGHT"),
            ),
            builtIn = true,
        ),
    )

    fun allTemplates(customTemplates: List<SubGhzRemoteTemplate>): List<SubGhzRemoteTemplate> {
        val seen = builtInTemplates.map { it.id }.toSet()
        return builtInTemplates + customTemplates.filter { it.id !in seen }
    }

    fun resolveTemplate(
        templateId: String?,
        customTemplates: List<SubGhzRemoteTemplate> = emptyList(),
    ): SubGhzRemoteTemplate? {
        if (templateId.isNullOrBlank()) return null
        return allTemplates(customTemplates).firstOrNull { it.id == templateId }
    }

    private val NON_ALNUM_LOWER_REGEX = Regex("[^a-z0-9]+")
    private val SPACE_OR_HYPHEN_REGEX = Regex("[\\s\\-]+")
    private val GROUP_SEP_REGEX = Regex("[\\s_\\-]+")

    fun sanitizeFileStem(rawName: String): String {
        val len = rawName.length
        if (len == 0) return "Garage_Remote"
        val out = CharArray(len)
        var n = 0
        var prevUnderscore = true
        for (i in 0 until len) {
            val c = rawName[i]
            val valid = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '.' || c == '-'
            if (valid) {
                out[n++] = c
                prevUnderscore = false
            } else if (!prevUnderscore) {
                out[n++] = '_'
                prevUnderscore = true
            }
        }
        while (n > 0 && out[n - 1] == '_') n--
        val cleaned = String(out, 0, n)
            .replace(Regex("\\.{2,}"), "_")
            .trimStart('.', '_')
            .trimEnd('_')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "Garage_Remote" else cleaned
    }

    fun expectedFileName(remoteName: String, slot: SubGhzTemplateSlot): String {
        val stem = sanitizeFileStem(remoteName)
        val suffix = slot.suffix.trim()
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_LOWER_REGEX, "_")
            .trim('_')
            .ifEmpty {
                slot.label.lowercase(Locale.ROOT).replace(NON_ALNUM_LOWER_REGEX, "_").trim('_').ifEmpty { "key" }
            }
        return "${stem}_${suffix}.sub"
    }

    fun expectedFileNames(
        remoteName: String,
        slots: List<SubGhzTemplateSlot>,
    ): List<Pair<SubGhzTemplateSlot, String>> = slots.map { slot -> slot to expectedFileName(remoteName, slot) }

    fun createTemplateFromGroup(
        group: SubGhzRemoteGroup,
        templateName: String,
        id: String = "custom_${UUID.randomUUID().toString().replace("-", "").take(12)}",
    ): SubGhzRemoteTemplate {
        val sourceSlots = if (group.templateSlots.isNotEmpty() && group.buttons.size <= group.templateSlots.size) {
            group.templateSlots
        } else {
            val subRemKeys = listOf("UP", "DOWN", "LEFT", "RIGHT", "OK")
            val usedKeys = mutableSetOf<String>()
            group.buttons.map { btn ->
                val preferred = when (btn.role) {
                    SubGhzButtonRole.UP -> "UP"
                    SubGhzButtonRole.DOWN -> "DOWN"
                    SubGhzButtonRole.UNLOCK, SubGhzButtonRole.LIGHT -> "LEFT"
                    SubGhzButtonRole.LOCK -> "RIGHT"
                    SubGhzButtonRole.STOP, SubGhzButtonRole.POWER -> "OK"
                    else -> ""
                }
                val key = when {
                    preferred.isNotEmpty() && preferred !in usedKeys -> preferred.also { usedKeys.add(it) }
                    else -> subRemKeys.firstOrNull { it !in usedKeys }?.also { usedKeys.add(it) }.orEmpty()
                }
                val suffix = btn.label.lowercase(Locale.ROOT)
                    .replace(NON_ALNUM_LOWER_REGEX, "_")
                    .trim('_')
                    .ifEmpty { "btn" }
                SubGhzTemplateSlot(
                    label = btn.label,
                    suffix = suffix,
                    role = btn.role,
                    subRemKey = key,
                )
            }
        }
        val desc = sourceSlots.joinToString(" · ") { it.label }
        return SubGhzRemoteTemplate(
            id = id,
            name = templateName.trim().ifEmpty { "${group.displayName} Template" },
            description = desc.ifEmpty { "Custom Sub-GHz layout" },
            slots = sourceSlots,
            builtIn = false,
        )
    }

    /**
     * Auto-matches candidate `.sub` files against template slots.
     * Prefers candidates whose filename prefix matches `remoteName`, then falls back to matching
     * standalone candidates by action suffix/role if `allowLooseMatch` is true.
     */
    fun autoMatchCandidatesToSlots(
        remoteName: String,
        slots: List<SubGhzTemplateSlot>,
        candidates: List<SavedItem>,
        allowLooseMatch: Boolean = true,
    ): Map<String, SavedItem> {
        if (slots.isEmpty() || candidates.isEmpty()) return emptyMap()
        val normTarget = sanitizeFileStem(remoteName).lowercase(Locale.ROOT)
        val roleCounts = slots.groupingBy { it.role }.eachCount()
        val usedIds = mutableSetOf<String>()
        val result = linkedMapOf<String, SavedItem>()

        fun tryMatch(pool: List<SavedItem>) {
            // Pass 1: exact suffix or label match across all slots.
            for (slot in slots) {
                if (slot.label in result) continue
                val suffixNorm = slot.suffix.trim().lowercase(Locale.ROOT)
                val match = pool.firstOrNull { item ->
                    if (item.id in usedIds) return@firstOrNull false
                    val parsed = inferPrefixAndAction(item.title)
                    val tailNorm = item.title.trim().trimEnd('_').lowercase(Locale.ROOT)
                    val suffixHit = suffixNorm.isNotEmpty() && (
                        tailNorm.endsWith("_$suffixNorm") ||
                            tailNorm.endsWith("-$suffixNorm") ||
                            tailNorm == suffixNorm
                        )
                    val labelHit = parsed?.second?.equals(slot.label, ignoreCase = true) == true ||
                        item.buttonLabel?.trim()?.equals(slot.label, ignoreCase = true) == true
                    suffixHit || labelHit
                }
                if (match != null) {
                    result[slot.label] = match
                    usedIds.add(match.id)
                }
            }
            // Pass 2: fallback to role only when unique among template slots and still unmatched.
            for (slot in slots) {
                if (slot.label in result) continue
                if (slot.role == SubGhzButtonRole.OTHER || roleCounts[slot.role] != 1) continue
                val match = pool.firstOrNull { item ->
                    if (item.id in usedIds) return@firstOrNull false
                    val parsed = inferPrefixAndAction(item.title)
                    val role = item.buttonLabel?.trim()?.takeIf { it.isNotEmpty() }?.let(::inferRoleFromLabel)
                        ?: parsed?.third
                    role == slot.role
                }
                if (match != null) {
                    result[slot.label] = match
                    usedIds.add(match.id)
                }
            }
        }

        val prefixPool = candidates.filter { item ->
            val stem = sanitizeFileStem(item.title).lowercase(Locale.ROOT)
            val parsedPrefix = inferPrefixAndAction(item.title)?.first?.let(::sanitizeFileStem)?.lowercase(Locale.ROOT)
            parsedPrefix == normTarget || stem.startsWith("${normTarget}_")
        }
        tryMatch(prefixPool)

        if (allowLooseMatch && result.size < slots.size) {
            tryMatch(candidates)
        }
        return result
    }

    internal fun buttonMatchesSlotExact(button: SubGhzRemoteButton, slot: SubGhzTemplateSlot): Boolean {
        if (button.label.equals(slot.label, ignoreCase = true)) return true
        val suffixNorm = slot.suffix.trim().lowercase(Locale.ROOT)
        if (suffixNorm.isEmpty()) return false
        val tailNorm = button.item.title.trim().trimEnd('_').lowercase(Locale.ROOT)
        return tailNorm.endsWith("_$suffixNorm") ||
            tailNorm.endsWith("-$suffixNorm") ||
            tailNorm == suffixNorm
    }

    internal fun matchButtonsToSlots(
        slots: List<SubGhzTemplateSlot>,
        buttons: List<SubGhzRemoteButton>,
    ): Map<SubGhzTemplateSlot, SubGhzRemoteButton> {
        if (slots.isEmpty() || buttons.isEmpty()) return emptyMap()
        val roleCounts = slots.groupingBy { it.role }.eachCount()
        val matched = linkedMapOf<SubGhzTemplateSlot, SubGhzRemoteButton>()
        val usedButtonIds = mutableSetOf<String>()

        // Pass 1: exact label or suffix across all slots.
        for (slot in slots) {
            if (slot in matched) continue
            val hit = buttons.firstOrNull { it.item.id !in usedButtonIds && buttonMatchesSlotExact(it, slot) }
            if (hit != null) {
                matched[slot] = hit
                usedButtonIds.add(hit.item.id)
            }
        }
        // Pass 2: unique role fallback across remaining unmatched slots.
        for (slot in slots) {
            if (slot in matched) continue
            if (slot.role == SubGhzButtonRole.OTHER || roleCounts[slot.role] != 1) continue
            val hit = buttons.firstOrNull { it.item.id !in usedButtonIds && it.role == slot.role }
            if (hit != null) {
                matched[slot] = hit
                usedButtonIds.add(hit.item.id)
            }
        }
        return matched
    }

    private val twoTokenSuffixes = mapOf(
        "all_off" to ("All Off" to SubGhzButtonRole.POWER),
        "fan_off" to ("Fan Off" to SubGhzButtonRole.POWER),
        "power_off" to ("Power Off" to SubGhzButtonRole.POWER),
        "power_on" to ("Power On" to SubGhzButtonRole.POWER),
        "light_on" to ("Light On" to SubGhzButtonRole.LIGHT),
        "light_off" to ("Light Off" to SubGhzButtonRole.LIGHT),
        "speed_1" to ("Speed 1" to SubGhzButtonRole.SPEED),
        "speed_2" to ("Speed 2" to SubGhzButtonRole.SPEED),
        "speed_3" to ("Speed 3" to SubGhzButtonRole.SPEED),
        "speed_4" to ("Speed 4" to SubGhzButtonRole.SPEED),
        "speed_5" to ("Speed 5" to SubGhzButtonRole.SPEED),
        "speed_6" to ("Speed 6" to SubGhzButtonRole.SPEED),
        "timer_1h" to ("Timer 1H" to SubGhzButtonRole.OTHER),
        "timer_2h" to ("Timer 2H" to SubGhzButtonRole.OTHER),
        "timer_4h" to ("Timer 4H" to SubGhzButtonRole.OTHER),
        "timer_8h" to ("Timer 8H" to SubGhzButtonRole.OTHER),
    )

    private val oneTokenSuffixes = mapOf(
        "up" to ("Up" to SubGhzButtonRole.UP),
        "open" to ("Open" to SubGhzButtonRole.UP),
        "raise" to ("Up" to SubGhzButtonRole.UP),
        "down" to ("Down" to SubGhzButtonRole.DOWN),
        "close" to ("Close" to SubGhzButtonRole.DOWN),
        "lower" to ("Down" to SubGhzButtonRole.DOWN),
        "stop" to ("Stop" to SubGhzButtonRole.STOP),
        "pause" to ("Stop" to SubGhzButtonRole.STOP),
        "halt" to ("Stop" to SubGhzButtonRole.STOP),
        "lock" to ("Lock" to SubGhzButtonRole.LOCK),
        "arm" to ("Lock" to SubGhzButtonRole.LOCK),
        "unlock" to ("Unlock" to SubGhzButtonRole.UNLOCK),
        "disarm" to ("Unlock" to SubGhzButtonRole.UNLOCK),
        "power" to ("Power" to SubGhzButtonRole.POWER),
        "pwr" to ("Power" to SubGhzButtonRole.POWER),
        "on" to ("On" to SubGhzButtonRole.POWER),
        "off" to ("Off" to SubGhzButtonRole.POWER),
        "light" to ("Light" to SubGhzButtonRole.LIGHT),
        "lamp" to ("Light" to SubGhzButtonRole.LIGHT),
        "forward" to ("Forward" to SubGhzButtonRole.OTHER),
        "reverse" to ("Reverse" to SubGhzButtonRole.OTHER),
        "breeze" to ("Breeze" to SubGhzButtonRole.OTHER),
        "swing" to ("Swing" to SubGhzButtonRole.OTHER),
        "mode" to ("Mode" to SubGhzButtonRole.OTHER),
        "timer" to ("Timer" to SubGhzButtonRole.OTHER),
        "mute" to ("Mute" to SubGhzButtonRole.OTHER),
        "bell" to ("Bell" to SubGhzButtonRole.OTHER),
        "chime" to ("Chime" to SubGhzButtonRole.OTHER),
        "a" to ("A" to SubGhzButtonRole.OTHER),
        "b" to ("B" to SubGhzButtonRole.OTHER),
        "c" to ("C" to SubGhzButtonRole.OTHER),
        "d" to ("D" to SubGhzButtonRole.OTHER),
        "1" to ("1" to SubGhzButtonRole.SPEED),
        "2" to ("2" to SubGhzButtonRole.SPEED),
        "3" to ("3" to SubGhzButtonRole.SPEED),
        "4" to ("4" to SubGhzButtonRole.SPEED),
        "5" to ("5" to SubGhzButtonRole.SPEED),
        "6" to ("6" to SubGhzButtonRole.SPEED),
    )

    fun parseKeyInfo(content: String): SubGhzKeyInfo {
        val len = content.length
        if (len == 0) return SubGhzKeyInfo()
        var freq: Long? = null
        var protocol: String? = null
        var bits: Int? = null
        var te: Int? = null
        var isRaw = false
        var pos = 0
        while (pos < len) {
            var lineEnd = content.indexOf('\n', pos)
            if (lineEnd < 0) lineEnd = len
            var s = pos
            var e = lineEnd
            pos = lineEnd + 1
            while (s < e && content[s] <= ' ') s++
            while (e > s && content[e - 1] <= ' ') e--
            if (s >= e || content[s] == '#') continue
            var colon = -1
            for (ci in s until e) {
                if (content[ci] == ':') {
                    colon = ci
                    break
                }
            }
            if (colon <= s) continue
            var ke = colon
            while (ke > s && content[ke - 1] <= ' ') ke--
            var vs = colon + 1
            while (vs < e && content[vs] <= ' ') vs++
            when (ke - s) {
                2 -> if (content.regionMatches(s, "te", 0, 2, ignoreCase = true)) {
                    te = parsePositiveIntSlice(content, vs, e)
                }
                3 -> if (content.regionMatches(s, "bit", 0, 3, ignoreCase = true)) {
                    bits = parsePositiveIntSlice(content, vs, e)
                }
                8 -> when {
                    content.regionMatches(s, "filetype", 0, 8, ignoreCase = true) -> {
                        if (containsIgnoreCaseSlice(content, vs, e, "RAW")) isRaw = true
                    }
                    content.regionMatches(s, "protocol", 0, 8, ignoreCase = true) -> {
                        val v = content.substring(vs, e)
                        protocol = v
                        if (v.equals("RAW", ignoreCase = true)) isRaw = true
                    }
                }
                9 -> if (content.regionMatches(s, "frequency", 0, 9, ignoreCase = true)) {
                    freq = parsePositiveLongSlice(content, vs, e)
                }
            }
        }
        return SubGhzKeyInfo(
            frequencyHz = freq,
            protocol = protocol,
            bits = bits,
            teUs = te,
            isRaw = isRaw,
        )
    }

    private fun parsePositiveIntSlice(s: String, start: Int, end: Int): Int? {
        if (start >= end) return null
        var v = 0
        for (i in start until end) {
            val d = s[i] - '0'
            if (d !in 0..9) return null
            if (v > (Int.MAX_VALUE - d) / 10) return null
            v = v * 10 + d
        }
        return v.takeIf { it > 0 }
    }

    private fun parsePositiveLongSlice(s: String, start: Int, end: Int): Long? {
        if (start >= end) return null
        var v = 0L
        for (i in start until end) {
            val d = s[i] - '0'
            if (d !in 0..9) return null
            if (v > (Long.MAX_VALUE - d) / 10L) return null
            v = v * 10L + d
        }
        return v.takeIf { it > 0L }
    }

    private fun containsIgnoreCaseSlice(s: String, start: Int, end: Int, needle: String): Boolean {
        val nLen = needle.length
        if (end - start < nLen) return false
        for (i in start..end - nLen) {
            if (s.regionMatches(i, needle, 0, nLen, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Splits a `.sub` filename stem into `(rawPrefix, buttonLabel, role)` if it ends with a known
     * multi-button action suffix (handles trailing underscores such as `Shutter_main_lock_`).
     */
    fun inferPrefixAndAction(rawTitle: String): Triple<String, String, SubGhzButtonRole>? {
        val len = rawTitle.length
        var start = 0
        var end = len
        while (start < end && isTitleSep(rawTitle[start])) start++
        while (end > start && isTitleSep(rawTitle[end - 1])) end--
        if (start >= end) return null

        // Scan backwards for the last token [t1Start, end)
        var t1Start = end
        while (t1Start > start && !isTitleSep(rawTitle[t1Start - 1])) t1Start--
        if (t1Start <= start) return null // fewer than 2 tokens

        // Find end of preceding token [..., p1End)
        var p1End = t1Start
        while (p1End > start && isTitleSep(rawTitle[p1End - 1])) p1End--
        if (p1End <= start) return null

        // Check if there is a 3rd token before the last 2 tokens for twoTokenSuffixes
        var t2Start = p1End
        while (t2Start > start && !isTitleSep(rawTitle[t2Start - 1])) t2Start--
        val tail1 = asciiLowerSlice(rawTitle, t1Start, end)
        if (t2Start > start) {
            var p2End = t2Start
            while (p2End > start && isTitleSep(rawTitle[p2End - 1])) p2End--
            if (p2End > start) {
                val tail2 = asciiLowerSlice(rawTitle, t2Start, p1End) + "_" + tail1
                twoTokenSuffixes[tail2]?.let { (label, role) ->
                    val prefix = normalizePrefixWithUnderscores(rawTitle, start, p2End)
                    if (prefix.isNotEmpty()) return Triple(prefix, label, role)
                }
            }
        }

        oneTokenSuffixes[tail1]?.let { (label, role) ->
            val prefix = normalizePrefixWithUnderscores(rawTitle, start, p1End)
            if (prefix.isNotEmpty()) return Triple(prefix, label, role)
        }
        return null
    }

    private fun isTitleSep(c: Char): Boolean = c == '_' || c == '-' || c.isWhitespace()

    private fun asciiLowerSlice(s: String, start: Int, end: Int): String {
        val n = end - start
        var needsCopy = false
        for (i in start until end) {
            val c = s[i]
            if (c in 'A'..'Z' || c.code >= 128) {
                needsCopy = true
                break
            }
        }
        if (!needsCopy) return s.substring(start, end)
        val chars = CharArray(n)
        for (i in 0 until n) {
            val c = s[start + i]
            if (c.code >= 128) return s.substring(start, end).lowercase(Locale.ROOT)
            chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        }
        return String(chars)
    }

    private fun normalizePrefixWithUnderscores(s: String, start: Int, end: Int): String {
        if (start >= end) return ""
        var clean = true
        var prevUnderscore = false
        for (i in start until end) {
            val c = s[i]
            if (c == '_') {
                if (prevUnderscore) {
                    clean = false
                    break
                }
                prevUnderscore = true
            } else if (c == '-' || c.isWhitespace()) {
                clean = false
                break
            } else {
                prevUnderscore = false
            }
        }
        if (clean) return s.substring(start, end)
        val out = CharArray(end - start)
        var n = 0
        var prevSep = false
        for (i in start until end) {
            val c = s[i]
            if (isTitleSep(c)) {
                if (!prevSep) {
                    out[n++] = '_'
                    prevSep = true
                }
            } else {
                out[n++] = c
                prevSep = false
            }
        }
        return String(out, 0, n)
    }

    fun inferRoleFromLabel(label: String): SubGhzButtonRole {
        val norm = label.trim().lowercase(Locale.ROOT).replace(SPACE_OR_HYPHEN_REGEX, "_").trim('_')
        twoTokenSuffixes[norm]?.let { return it.second }
        oneTokenSuffixes[norm]?.let { return it.second }
        val tokens = norm.split('_').filter { it.isNotEmpty() }.toSet()
        return when {
            "unlock" in tokens || "disarm" in tokens -> SubGhzButtonRole.UNLOCK
            "lock" in tokens || "arm" in tokens -> SubGhzButtonRole.LOCK
            "up" in tokens || "open" in tokens || "raise" in tokens -> SubGhzButtonRole.UP
            "down" in tokens || "close" in tokens || "lower" in tokens -> SubGhzButtonRole.DOWN
            "stop" in tokens || "pause" in tokens || "halt" in tokens -> SubGhzButtonRole.STOP
            "light" in tokens || "lamp" in tokens -> SubGhzButtonRole.LIGHT
            "power" in tokens || "pwr" in tokens || "off" in tokens || "on" in tokens -> SubGhzButtonRole.POWER
            "speed" in tokens -> SubGhzButtonRole.SPEED
            else -> SubGhzButtonRole.OTHER
        }
    }

    fun prettifyGroupName(rawPrefix: String): String {
        val len = rawPrefix.length
        if (len == 0) return rawPrefix
        val out = CharArray(len)
        var n = 0
        var prevSpace = true
        for (i in 0 until len) {
            val c = rawPrefix[i]
            if (c == '_' || c.isWhitespace()) {
                if (!prevSpace) {
                    out[n++] = ' '
                    prevSpace = true
                }
            } else {
                out[n++] = c
                prevSpace = false
            }
        }
        while (n > 0 && out[n - 1] == ' ') n--
        return if (n == 0) rawPrefix else String(out, 0, n)
    }

    private fun canonicalGroupKey(rawName: String): String {
        val trimmed = rawName.trim().lowercase(Locale.ROOT)
        return trimmed.replace(GROUP_SEP_REGEX, "_").trim('_').ifEmpty { trimmed }
    }

    /**
     * Groups `.sub` items into multi-button remotes (including template shells) and returns
     * `(groups, standaloneItems)`.
     */
    fun buildGroups(
        subItems: List<SavedItem>,
        shells: List<SubGhzRemoteShell> = emptyList(),
        customTemplates: List<SubGhzRemoteTemplate> = emptyList(),
    ): Pair<List<SubGhzRemoteGroup>, List<SavedItem>> {
        val hasShells = shells.isNotEmpty()
        fun meaningfulStemOrNull(rawName: String): String? {
            val stem = sanitizeFileStem(rawName).lowercase(Locale.ROOT)
            if (stem != "garage_remote") return stem
            // Only allow matching the fallback stem when the input itself is actually "Garage Remote".
            return if (canonicalGroupKey(rawName) == "garage_remote") stem else null
        }
        val shellsByName = if (hasShells) shells.associateBy { it.name.trim().lowercase(Locale.ROOT) } else emptyMap()
        val shellsByCanonical = if (hasShells) shells.associateBy { canonicalGroupKey(it.name) } else emptyMap()
        val shellsByStem = if (hasShells) {
            buildMap {
                for (shell in shells) {
                    meaningfulStemOrNull(shell.name)?.let { put(it, shell) }
                }
            }
        } else {
            emptyMap()
        }
        val explicitBuckets = linkedMapOf<String, MutableList<SavedItem>>()
        val explicitDisplayNames = linkedMapOf<String, String>()
        val autoCandidates = linkedMapOf<String, MutableList<Pair<SavedItem, Triple<String, String, SubGhzButtonRole>>>>()
        val standalone = mutableListOf<SavedItem>()

        fun findMatchingShell(rawName: String): SubGhzRemoteShell? {
            if (!hasShells) return null
            val trimmedLower = rawName.trim().lowercase(Locale.ROOT)
            return shellsByName[trimmedLower]
                ?: shellsByCanonical[canonicalGroupKey(rawName)]
                ?: meaningfulStemOrNull(rawName)?.let { shellsByStem[it] }
        }

        fun addToExplicitBucket(rawGroupName: String, item: SavedItem) {
            val matchingShell = findMatchingShell(rawGroupName)
            val resolvedName = matchingShell?.name?.trim() ?: rawGroupName.trim()
            val bucketKey = canonicalGroupKey(resolvedName)
            if (matchingShell != null || bucketKey !in explicitDisplayNames) {
                explicitDisplayNames[bucketKey] = resolvedName
            }
            explicitBuckets.getOrPut(bucketKey) { mutableListOf() }.add(item)
        }

        for (item in subItems) {
            if (item.kind != ItemKind.SUB_GHZ) continue
            val explicit = item.subGhzGroup?.trim()
            when {
                explicit == UNGROUPED_SENTINEL -> standalone.add(item)
                !explicit.isNullOrEmpty() -> addToExplicitBucket(explicit, item)
                else -> {
                    val parsed = inferPrefixAndAction(item.title)
                    if (parsed != null) {
                        val matchingShell = if (hasShells) {
                            findMatchingShell(parsed.first) ?: findMatchingShell(prettifyGroupName(parsed.first))
                        } else {
                            null
                        }
                        if (matchingShell != null) {
                            addToExplicitBucket(matchingShell.name, item)
                        } else {
                            val key = parsed.first.lowercase(Locale.ROOT)
                            autoCandidates.getOrPut(key) { mutableListOf() }.add(item to parsed)
                        }
                    } else {
                        standalone.add(item)
                    }
                }
            }
        }

        val groups = mutableListOf<SubGhzRemoteGroup>()
        val emittedShellNames = mutableSetOf<String>()

        // Explicit user-managed groups (optionally backed by a template shell)
        for ((bucketKey, members) in explicitBuckets) {
            val groupName = explicitDisplayNames[bucketKey] ?: bucketKey
            val shell = findMatchingShell(groupName)
            if (shell != null) emittedShellNames.add(shell.name.trim().lowercase(Locale.ROOT))
            val template = resolveTemplate(shell?.templateId, customTemplates)
            val slots = shell?.customSlots?.ifEmpty { template?.slots.orEmpty() }.orEmpty()
            val buttons = members.map { item ->
                val inferred = inferPrefixAndAction(item.title)
                val label = item.buttonLabel?.trim()?.ifEmpty { null }
                    ?: inferred?.second
                    ?: item.title.removePrefix(groupName).trim('_', '-', ' ').ifEmpty { item.title }
                val role = inferRoleFromLabel(label)
                SubGhzRemoteButton(
                    item = item,
                    label = label,
                    role = role,
                    info = item.subGhzInfo ?: SubGhzKeyInfo(),
                )
            }.sortedWith(buttonComparator())
            groups.add(
                createGroup(
                    key = "explicit:$groupName",
                    displayName = groupName,
                    buttons = buttons,
                    isExplicit = true,
                    shell = shell,
                    template = template,
                    templateSlots = slots,
                )
            )
        }

        // Empty template shells awaiting .sub key assignments
        for (shell in shells) {
            val normShell = shell.name.trim().lowercase(Locale.ROOT)
            if (normShell.isEmpty() || !emittedShellNames.add(normShell)) continue
            val template = resolveTemplate(shell.templateId, customTemplates)
            val slots = shell.customSlots.ifEmpty { template?.slots.orEmpty() }
            groups.add(
                createGroup(
                    key = "explicit:${shell.name}",
                    displayName = shell.name,
                    buttons = emptyList(),
                    isExplicit = true,
                    shell = shell,
                    template = template,
                    templateSlots = slots,
                )
            )
        }

        // Auto-detected multi-button groups (>= 2 matching keys)
        for ((normPrefix, pairs) in autoCandidates) {
            if (pairs.size < 2) {
                for (i in pairs.indices) standalone.add(pairs[i].first)
                continue
            }
            val displayName = prettifyGroupName(pairs[0].second.first)
            val buttons = ArrayList<SubGhzRemoteButton>(pairs.size)
            for (i in pairs.indices) {
                val (item, parsed) = pairs[i]
                val label = item.buttonLabel?.trim()?.ifEmpty { null } ?: parsed.second
                val role = if (item.buttonLabel.isNullOrBlank()) parsed.third else inferRoleFromLabel(label)
                buttons.add(
                    SubGhzRemoteButton(
                        item = item,
                        label = label,
                        role = role,
                        info = item.subGhzInfo ?: EMPTY_KEY_INFO,
                    )
                )
            }
            buttons.sortWith(BUTTON_COMPARATOR)
            groups.add(
                createGroup(
                    key = "auto:$normPrefix",
                    displayName = displayName,
                    buttons = buttons,
                    isExplicit = false,
                )
            )
        }

        groups.sortWith(GROUP_COMPARATOR)
        return groups to standalone
    }

    /**
     * Generates a Momentum Firmware Sub-GHz Remote `.txt` map file (`/ext/subghz/remote/<name>.txt`)
     * from a template (filled slots use actual bound `.sub` filenames; unfilled slots use the
     * canonical `<RemoteName>_<suffix>.sub` naming convention so the map works as soon as captured).
     */
    private val NEWLINE_REGEX = Regex("[\\r\\n]+")

    private fun sanitizeSubRemValue(raw: String): String =
        raw.replace(NEWLINE_REGEX, " ").trim()

    fun exportTemplateSubRemMap(
        remoteName: String,
        slots: List<SubGhzTemplateSlot>,
        boundButtons: List<SubGhzRemoteButton> = emptyList(),
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Filetype: Flipper SubRem Map file")
        sb.appendLine("Version: 1")

        val keyOrder = listOf("UP", "DOWN", "LEFT", "RIGHT", "OK")
        val labelPrefix = mapOf(
            "UP" to "ULABEL",
            "DOWN" to "DLABEL",
            "LEFT" to "LLABEL",
            "RIGHT" to "RLABEL",
            "OK" to "OKLABEL",
        )
        val matchedButtons = matchButtonsToSlots(slots, boundButtons)
        val assignedByKey = linkedMapOf<String, Pair<String, String>>()
        val deferredSlots = mutableListOf<SubGhzTemplateSlot>()

        fun entryForSlot(slot: SubGhzTemplateSlot): Pair<String, String> {
            val bound = matchedButtons[slot]
            val fileName = sanitizeSubRemValue(bound?.item?.fileName ?: expectedFileName(remoteName, slot))
            val label = sanitizeSubRemValue(bound?.label ?: slot.label)
            return "/ext/subghz/$fileName" to label
        }

        // Pass 1: assign explicit valid subRemKeys first so unspecified slots never steal them.
        for (slot in slots) {
            val explicitKey = slot.subRemKey.trim().uppercase(Locale.ROOT).takeIf { it in keyOrder }
            if (explicitKey != null && explicitKey !in assignedByKey) {
                assignedByKey[explicitKey] = entryForSlot(slot)
            } else {
                deferredSlots.add(slot)
            }
        }
        // Pass 2: assign unspecified or colliding slots to remaining free D-pad keys.
        for (slot in deferredSlots) {
            val freeKey = keyOrder.firstOrNull { it !in assignedByKey } ?: break
            assignedByKey[freeKey] = entryForSlot(slot)
        }

        for (k in keyOrder) {
            assignedByKey[k]?.let { (path, _) -> sb.appendLine("$k: $path") }
        }
        for (k in keyOrder) {
            assignedByKey[k]?.let { (_, label) -> sb.appendLine("${labelPrefix.getValue(k)}: $label") }
        }
        return sb.toString()
    }

    /**
     * Generates a Momentum Firmware Sub-GHz Remote `.txt` map file (`/ext/subghz/remote/<name>.txt`)
     * mapping up to 5 primary buttons (`UP`, `DOWN`, `LEFT`, `RIGHT`, `OK`) to their `/ext/subghz/` paths.
     */
    fun exportFlipperSubRemMap(group: SubGhzRemoteGroup): String {
        if (group.templateSlots.isNotEmpty()) {
            return exportTemplateSubRemMap(group.displayName, group.templateSlots, group.buttons)
        }
        val sb = StringBuilder()
        sb.appendLine("Filetype: Flipper SubRem Map file")
        sb.appendLine("Version: 1")

        val used = mutableSetOf<String>()
        fun pick(role: SubGhzButtonRole): SubGhzRemoteButton? =
            group.buttons.firstOrNull { it.role == role && it.item.id !in used }
                ?.also { used.add(it.item.id) }

        fun pickFallback(): SubGhzRemoteButton? =
            group.buttons.firstOrNull { it.item.id !in used }
                ?.also { used.add(it.item.id) }

        val up = pick(SubGhzButtonRole.UP) ?: pickFallback()
        val down = pick(SubGhzButtonRole.DOWN) ?: pickFallback()
        val left = pick(SubGhzButtonRole.UNLOCK) ?: pick(SubGhzButtonRole.LIGHT) ?: pickFallback()
        val right = pick(SubGhzButtonRole.LOCK) ?: pickFallback()
        val ok = pick(SubGhzButtonRole.STOP) ?: pick(SubGhzButtonRole.POWER) ?: pickFallback()

        up?.let { sb.appendLine("UP: /ext/subghz/${sanitizeSubRemValue(it.item.fileName)}") }
        down?.let { sb.appendLine("DOWN: /ext/subghz/${sanitizeSubRemValue(it.item.fileName)}") }
        left?.let { sb.appendLine("LEFT: /ext/subghz/${sanitizeSubRemValue(it.item.fileName)}") }
        right?.let { sb.appendLine("RIGHT: /ext/subghz/${sanitizeSubRemValue(it.item.fileName)}") }
        ok?.let { sb.appendLine("OK: /ext/subghz/${sanitizeSubRemValue(it.item.fileName)}") }

        up?.let { sb.appendLine("ULABEL: ${sanitizeSubRemValue(it.label)}") }
        down?.let { sb.appendLine("DLABEL: ${sanitizeSubRemValue(it.label)}") }
        left?.let { sb.appendLine("LLABEL: ${sanitizeSubRemValue(it.label)}") }
        right?.let { sb.appendLine("RLABEL: ${sanitizeSubRemValue(it.label)}") }
        ok?.let { sb.appendLine("OKLABEL: ${sanitizeSubRemValue(it.label)}") }
        return sb.toString()
    }

    private fun createGroup(
        key: String,
        displayName: String,
        buttons: List<SubGhzRemoteButton>,
        isExplicit: Boolean,
        shell: SubGhzRemoteShell? = null,
        template: SubGhzRemoteTemplate? = null,
        templateSlots: List<SubGhzTemplateSlot> = emptyList(),
    ): SubGhzRemoteGroup {
        var pinned = shell?.pinned == true
        var room: String? = null
        var note: String? = shell?.note?.trim()?.takeIf { it.isNotEmpty() }
        var imagePath: String? = shell?.resolvedImagePath?.takeIf { it.isNotBlank() }
        var uniqueFreqHz = 0L
        var multiFreq = false
        var uniqueFreqLabel: String? = null
        var uniqueProto: String? = null
        var multiProto = false

        for (i in buttons.indices) {
            val btn = buttons[i]
            val item = btn.item
            if (!pinned && item.isPinned) pinned = true
            if (room == null && item.room != null) room = item.room
            if (note == null) {
                val n = item.note?.trim()
                if (!n.isNullOrEmpty()) note = n
            }
            if (imagePath == null) {
                val p = item.imagePath
                if (!p.isNullOrBlank()) imagePath = p
            }
            val info = btn.info
            val hz = info.frequencyHz
            if (!multiFreq && hz != null && hz > 0L) {
                if (uniqueFreqHz == 0L) {
                    uniqueFreqHz = hz
                    uniqueFreqLabel = info.frequencyMhzLabel
                } else if (hz != uniqueFreqHz) {
                    val lbl = info.frequencyMhzLabel
                    if (lbl != uniqueFreqLabel) multiFreq = true
                }
            }
            val proto = if (info.isRaw) "RAW" else info.protocol
            if (!multiProto && proto != null) {
                if (uniqueProto == null) {
                    uniqueProto = proto
                } else if (proto != uniqueProto) {
                    multiProto = true
                }
            }
        }
        if (room == null) room = shell?.room
        val category = if (buttons.isNotEmpty()) buttons[0].item.category else DeviceCategory.FLIPPER_KEYS
        val singleFreq = if (!multiFreq) uniqueFreqLabel else null
        val singleProto = if (!multiProto) uniqueProto else null

        val summary = when {
            buttons.isEmpty() && templateSlots.isNotEmpty() -> {
                val tplLabel = template?.name ?: "${templateSlots.size}-Key Template"
                "$tplLabel · 0/${templateSlots.size} keys"
            }
            templateSlots.isNotEmpty() && buttons.size < templateSlots.size -> {
                val sb = StringBuilder(40)
                if (singleFreq != null) sb.append(singleFreq)
                if (singleProto != null) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(singleProto)
                }
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append(buttons.size).append('/').append(templateSlots.size).append(" keys")
                sb.toString()
            }
            else -> {
                val sb = StringBuilder(40)
                if (singleFreq != null) sb.append(singleFreq)
                if (singleProto != null) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(singleProto)
                }
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append(buttons.size).append(if (buttons.size == 1) " key" else " keys")
                sb.toString()
            }
        }
        return SubGhzRemoteGroup(
            groupKey = key,
            displayName = displayName,
            buttons = buttons,
            isPinned = pinned,
            room = room,
            category = category,
            summary = summary,
            isExplicitGroup = isExplicit,
            templateId = shell?.templateId,
            templateSlots = templateSlots,
            isShell = shell != null,
            note = note,
            imagePath = imagePath,
        )
    }

    private val EMPTY_KEY_INFO = SubGhzKeyInfo()

    private val BUTTON_COMPARATOR = Comparator<SubGhzRemoteButton> { a, b ->
        val rc = a.role.sortOrder - b.role.sortOrder
        if (rc != 0) rc else compareLowerAscii(a.label, b.label)
    }

    private val GROUP_COMPARATOR = Comparator<SubGhzRemoteGroup> { a, b ->
        if (a.isPinned != b.isPinned) return@Comparator if (a.isPinned) -1 else 1
        compareLowerAscii(a.displayName, b.displayName)
    }

    private fun compareLowerAscii(a: String, b: String): Int {
        val minLen = minOf(a.length, b.length)
        for (i in 0 until minLen) {
            val ca = a[i]
            val cb = b[i]
            if (ca.code >= 128 || cb.code >= 128) {
                return a.lowercase(Locale.ROOT).compareTo(b.lowercase(Locale.ROOT))
            }
            val la = if (ca in 'A'..'Z') ca.code + 32 else ca.code
            val lb = if (cb in 'A'..'Z') cb.code + 32 else cb.code
            if (la != lb) return la - lb
        }
        return a.length - b.length
    }

    private fun buttonComparator(): Comparator<SubGhzRemoteButton> = BUTTON_COMPARATOR
}
