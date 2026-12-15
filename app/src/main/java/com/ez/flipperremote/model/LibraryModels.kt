package com.ez.flipperremote.model

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.subghz.SubGhzKeyInfo
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class ItemKind(
    val label: String,
    val extension: String,
    val folder: String,
) {
    IR("Infrared", "ir", "infrared"),
    NFC("NFC", "nfc", "nfc"),
    SUB_GHZ("Sub-GHz", "sub", "subghz"),
    RFID("RFID 125", "rfid", "lfrfid"),
    I_BUTTON("iButton", "ibtn", "ibutton"),
    ;

    companion object {
        fun fromFileName(name: String): ItemKind? {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.extension == ext }
        }
    }
}

@Serializable
enum class DeviceCategory(
    val label: String,
    val sortOrder: Int,
) {
    TV("TV", 0),
    AC("AC", 1),
    FAN("Fan", 2),
    AUDIO("Audio", 3),
    LIGHT("Light", 4),
    OTHER_IR("Remotes", 5),
    NFC("NFC", 6),
    FLIPPER_KEYS("Flipper", 7),
    ;

    companion object {
        fun fromCatalogCategory(rawCategory: String?): DeviceCategory {
            val c = rawCategory?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (c.isEmpty()) return OTHER_IR
            return when {
                c.contains("fan") || c.contains("ventilat") || c.contains("blower") -> FAN
                c == "ac" || c == "acs" || c.contains("air_cond") || c.contains("air cond") ||
                    c.contains("aircon") || c.contains("hvac") || c.contains("climate") ||
                    c.contains("heater") || c.contains("thermostat") -> AC
                c == "tv" || c == "tvs" || c.contains("television") || c.contains("projector") ||
                    c.contains("monitor") || c.contains("display") || c.contains("set_top") ||
                    c.contains("cable") || c.contains("satellite") || c.contains("dvb") ||
                    c.contains("streaming") || c.contains("roku") -> TV
                c.contains("audio") || c.contains("speaker") || c.contains("soundbar") ||
                    c.contains("amp") || c.contains("receiver") || c.contains("avr") ||
                    c.contains("stereo") || c.contains("dvd") || c.contains("blu") ||
                    c.contains("cd_player") || c.contains("hi-fi") || c.contains("hifi") ||
                    c.contains("music") -> AUDIO
                c.contains("light") || c.contains("led") || c.contains("lamp") ||
                    c.contains("bulb") || c.contains("rgb") -> LIGHT
                else -> OTHER_IR
            }
        }

        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val FAN_TOKENS = setOf("fan", "fans", "senko", "hatari", "kdk", "dyson", "ventilator", "fanpwm12")
        private val AC_TOKENS = setOf("ac", "acs", "aircon", "coolix", "daikin", "gree", "fujitsu", "thermostat", "hvac")
        private val TV_TOKENS = setOf("tv", "tvs", "television", "bravia", "webos", "roku", "projector", "monitor", "stb", "appletv", "firetv")
        private val AUDIO_TOKENS = setOf("audio", "soundbar", "speaker", "speakers", "amp", "avr", "receiver", "stereo", "edifier", "bose", "sonos", "denon", "yamaha", "marantz", "jbl", "dvd", "bluray")
        private val LIGHT_TOKENS = setOf("light", "lights", "led", "leds", "lamp", "bulb", "rgb", "yeelight", "hue")

        fun infer(kind: ItemKind, title: String): DeviceCategory {
            if (kind == ItemKind.NFC) return NFC
            if (kind != ItemKind.IR) return FLIPPER_KEYS
            val t = title.lowercase(Locale.ROOT)
            val tokens = t.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }.toSet()
            return when {
                tokens.any { it in FAN_TOKENS } ||
                    t.contains("ceiling_fan") || t.contains("stand_fan") -> FAN
                tokens.any { it in AC_TOKENS } ||
                    t.contains("air_cond") || t.contains("air cond") -> AC
                tokens.any { it in TV_TOKENS } -> TV
                tokens.any { it in AUDIO_TOKENS } -> AUDIO
                tokens.any { it in LIGHT_TOKENS } -> LIGHT
                else -> OTHER_IR
            }
        }
    }
}

