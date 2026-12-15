package com.ez.flipperremote.ir

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.model.DeviceCategory
import java.util.Locale

object IrPrimarySignalSelector {
    private val exactPriorityRank: Map<String, Int> = mapOf(
        "power" to 0,
        "pwr" to 1,
        "on_off" to 2,
        "power_toggle" to 3,
        "power_on" to 4,
        "pwr_on" to 5,
        "on" to 6,
        "on_speed" to 7,
        "power_speed" to 8,
        "power_off" to 9,
        "pwr_off" to 10,
        "off" to 11,
    )

    fun selectPowerSignal(signals: List<IrSignal>): IrSignal? {
        if (signals.isEmpty()) return null
        var bestSignal: IrSignal? = null
        var bestRank = Int.MAX_VALUE
        for (i in signals.indices) {
            val sig = signals[i]
            val raw = sig.name
            val len = raw.length
            var idx = 0
            while (idx < len) {
                val ch = raw[idx]
                if (ch.isWhitespace() || ch == '_' || ch == '-' || ch == '/') idx++ else break
            }
            if (idx >= len) continue
            val first = raw[idx]
            // Every exact or prefix power key starts with 'p' or 'o' (case-insensitive)
            if (first != 'p' && first != 'P' && first != 'o' && first != 'O') continue
            val key = normalizeKey(raw)
            val rank = exactPriorityRank[key]
                ?: if (key.startsWith("power") || key.startsWith("pwr")) 12 else Int.MAX_VALUE
            if (rank < bestRank) {
                bestRank = rank
                bestSignal = sig
                if (rank == 0) return sig
            }
        }
        return bestSignal
    }

    fun selectPrimary(signals: List<IrSignal>): IrSignal? =
        selectPowerSignal(signals) ?: signals.firstOrNull()

    fun normalizeKey(raw: String): String {
        val len = raw.length
        var start = 0
        while (start < len && raw[start].isWhitespace()) start++
        var end = len
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start >= end) return ""

        val sb = StringBuilder(end - start + 8)
        var lastWasUnderscore = true // suppresses leading underscores (equivalent to trim('_'))

        fun appendUnderscore() {
            if (!lastWasUnderscore) {
                sb.append('_')
                lastWasUnderscore = true
            }
        }

        fun appendToken(token: String) {
            appendUnderscore()
            sb.append(token)
            lastWasUnderscore = false
        }

        var i = start
        while (i < end) {
            val ch = raw[i].lowercaseChar()
            when {
                ch == '+' -> appendToken("plus")
                ch == '−' -> appendToken("minus")
                ch == '-' -> {
                    val prev = if (i > start) raw[i - 1].lowercaseChar() else '\u0000'
                    val prevAlnum = (prev in 'a'..'z') || (prev in '0'..'9')
                    val prevIsStartOrSpaceOrAlnum = (i == start) || raw[i - 1].isWhitespace() || prevAlnum || prev == '_'
                    val nextIsEndOrSpace = (i + 1 >= end) || raw[i + 1].isWhitespace()
                    if (prevIsStartOrSpaceOrAlnum && nextIsEndOrSpace) {
                        appendToken("minus")
                    } else {
                        appendUnderscore()
                    }
                }
                ch == '_' || ch.isWhitespace() || ch == '/' -> appendUnderscore()
                else -> {
                    sb.append(ch)
                    lastWasUnderscore = false
                }
            }
            i++
        }
        while (sb.isNotEmpty() && sb[sb.length - 1] == '_') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }
}

@Immutable
data class GroupedRemoteLayout(
    val power: IrSignal?,
    val powerOff: IrSignal?,
    val source: IrSignal?,
    val menu: IrSignal?,
    val home: IrSignal?,
    val back: IrSignal?,
    val exit: IrSignal?,
    val mute: IrSignal?,
    val info: IrSignal?,
    val volUp: IrSignal?,
    val volDown: IrSignal?,
    val chUp: IrSignal?,
    val chDown: IrSignal?,
    val brightUp: IrSignal?,
    val brightDown: IrSignal?,
    val speedUp: IrSignal?,
    val speedDown: IrSignal?,
    val up: IrSignal?,
    val down: IrSignal?,
    val left: IrSignal?,
    val right: IrSignal?,
    val ok: IrSignal?,
    val playPause: IrSignal?,
    val prevTrack: IrSignal?,
    val nextTrack: IrSignal?,
    val stop: IrSignal?,
    val rewind: IrSignal?,
    val fastForward: IrSignal?,
    val digits: Map<Int, IrSignal>,
    val dashKey: IrSignal?,
    val preChKey: IrSignal?,
    val remaining: List<IrSignal>,
) {
    val hasNavPad: Boolean get() = up != null && down != null && left != null && right != null
    val hasVolRocker: Boolean get() = volUp != null && volDown != null
    val hasChRocker: Boolean get() = chUp != null && chDown != null
    val hasBrightRocker: Boolean get() = brightUp != null && brightDown != null
    val hasSpeedRocker: Boolean get() = speedUp != null && speedDown != null
    val hasMediaBar: Boolean
        get() = playPause != null || prevTrack != null || nextTrack != null ||
            stop != null || rewind != null || fastForward != null
    val hasNumpad: Boolean get() = digits.size >= 4
    val looksLikeTvLayout: Boolean get() = hasNavPad || (hasVolRocker && hasChRocker) || hasNumpad

    // Kept for backwards compatibility with existing callers/tests.
    val modeOrSource: IrSignal? get() = source
    val muteOrTimer: IrSignal? get() = mute
    val hasTopRow: Boolean get() = power != null || powerOff != null || source != null || mute != null
    val hasRockers: Boolean get() = hasVolRocker || hasChRocker
}

