package com.ez.flipperremote.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.ez.flipperremote.ir.GroupedRemoteLayout
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import java.util.Locale

internal fun formatRemoteKeyLabel(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return raw
    val k = IrPrimarySignalSelector.normalizeKey(trimmed)
    return when (k) {
        "vol_up", "vol_plus", "volume_up" -> "Vol +"
        "vol_dn", "vol_down", "vol_minus", "volume_down" -> "Vol −"
        "ch_up", "ch_plus", "ch_next", "channel_up" -> "Ch +"
        "ch_dn", "ch_down", "ch_minus", "ch_prev", "channel_down" -> "Ch −"
        "smarthub", "smart_hub" -> "SmartHub"
        "play_pause" -> "Play/Pause"
        "pre_ch", "prev_ch" -> "Prev Ch"
        "power", "pwr", "on_off", "power_toggle" -> "Power"
        "power_off", "pwr_off", "off" -> "Off"
        "power_on", "pwr_on" -> "On"
        "osc", "oscillate" -> "Swing"
        else -> trimmed
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .split(' ')
            .joinToString(" ") { tok ->
                if (tok.length <= 2 && tok.all { it.isLetterOrDigit() }) tok.uppercase(Locale.ROOT)
                else tok.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
    }
}

internal fun fanOrderedKeys(grouped: GroupedRemoteLayout): List<IrSignal> {
    val pool = buildList {
        if (grouped.hasSpeedRocker && grouped.power != null && grouped.powerOff != null) {
            add(grouped.powerOff)
        }
        listOfNotNull(
            grouped.volUp, grouped.volDown,
            grouped.chUp, grouped.chDown,
            grouped.brightUp, grouped.brightDown,
            grouped.up, grouped.down, grouped.left, grouped.right, grouped.ok,
            grouped.playPause, grouped.prevTrack, grouped.nextTrack, grouped.stop,
            grouped.rewind, grouped.fastForward,
        ).forEach(::add)
        addAll(grouped.remaining)
        grouped.mute?.let(::add)
    }
    return pool.sortedBy { fanFunctionPriority(it.name) }
}

/**
 * Matches short words only at the start of a token. Anywhere else they sit inside unrelated names: `eco` in
 * Record, `ion` in Caption, `ice` in Voice, `wind` in Rewind, `air` in Pair.
 */
private fun List<String>.anyStartsWith(word: String): Boolean = any { it.startsWith(word) }

private fun fanFunctionPriority(name: String): Int {
    val k = IrPrimarySignalSelector.normalizeKey(name)
    val tokens = k.split('_')
    return when {
        k.contains("speed") || k.contains("fan") -> 0
        k.contains("swing") || tokens.anyStartsWith("osc") -> 1
        k.contains("mode") || k.contains("breeze") || (tokens.anyStartsWith("wind") && !k.contains("window")) -> 2
        k.contains("cool") || k.contains("mist") || k.contains("humid") || tokens.anyStartsWith("ice") -> 3
        k.contains("timer") -> 4
        tokens.anyStartsWith("ion") || k.contains("anion") || k.contains("plasma") -> 5
        k.contains("sleep") || k.contains("night") -> 6
        k.contains("light") || tokens.anyStartsWith("led") -> 7
        else -> 10
    }
}

internal fun iconForSignal(name: String): ImageVector {
    val k = IrPrimarySignalSelector.normalizeKey(name)
    val tokens = k.split('_')
    return when {
        k.contains("power") || k.contains("pwr") || k == "on" || k == "off" -> AppIcons.PowerSettingsNew
        k.contains("speed") -> AppIcons.Speed
        k.contains("swing") || tokens.anyStartsWith("osc") -> AppIcons.SwapHoriz
        k.contains("cool") || k.contains("cold") || tokens.anyStartsWith("ice") -> AppIcons.AcUnit
        k.contains("mist") || k.contains("humid") || k.contains("dry") || k.contains("water") -> AppIcons.WaterDrop
        (k.contains("heat") && !k.contains("theat")) || k.contains("warm") -> AppIcons.WbSunny
        tokens.anyStartsWith("ion") || k.contains("anion") || k.contains("plasma") -> AppIcons.AutoAwesome
        k.contains("mode") || k.contains("breeze") || k.contains("natural") -> AppIcons.Waves
        k.contains("fan") || (tokens.anyStartsWith("wind") && !k.contains("window")) || tokens.anyStartsWith("air") -> AppIcons.Air
        k.contains("timer") || k.contains("clock") -> AppIcons.Timer
        k.contains("sleep") || k.contains("night") -> AppIcons.Bedtime
        k.contains("light") || tokens.anyStartsWith("led") || k.contains("lamp") -> AppIcons.Lightbulb
        k.contains("bright") || k.contains("dim") -> AppIcons.BrightnessHigh
        tokens.anyStartsWith("eco") -> AppIcons.Eco
        k.contains("turbo") || k.contains("boost") || k.contains("max") -> AppIcons.Bolt
        k.contains("mute") || k.contains("silent") -> AppIcons.VolumeOff
        k.contains("vol") -> AppIcons.VolumeUp
        k.contains("source") || k.contains("input") || k.contains("hdmi") || k.contains("aux") -> AppIcons.Input
        k.contains("home") || k.contains("smart") || k.contains("hub") -> AppIcons.Home
        k.contains("menu") -> AppIcons.Menu
        k.contains("setting") || k.contains("setup") -> AppIcons.Settings
        k.contains("backward") -> AppIcons.FastRewind
        (k.contains("back") && !k.contains("playback")) || k.contains("return") -> AppIcons.ArrowBack
        k.contains("exit") || k.contains("close") -> AppIcons.Close
        k.contains("info") || k.contains("guide") || k.contains("display") -> AppIcons.Info
        k.contains("pause") && !k.contains("play") -> AppIcons.Pause
        k.contains("play") -> AppIcons.PlayArrow
        k.contains("stop") -> AppIcons.Stop
        "prev" in tokens || k.contains("previous") || k.contains("prevtrack") || k.contains("prevch") -> AppIcons.SkipPrevious
        "next" in tokens || k.contains("nexttrack") || k.contains("nextch") -> AppIcons.SkipNext
        "rew" in tokens || k.contains("rewind") -> AppIcons.FastRewind
        "ff" in tokens || "ffwd" in tokens || "fwd" in tokens || k.contains("fast_forward") || k.contains("fastforward") -> AppIcons.FastForward
        "eq" in tokens || k.contains("equalizer") || k.contains("bass") || k.contains("treble") || k.contains("sound") -> AppIcons.Equalizer
        k.contains("lock") -> AppIcons.Lock
        k.contains("tune") -> AppIcons.Tune
        else -> AppIcons.RadioButtonChecked
    }
}

internal fun colorSwatchForSignal(name: String): Color? {
    val k = IrPrimarySignalSelector.normalizeKey(name)
    return when {
        k == "red" || k == "r" -> Color(0xFFE53935)
        k == "green" || k == "g" -> Color(0xFF43A047)
        k == "blue" || k == "b" -> Color(0xFF1E88E5)
        k == "white" || k == "w" -> Color(0xFFF5F7FA)
        k == "yellow" || k == "y" -> Color(0xFFFDD835)
        k == "orange" -> Color(0xFFFB8C00)
        k == "cyan" || k == "aqua" -> Color(0xFF00ACC1)
        k == "purple" || k == "violet" || k == "magenta" -> Color(0xFF8E24AA)
        k == "pink" -> Color(0xFFD81B60)
        k.contains("warm") -> Color(0xFFFFCA80)
        k.contains("cool_white") || k == "daylight" -> Color(0xFFD7EEFF)
        else -> null
    }
}