/** Saved AC state in `library_meta.json`. Field `swing` is vertical swing; new fields default for old files. */
@Immutable
@Serializable
data class PersistedAcState(
    val power: Boolean = false,
    val tempC: Int = 24,
    val mode: String = AcMode.COOL.name,
    val fan: String = AcFanSpeed.AUTO.name,
    val swing: Boolean = false,
    val tempHalf: Boolean = false,
    val swingH: Boolean = false,
    val powerful: Boolean = false,
    val eco: Boolean = false,
    val quiet: Boolean = false,
    val comfort: Boolean = false,
    val sensor: Boolean = false,
    val sleep: Boolean = false,
    val light: Boolean = true,
    val onTimerHours: Int = 0,
    val offTimerHours: Int = 0,
) {
    fun toAcState(): AcState = AcState(
        power = power,
        tempC = tempC,
        mode = AcMode.entries.firstOrNull { it.name == mode } ?: AcMode.COOL,
        fan = AcFanSpeed.entries.firstOrNull { it.name == fan } ?: AcFanSpeed.AUTO,
        swing = swing,
        tempHalf = tempHalf,
        swingH = swingH,
        powerful = powerful,
        eco = eco,
        quiet = quiet,
        comfort = comfort,
        sensor = sensor,
        sleep = sleep,
        light = light,
        onTimerHours = onTimerHours,
        offTimerHours = offTimerHours,
    )

    companion object {
        fun from(state: AcState): PersistedAcState = PersistedAcState(
            power = state.power,
            tempC = state.tempC,
            mode = state.mode.name,
            fan = state.fan.name,
            swing = state.swing,
            tempHalf = state.tempHalf,
            swingH = state.swingH,
            powerful = state.powerful,
            eco = state.eco,
            quiet = state.quiet,
            comfort = state.comfort,
            sensor = state.sensor,
            sleep = state.sleep,
            light = state.light,
            onTimerHours = state.onTimerHours,
            offTimerHours = state.offTimerHours,
        )
    }
}

@Immutable
data class SavedItem(
    val id: String,
    val kind: ItemKind,
    val title: String,
    val fileName: String,
    val absolutePath: String,
    val isPinned: Boolean = false,
    val room: String? = null,
    val category: DeviceCategory = DeviceCategory.OTHER_IR,
    val subtitleDetail: String = "",
    val buttonCount: Int = 0,
    val hasPowerSignal: Boolean = false,
    val acFamily: AcProtocolFamily? = null,
    val lastAcState: PersistedAcState? = null,
    val subGhzGroup: String? = null,
    val buttonLabel: String? = null,
    val subGhzInfo: SubGhzKeyInfo? = null,
    val note: String? = null,
    val imagePath: String? = null,
)

@Serializable
data class ItemMeta(
    val displayName: String? = null,
    val pinned: Boolean = false,
    val room: String? = null,
    val category: DeviceCategory? = null,
    val lastAcState: PersistedAcState? = null,
    val subGhzGroup: String? = null,
    val buttonLabel: String? = null,
    val note: String? = null,
    val imageFileName: String? = null,
)

@Serializable
data class LibraryMetaStore(
    val items: Map<String, ItemMeta> = emptyMap(),
    val subGhzTemplates: List<SubGhzRemoteTemplate> = emptyList(),
    val subGhzShells: List<SubGhzRemoteShell> = emptyList(),
)

object FlipperFileFormat {
    fun parseEntries(content: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val sep = line.indexOf(':')
            if (sep <= 0) continue
            val key = line.substring(0, sep).trim()
            val value = line.substring(sep + 1).trim()
            out.add(key to value)
        }
        return out
    }
}