object RemoteButtonGrouper {
    private val DIGIT_REGEX = Regex("^(?:num_|key_|btn_|digit_|ch_)?([0-9])$")
    private val POWER_KEYS = setOf("power", "pwr", "on_off", "power_toggle", "power_on", "pwr_on", "on")
    private val POWER_OFF_KEYS = setOf("power_off", "pwr_off", "off")
    private val VOL_UP_KEYS = setOf("vol_up", "vol_plus", "volume_up", "volume_plus", "vol_p", "v_plus", "v_up")
    private val VOL_DOWN_KEYS = setOf("vol_dn", "vol_down", "vol_minus", "volume_down", "volume_minus", "vol_m", "v_minus", "v_dn", "v_down")
    private val CH_UP_KEYS = setOf("ch_next", "ch_up", "ch_plus", "channel_up", "channel_plus", "prog_up", "prog_plus", "p_up", "p_plus")
    private val CH_DOWN_KEYS = setOf("ch_prev", "ch_dn", "ch_down", "ch_minus", "channel_down", "channel_minus", "prog_down", "prog_minus", "p_dn", "p_down", "p_minus")
    private val BRIGHT_UP_KEYS = setOf("bright_up", "bright_plus", "brightness_up", "brightness_plus", "dim_up", "dim_plus", "light_up", "light_plus", "br_up", "br_plus")
    private val BRIGHT_DOWN_KEYS = setOf("bright_dn", "bright_down", "bright_minus", "brightness_down", "brightness_minus", "dim_dn", "dim_down", "dim_minus", "light_down", "light_minus", "br_dn", "br_down", "br_minus")
    private val SPEED_UP_KEYS = setOf("speed_up", "speed_plus", "fan_up", "fan_plus", "wind_up", "wind_plus")
    private val SPEED_DOWN_KEYS = setOf("speed_dn", "speed_down", "speed_minus", "fan_dn", "fan_down", "fan_minus", "wind_dn", "wind_down", "wind_minus")
    private val UP_KEYS = setOf("up", "nav_up", "dir_up")
    private val DOWN_KEYS = setOf("down", "dn", "nav_down", "dir_down")
    private val LEFT_KEYS = setOf("left", "nav_left", "dir_left")
    private val RIGHT_KEYS = setOf("right", "nav_right", "dir_right")
    private val OK_KEYS = setOf("ok", "enter", "select", "center", "confirm")
    private val SOURCE_KEYS = setOf("source", "input", "av", "hdmi", "aux", "tv_av", "tv", "bt", "bluetooth")
    private val MENU_KEYS = setOf("menu", "settings", "setup", "tools", "options", "option")
    private val HOME_KEYS = setOf("home", "smarthub", "smart_hub", "smart", "apps", "hub", "launcher")
    private val BACK_KEYS = setOf("back", "return", "ret")
    private val EXIT_KEYS = setOf("exit", "close")
    private val MUTE_KEYS = setOf("mute", "vol_mute", "audio_mute")
    private val INFO_KEYS = setOf("info", "display", "guide", "epg")
    private val PLAY_PAUSE_KEYS = setOf("play_pause", "play", "pause")
    private val PREV_TRACK_KEYS = setOf("prev", "previous", "prev_track", "track_prev", "skip_back")
    private val NEXT_TRACK_KEYS = setOf("next", "next_track", "track_next", "skip_fwd", "skip_forward")
    private val STOP_KEYS = setOf("stop")
    private val REWIND_KEYS = setOf("rew", "rewind", "fb", "fast_back")
    private val FAST_FORWARD_KEYS = setOf("ff", "ffwd", "fast_forward", "fwd")
    private val DASH_KEYS = setOf("dash", "hyphen", "dot", "minus", "double_dash")
    private val PRE_CH_KEYS = setOf("pre_ch", "prev_ch", "last_ch", "recall", "back_ch", "ch_prev_view")

    fun group(signals: List<IrSignal>, category: DeviceCategory = DeviceCategory.OTHER_IR): GroupedRemoteLayout {
        val used = HashSet<Int>()
        val keys = signals.map { IrPrimarySignalSelector.normalizeKey(it.name) }

        fun pick(aliases: Set<String>): IrSignal? {
            val idx = keys.indices.firstOrNull { i -> i !in used && keys[i] in aliases } ?: return null
            used.add(idx)
            return signals[idx]
        }

        fun pickPair(upAliases: Set<String>, downAliases: Set<String>): Pair<IrSignal?, IrSignal?> {
            val upIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in upAliases } ?: -1
            val dnIdx = keys.indices.firstOrNull { i -> i !in used && i != upIdx && keys[i] in downAliases } ?: -1
            return if (upIdx >= 0 && dnIdx >= 0) {
                used.add(upIdx)
                used.add(dnIdx)
                signals[upIdx] to signals[dnIdx]
            } else {
                null to null
            }
        }

        val power = pick(POWER_KEYS)
        val powerOff = pick(POWER_OFF_KEYS)

        val (volUp, volDown) = pickPair(VOL_UP_KEYS, VOL_DOWN_KEYS)
        val (chUp, chDown) = pickPair(CH_UP_KEYS, CH_DOWN_KEYS)
        val (brightUp, brightDown) = pickPair(BRIGHT_UP_KEYS, BRIGHT_DOWN_KEYS)
        val (speedUp, speedDown) = pickPair(SPEED_UP_KEYS, SPEED_DOWN_KEYS)

        val upIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in UP_KEYS } ?: -1
        val dnIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in DOWN_KEYS } ?: -1
        val ltIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in LEFT_KEYS } ?: -1
        val rtIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in RIGHT_KEYS } ?: -1
        val okIdx = keys.indices.firstOrNull { i -> i !in used && keys[i] in OK_KEYS } ?: -1
        val hasPad = upIdx >= 0 && dnIdx >= 0 && ltIdx >= 0 && rtIdx >= 0
        if (hasPad) {
            used.add(upIdx)
            used.add(dnIdx)
            used.add(ltIdx)
            used.add(rtIdx)
            if (okIdx >= 0) used.add(okIdx)
        }

        // Only claim TV/Audio/Generic chrome slots when the device isn't a fan or light where "Mode"/"Light" belongs in the main keypad.
        val isSimpleAppliance = category == DeviceCategory.FAN || category == DeviceCategory.LIGHT
        val source = if (!isSimpleAppliance) pick(SOURCE_KEYS) else null
        val menu = if (!isSimpleAppliance) pick(MENU_KEYS) else null
        val home = if (!isSimpleAppliance) pick(HOME_KEYS) else null
        val back = if (!isSimpleAppliance) pick(BACK_KEYS) else null
        val exit = if (!isSimpleAppliance) pick(EXIT_KEYS) else null
        val mute = pick(MUTE_KEYS)
        val info = if (!isSimpleAppliance) pick(INFO_KEYS) else null

        val playPause = pick(PLAY_PAUSE_KEYS)
        val prevTrack = pick(PREV_TRACK_KEYS)
        val nextTrack = pick(NEXT_TRACK_KEYS)
        val stop = pick(STOP_KEYS)
        val rewind = pick(REWIND_KEYS)
        val fastForward = pick(FAST_FORWARD_KEYS)

        // Extract 0–9 digits when at least 4 digits exist (avoids stealing a fan's "1 / 2 / 3" speed presets!).
        val candidateDigits = LinkedHashMap<Int, Int>()
        for (i in keys.indices) {
            if (i in used) continue
            val m = DIGIT_REGEX.matchEntire(keys[i]) ?: continue
            val d = m.groupValues[1].toIntOrNull() ?: continue
            if (d !in candidateDigits) candidateDigits[d] = i
        }
        val digits = LinkedHashMap<Int, IrSignal>()
        var dashKey: IrSignal? = null
        var preChKey: IrSignal? = null
        if (candidateDigits.size >= 4 && category != DeviceCategory.FAN && category != DeviceCategory.LIGHT) {
            for ((d, idx) in candidateDigits) {
                used.add(idx)
                digits[d] = signals[idx]
            }
            dashKey = pick(DASH_KEYS)
            preChKey = pick(PRE_CH_KEYS)
        }

        val remaining = signals.filterIndexed { idx, _ -> idx !in used }
        return GroupedRemoteLayout(
            power = power,
            powerOff = powerOff,
            source = source,
            menu = menu,
            home = home,
            back = back,
            exit = exit,
            mute = mute,
            info = info,
            volUp = volUp,
            volDown = volDown,
            chUp = chUp,
            chDown = chDown,
            brightUp = brightUp,
            brightDown = brightDown,
            speedUp = speedUp,
            speedDown = speedDown,
            up = if (hasPad) signals[upIdx] else null,
            down = if (hasPad) signals[dnIdx] else null,
            left = if (hasPad) signals[ltIdx] else null,
            right = if (hasPad) signals[rtIdx] else null,
            ok = if (hasPad && okIdx >= 0) signals[okIdx] else null,
            playPause = playPause,
            prevTrack = prevTrack,
            nextTrack = nextTrack,
            stop = stop,
            rewind = rewind,
            fastForward = fastForward,
            digits = digits,
            dashKey = dashKey,
            preChKey = preChKey,
            remaining = remaining,
        )
    }
}
