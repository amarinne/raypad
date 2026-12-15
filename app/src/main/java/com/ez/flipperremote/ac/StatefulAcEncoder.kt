package com.ez.flipperremote.ac

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrSignal
import java.util.Locale
import kotlin.math.abs

/**
 * Features a protocol family encodes on the wire. The remote UI disables keys the family cannot send.
 * Power, mode and temperature are always available.
 */
@Immutable
data class AcCapabilities(
    val fanSpeed: Boolean = true,
    val halfDegree: Boolean = false,
    val swingV: Boolean = true,
    val swingH: Boolean = false,
    val powerful: Boolean = false,
    val eco: Boolean = false,
    val quiet: Boolean = false,
    val comfort: Boolean = false,
    val sensor: Boolean = false,
    val sleep: Boolean = false,
    val light: Boolean = false,
    val onTimer: Boolean = false,
    val offTimer: Boolean = false,
) {
    companion object {
        /** Catalog AC mapper: only mode, temperature and power map to recorded buttons. */
        val CATALOG = AcCapabilities(fanSpeed = false, swingV = false)
    }
}

enum class AcProtocolFamily(
    val displayName: String,
    val brands: String,
    val minTempC: Int = 16,
    val maxTempC: Int = 30,
    val capabilities: AcCapabilities = AcCapabilities(),
) {
    COOLIX(
        "Coolix / Midea", "Funiki, Midea, Toshiba, Casper, Carrier, Beko, Electrolux", 17, 30,
        AcCapabilities(powerful = true, sleep = true, light = true),
    ),
    MIDEA("Midea 48-bit", "Midea, Casper, Comfee, Arctic King", 17, 30),
    DAIKIN(
        "Daikin", "Daikin ARC split & inverter ACs", 18, 30,
        AcCapabilities(
            halfDegree = true,
            swingH = true,
            powerful = true,
            eco = true,
            quiet = true,
            comfort = true,
            sensor = true,
            onTimer = true,
            offTimer = true,
        ),
    ),
    PANASONIC(
        "Panasonic", "Panasonic CS/CU inverter ACs", 16, 30,
        AcCapabilities(swingH = true, powerful = true, quiet = true),
    ),
    AUX(
        "Aux / Aikibi", "Aux, Aikibi, TCL Tower, Chigo 13-byte ACs", 16, 32,
        AcCapabilities(swingH = true, powerful = true),
    ),
    MITSUBISHI("Mitsubishi", "Mitsubishi Electric MSH/MSZ", 16, 31),
    GREE(
        "Gree", "Gree, Tosot, Cooper&Hunter, Sinclair", 16, 30,
        AcCapabilities(powerful = true, sleep = true, light = true, offTimer = true),
    ),
    LG(
        "LG", "LG Dual Inverter & standard ACs", 18, 30,
        AcCapabilities(swingH = true, light = true),
    ),
    // Samsung swing shares the nibble the section checksum overwrites, so the frame cannot carry it.
    SAMSUNG("Samsung", "Samsung Wind-Free & AR series", 16, 30, AcCapabilities(swingV = false, light = true)),
    TOSHIBA("Toshiba RAS", "Toshiba RAS series", 17, 30),
    SHARP("Sharp", "Sharp AH-X & Plasmacluster", 16, 30),
}

enum class AcMode(val label: String) {
    COOL("Cool"),
    AUTO("Auto"),
    DRY("Dry"),
    FAN("Fan"),
    HEAT("Heat"),
}

enum class AcFanSpeed(val label: String) {
    AUTO("Auto"),
    LOW("Low"),
    MEDIUM("Med"),
    HIGH("High"),
    TURBO("Turbo"),
}

/**
 * Full AC remote state. [swing] is vertical swing. New feature fields default to the values that keep
 * every family's frame byte-identical to frames encoded before those fields existed.
 */
@Immutable
data class AcState(
    val power: Boolean = true,
    val mode: AcMode = AcMode.COOL,
    val tempC: Int = 25,
    val fan: AcFanSpeed = AcFanSpeed.AUTO,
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
    /** Power key: the AC drops Powerful and active timers on every power change. */
    fun withPowerToggled(): AcState = copy(power = !power, powerful = false, onTimerHours = 0, offTimerHours = 0)

    /** Adjusts temperature by [deltaSteps] (0.5°C per step when [halfDegree] is true, 1°C otherwise). */
    fun stepTemp(deltaSteps: Int, minTempC: Int, maxTempC: Int, halfDegree: Boolean): AcState {
        if (!halfDegree) {
            return copy(power = true, tempC = (tempC + deltaSteps).coerceIn(minTempC, maxTempC), tempHalf = false)
        }
        val curHalf = tempC * 2 + if (tempHalf) 1 else 0
        val nextHalf = (curHalf + deltaSteps).coerceIn(minTempC * 2, maxTempC * 2)
        return copy(power = true, tempC = nextHalf / 2, tempHalf = (nextHalf and 1) != 0)
    }

    /** Clamps temperature to the family bounds and clears [tempHalf] at the upper limit or without support. */
    fun clampedFor(family: AcProtocolFamily): AcState {
        val t = tempC.coerceIn(family.minTempC, family.maxTempC)
        val half = tempHalf && family.capabilities.halfDegree && t < family.maxTempC
        return copy(tempC = t, tempHalf = half)
    }

    /** Resets features [caps] cannot encode, so the display never shows a feature the AC did not get. */
    fun limitedTo(caps: AcCapabilities): AcState = copy(
        fan = if (caps.fanSpeed) fan else AcFanSpeed.AUTO,
        tempHalf = tempHalf && caps.halfDegree,
        swing = swing && caps.swingV,
        swingH = swingH && caps.swingH,
        powerful = powerful && caps.powerful,
        eco = eco && caps.eco,
        quiet = quiet && caps.quiet,
        comfort = comfort && caps.comfort,
        sensor = sensor && caps.sensor,
        sleep = sleep && caps.sleep,
        light = light || !caps.light,
        onTimerHours = if (caps.onTimer) onTimerHours else 0,
        offTimerHours = if (caps.offTimer) offTimerHours else 0,
    )

    companion object {
        val OFF_TIMER_STEPS = listOf(0, 1, 2, 4, 6, 8)
    }
}

object StatefulAcEncoder {
    private const val CARRIER_HZ = 38_000
    private const val DUTY_CYCLE = "0.330000"
    const val AC_FAMILY_HEADER = "# RayPad-AC-Family:"
    private const val LEGACY_AC_FAMILY_HEADER = "# FlipperRemote-AC-Family:"
    private val TEMP_REGEX = Regex("(?:^|[^0-9])(1[6-9]|2[0-9]|3[0-2])(?:[^0-9]|$)")

    fun encode(family: AcProtocolFamily, state: AcState): IrBurst {
        val clamped = state.clampedFor(family)
        val pattern = when (family) {
            AcProtocolFamily.COOLIX -> encodeCoolix(clamped)
            AcProtocolFamily.MIDEA -> encodeMidea48(clamped)
            AcProtocolFamily.DAIKIN -> encodeDaikin(clamped)
            AcProtocolFamily.PANASONIC -> encodePanasonic(clamped)
            AcProtocolFamily.AUX -> encodeAux(clamped)
            AcProtocolFamily.MITSUBISHI -> encodeMitsubishi(clamped)
            AcProtocolFamily.GREE -> encodeGree(clamped)
            AcProtocolFamily.LG -> encodeLg(clamped)
            AcProtocolFamily.SAMSUNG -> encodeSamsung(clamped)
            AcProtocolFamily.TOSHIBA -> encodeToshiba(clamped)
            AcProtocolFamily.SHARP -> encodeSharp(clamped)
        }
        return IrBurst(frequencyHz = CARRIER_HZ, patternUs = pattern, repeatPatternUs = null)
    }

    private const val COOLIX_SWING_TOGGLE = 0xB26BE0
    private const val COOLIX_SLEEP_TOGGLE = 0xB2E003
    private const val COOLIX_TURBO_TOGGLE = 0xB5F5A2
    private const val COOLIX_LIGHT_TOGGLE = 0xB5F5A5
    private const val LG_SWING_V_TOGGLE = 0x8810001
    private const val LG_SWING_H_ON = 0x881316B
    private const val LG_SWING_H_OFF = 0x881317C
    private const val LG_LIGHT_TOGGLE = 0x88C00A6

    /**
     * Encodes a key press that moves [before] to [after]. Coolix and LG carry some features only as
     * toggle commands, not in the state frame, so those keys send the toggle code.
     */
    fun encodeTransition(family: AcProtocolFamily, before: AcState, after: AcState): IrBurst {
        val pattern = toggleCommandPattern(family, before, after) ?: return encode(family, after)
        return IrBurst(frequencyHz = CARRIER_HZ, patternUs = pattern, repeatPatternUs = null)
    }

    internal fun toggleCommandCode(family: AcProtocolFamily, before: AcState, after: AcState): Int? {
        if (!before.power || !after.power) return null
        val onlyFeaturesChanged = before.copy(
            swing = after.swing,
            swingH = after.swingH,
            powerful = after.powerful,
            sleep = after.sleep,
            light = after.light,
        ) == after
        if (!onlyFeaturesChanged) return null
        val changedCount =
            (if (after.swing != before.swing) 1 else 0) +
                (if (after.swingH != before.swingH) 1 else 0) +
                (if (after.powerful != before.powerful) 1 else 0) +
                (if (after.sleep != before.sleep) 1 else 0) +
                (if (after.light != before.light) 1 else 0)
        if (changedCount != 1) return null
        return when (family) {
            AcProtocolFamily.COOLIX -> when {
                after.swing != before.swing -> COOLIX_SWING_TOGGLE
                after.powerful != before.powerful -> COOLIX_TURBO_TOGGLE
                after.sleep != before.sleep -> COOLIX_SLEEP_TOGGLE
                after.light != before.light -> COOLIX_LIGHT_TOGGLE
                else -> null
            }
            AcProtocolFamily.LG -> when {
                after.swing != before.swing -> LG_SWING_V_TOGGLE
                after.swingH != before.swingH -> if (after.swingH) LG_SWING_H_ON else LG_SWING_H_OFF
                after.light != before.light -> LG_LIGHT_TOGGLE
                else -> null
            }
            else -> null
        }
    }

    private fun toggleCommandPattern(family: AcProtocolFamily, before: AcState, after: AcState): IntArray? {
        val code = toggleCommandCode(family, before, after) ?: return null
        return when (family) {
            AcProtocolFamily.COOLIX -> coolixPattern(
                intArrayOf((code ushr 16) and 0xFF, (code ushr 8) and 0xFF, code and 0xFF),
            )
            AcProtocolFamily.LG -> lgPattern(code)
            else -> null
        }
    }

    fun parseStatefulFamily(irFileContent: String): AcProtocolFamily? {
        for (rawLine in irFileContent.lineSequence().take(12)) {
            val line = rawLine.trim()
            if (line.startsWith(AC_FAMILY_HEADER, ignoreCase = true) ||
                line.startsWith(LEGACY_AC_FAMILY_HEADER, ignoreCase = true)
            ) {
                val raw = line.substringAfter(':').trim().uppercase(Locale.ROOT)
                return AcProtocolFamily.entries.firstOrNull { it.name == raw }
            }
        }
        return null
    }

    /**
     * Identifies an [AcProtocolFamily] from a plaintext AC base frame hex dump (such as Kukong/Mi Remote
     * `exts["1002"]`) and brand label without any proprietary decryption.
     */
    fun detectFamilyFromBaseHex(baseHex: String?, brandHint: String?): AcProtocolFamily? {
        val hex = baseHex.orEmpty().replace(" ", "").uppercase(Locale.ROOT)
        if (hex.isNotEmpty()) {
            // Kukong exts["1002"] prefixes 1-byte or 2-byte length before raw frame bytes.
            val body = when {
                hex.startsWith("2400") && hex.length > 8 -> hex.substring(4)
                hex.length >= 6 -> hex.substring(2)
                else -> hex
            }
            when {
                body.startsWith("11DA27") -> return AcProtocolFamily.DAIKIN
                body.startsWith("0220E004") -> return AcProtocolFamily.PANASONIC
                body.startsWith("AA5ACF10") -> return AcProtocolFamily.SHARP
                body.startsWith("C3") && body.length == 26 -> return AcProtocolFamily.AUX
                body.startsWith("4DB2") || body.startsWith("B24D") -> return AcProtocolFamily.COOLIX
                body.startsWith("88") && body.length in 8..10 -> return AcProtocolFamily.LG
                body.startsWith("23CB26") -> return AcProtocolFamily.MITSUBISHI
                body.startsWith("F20D") -> return AcProtocolFamily.TOSHIBA
                body.startsWith("0142") || body.startsWith("0292") || body.startsWith("0202") -> return AcProtocolFamily.SAMSUNG
                body.startsWith("A1") && body.length == 12 -> return AcProtocolFamily.MIDEA
            }
        }
        val b = brandHint.orEmpty().trim().lowercase(Locale.ROOT)
        val tokens = b.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
        return when {
            b.contains("daikin") -> AcProtocolFamily.DAIKIN
            b.contains("panasonic") -> AcProtocolFamily.PANASONIC
            b.contains("sharp") -> AcProtocolFamily.SHARP
            "aux" in tokens || b.contains("aikibi") -> AcProtocolFamily.AUX
            "lg" in tokens -> AcProtocolFamily.LG
            b.contains("samsung") -> AcProtocolFamily.SAMSUNG
            b.contains("mitsubishi") -> AcProtocolFamily.MITSUBISHI
            b.contains("gree") -> AcProtocolFamily.GREE
            b.contains("funiki") || b.contains("casper") || b.contains("coolix") -> AcProtocolFamily.COOLIX
            b.contains("midea") -> AcProtocolFamily.COOLIX
            b.contains("toshiba") -> AcProtocolFamily.TOSHIBA
            else -> null
        }
    }

    fun encodeToRawSignal(
        family: AcProtocolFamily,
        state: AcState,
        name: String = if (!state.power) "Off" else "${state.mode.label}_${state.tempC}",
    ): IrSignal.Raw {
        val burst = encode(family, state)
        return IrSignal.Raw(
            name = name,
            frequency = burst.frequencyHz.toString(),
            dutyCycle = DUTY_CYCLE,
            data = burst.patternUs.joinToString(" "),
        )
    }

    fun exportSnapshotIrFile(
        family: AcProtocolFamily,
        baseState: AcState,
        note: String? = null,
    ): String {
        val presetBase = baseState.copy(powerful = false, onTimerHours = 0, offTimerHours = 0)
        val presets = buildList {
            add("Off" to presetBase.copy(power = false))
            add("Power" to presetBase.copy(power = true))
            for (temp in family.minTempC.coerceAtLeast(18)..family.maxTempC.coerceAtMost(30) step 2) {
                add("Cool_$temp" to presetBase.copy(power = true, mode = AcMode.COOL, tempC = temp))
            }
            add("Dry_25" to presetBase.copy(power = true, mode = AcMode.DRY, tempC = 25))
            add("Fan_Auto" to presetBase.copy(power = true, mode = AcMode.FAN, fan = AcFanSpeed.AUTO))
            add("Heat_24" to presetBase.copy(power = true, mode = AcMode.HEAT, tempC = 24))
        }
        val sb = StringBuilder()
        sb.appendLine("Filetype: IR signals file")
        sb.appendLine("Version: 1")
        sb.appendLine("$AC_FAMILY_HEADER ${family.name}")
        val cleanNote = note?.replace('\r', ' ')?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
        sb.appendLine("# Generated by RayPad Stateful AC (${family.displayName})${cleanNote?.let { " · $it" }.orEmpty()}")
        for ((name, st) in presets) {
            val raw = encodeToRawSignal(family, st, name)
            sb.appendLine("#")
            sb.appendLine("name: ${raw.name}")
            sb.appendLine("type: raw")
            sb.appendLine("frequency: ${raw.frequency}")
            sb.appendLine("duty_cycle: ${raw.dutyCycle}")
            sb.appendLine("data: ${raw.data}")
        }
        return sb.toString()
    }

    internal fun buildCoolixBytes(state: AcState): IntArray {
        if (!state.power) return intArrayOf(0xB2, 0x7B, 0xE0)
        val tempCodes = intArrayOf(0x0, 0x1, 0x3, 0x2, 0x6, 0x7, 0x5, 0x4, 0xC, 0xD, 0x9, 0x8, 0xA, 0xB)
        val tempIdx = (state.tempC - 17).coerceIn(0, tempCodes.lastIndex)
        val tempNib = if (state.mode == AcMode.FAN) 0xE else tempCodes[tempIdx]
        val modeBits = when (state.mode) {
            AcMode.COOL -> 0x0; AcMode.DRY, AcMode.FAN -> 0x4; AcMode.AUTO -> 0x8; AcMode.HEAT -> 0xC
        }
        val fanBits = when (state.fan) {
            AcFanSpeed.AUTO -> 0xB; AcFanSpeed.LOW -> 0x9; AcFanSpeed.MEDIUM -> 0x5
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x3
        }
        return intArrayOf(0xB2, ((fanBits shl 4) or 0xF) and 0xFF, ((tempNib shl 4) or modeBits) and 0xFF)
    }

    private fun encodeCoolix(state: AcState): IntArray = coolixPattern(buildCoolixBytes(state))

    private fun coolixPattern(base: IntArray): IntArray {
        val frame = IntArray(6)
        for (i in 0 until 3) {
            frame[i * 2] = base[i] and 0xFF
            frame[i * 2 + 1] = base[i].inv() and 0xFF
        }
        val out = ArrayList<Int>(210)
        repeat(2) { rep ->
            appendPdmFrame(out, frame, true, 4500, 4500, 560, 560, 1690)
            out.add(560); out.add(if (rep == 0) 5200 else 10000)
        }
        return out.toIntArray()
    }

    internal fun buildMidea48Bytes(state: AcState): IntArray {
        val bytes = IntArray(6)
        bytes[0] = 0xA1
        val powerBit = if (state.power) 0x80 else 0x00
        val modeBits = when (state.mode) {
            AcMode.COOL -> 0x00; AcMode.DRY -> 0x04; AcMode.AUTO -> 0x08; AcMode.HEAT -> 0x0C; AcMode.FAN -> 0x10
        }
        val fanBits = when (state.fan) {
            AcFanSpeed.AUTO -> 0x00; AcFanSpeed.LOW -> 0x01; AcFanSpeed.MEDIUM -> 0x02
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x03
        }
        bytes[1] = (powerBit or modeBits or fanBits) and 0xFF
        bytes[2] = (0x40 or (state.tempC - 17).coerceIn(0, 13)) and 0xFF
        bytes[3] = if (state.swing) 0xFE else 0xFF
        bytes[4] = 0xFF
        bytes[5] = sumChecksum(bytes, 5)
        return bytes
    }

    private fun encodeMidea48(state: AcState): IntArray {
        val primary = buildMidea48Bytes(state)
        val inverted = IntArray(6) { primary[it].inv() and 0xFF }
        val out = ArrayList<Int>(210)
        appendPdmFrame(out, primary, true, 4500, 4300, 560, 560, 1640)
        out.add(560); out.add(4500)
        appendPdmFrame(out, inverted, true, 4500, 4300, 560, 560, 1640)
        out.add(560); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildDaikinFrame1(state: AcState): IntArray {
        val bytes = intArrayOf(
            0x11, 0xDA, 0x27, 0x00, 0xC5, 0x00,
            if (state.comfort) 0x10 else 0x00,
            0x00,
        )
        bytes[7] = sumChecksum(bytes, 7)
        return bytes
    }

    internal fun buildDaikinBytes(state: AcState): IntArray {
        val bytes = IntArray(19)
        bytes[0] = 0x11; bytes[1] = 0xDA; bytes[2] = 0x27
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.DRY -> 0x2; AcMode.COOL -> 0x3; AcMode.HEAT -> 0x4; AcMode.FAN -> 0x6
        }
        val onHours = state.onTimerHours.coerceIn(0, 24)
        val offHours = state.offTimerHours.coerceIn(0, 24)
        val onTimerBit = if (onHours > 0) 0x02 else 0x00
        val offTimerBit = if (offHours > 0) 0x04 else 0x00
        bytes[5] = ((modeNib shl 4) or offTimerBit or onTimerBit or if (state.power) 0x09 else 0x08) and 0xFF
        bytes[6] = (state.tempC * 2 + if (state.tempHalf) 1 else 0) and 0xFF
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0xA; AcFanSpeed.LOW -> 0x3; AcFanSpeed.MEDIUM -> 0x5
            AcFanSpeed.HIGH -> 0x7; AcFanSpeed.TURBO -> 0xB
        }
        bytes[8] = ((fanNib shl 4) or if (state.swing) 0xF else 0x0) and 0xFF
        bytes[9] = if (state.swingH) 0x0F else 0x00
        // On and off times are 12-bit minute counts; 0x600 means unset.
        val onMinutes = if (onHours > 0) onHours * 60 else 0x600
        val offMinutes = if (offHours > 0) offHours * 60 else 0x600
        bytes[10] = onMinutes and 0xFF
        bytes[11] = (((offMinutes and 0x0F) shl 4) or ((onMinutes ushr 8) and 0x0F)) and 0xFF
        bytes[12] = (offMinutes ushr 4) and 0xFF
        bytes[13] = (if (state.powerful) 0x01 else 0x00) or (if (state.quiet) 0x20 else 0x00)
        bytes[15] = 0xC1
        bytes[16] = 0x80 or (if (state.sensor) 0x02 else 0x00) or (if (state.eco) 0x04 else 0x00)
        bytes[18] = sumChecksum(bytes, 18)
        return bytes
    }

    private fun encodeDaikin(state: AcState): IntArray {
        val frame1 = buildDaikinFrame1(state)
        val frame2 = intArrayOf(0x11, 0xDA, 0x27, 0x00, 0x42, 0x00, 0x00, 0x54)
        val frame3 = buildDaikinBytes(state)
        val out = ArrayList<Int>(620)
        repeat(5) { out.add(420); out.add(440) }
        out.add(420); out.add(25200)
        appendPdmFrame(out, frame1, false, 3500, 1700, 420, 440, 1300)
        out.add(420); out.add(34700)
        appendPdmFrame(out, frame2, false, 3500, 1700, 420, 440, 1300)
        out.add(420); out.add(34700)
        appendPdmFrame(out, frame3, false, 3500, 1700, 420, 440, 1300)
        out.add(420); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildPanasonicFrames(state: AcState): Pair<IntArray, IntArray> {
        val hdr = intArrayOf(0x02, 0x20, 0xE0, 0x04, 0x00, 0x00, 0x00, 0x06)
        val body = IntArray(19)
        body[0] = 0x02; body[1] = 0x20; body[2] = 0xE0; body[3] = 0x04
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.DRY -> 0x2; AcMode.COOL -> 0x3; AcMode.HEAT -> 0x4; AcMode.FAN -> 0x6
        }
        body[5] = ((modeNib shl 4) or if (state.power) 0x01 else 0x00) and 0xFF
        body[6] = (state.tempC * 2) and 0xFF
        body[7] = 0x80
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO, AcFanSpeed.TURBO -> 0xA; AcFanSpeed.LOW -> 0x3
            AcFanSpeed.MEDIUM -> 0x5; AcFanSpeed.HIGH -> 0x7
        }
        body[8] = ((fanNib shl 4) or if (state.swing) 0xF else 0x0) and 0xFF
        body[9] = if (state.swingH) 0x0D else 0x00
        body[11] = 0x06; body[12] = 0x60
        body[13] = (if (state.powerful) 0x20 else 0x00) or (if (state.quiet) 0x01 else 0x00)
        body[15] = 0x80; body[17] = 0x06
        body[18] = sumChecksum(body, 18)
        return hdr to body
    }

    private fun encodePanasonic(state: AcState): IntArray {
        val (hdr, body) = buildPanasonicFrames(state)
        val out = ArrayList<Int>(450)
        appendPdmFrame(out, hdr, false, 3490, 1740, 415, 470, 1255)
        out.add(415); out.add(10010)
        appendPdmFrame(out, body, false, 3490, 1740, 415, 470, 1255)
        out.add(415); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildAuxBytes(state: AcState): IntArray {
        val bytes = IntArray(13)
        bytes[0] = 0xC3
        val tempOffset = (state.tempC.coerceIn(16, 32) - 8) and 0x1F
        val vSwingBits = if (state.swing) 0x00 else 0x07
        bytes[1] = ((tempOffset shl 3) or vSwingBits) and 0xFF
        bytes[2] = if (state.swingH) 0x00 else 0xE0
        bytes[4] = when (state.fan) {
            AcFanSpeed.AUTO -> 0xA0
            AcFanSpeed.LOW -> 0x60
            AcFanSpeed.MEDIUM -> 0x40
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x20
        }
        bytes[5] = if (state.powerful) 0x40 else 0x00
        bytes[6] = when (state.mode) {
            AcMode.AUTO -> 0x00
            AcMode.COOL -> 0x20
            AcMode.DRY -> 0x40
            AcMode.HEAT -> 0x80
            AcMode.FAN -> 0xC0
        }
        bytes[9] = if (state.power) 0x20 else 0x00
        bytes[11] = if (state.power) 0x00 else 0x05
        bytes[12] = sumChecksum(bytes, 12)
        return bytes
    }

    private fun encodeAux(state: AcState): IntArray {
        val out = ArrayList<Int>(220)
        appendPdmFrame(out, buildAuxBytes(state), false, 8979, 4525, 550, 550, 1693)
        out.add(550); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildMitsubishiBytes(state: AcState): IntArray {
        val bytes = IntArray(14)
        bytes[0] = 0x23; bytes[1] = 0xCB; bytes[2] = 0x26; bytes[3] = 0x01
        bytes[5] = if (state.power) 0x24 else 0x20
        bytes[6] = when (state.mode) {
            AcMode.HEAT -> 0x08; AcMode.DRY -> 0x10; AcMode.COOL -> 0x18; AcMode.AUTO -> 0x20; AcMode.FAN -> 0x38
        }
        bytes[7] = (state.tempC - 16).coerceIn(0, 15)
        val fanBits = when (state.fan) {
            AcFanSpeed.AUTO -> 0x00; AcFanSpeed.LOW -> 0x01; AcFanSpeed.MEDIUM -> 0x02
            AcFanSpeed.HIGH -> 0x03; AcFanSpeed.TURBO -> 0x05
        }
        bytes[8] = (fanBits or if (state.swing) 0x38 else 0x00) and 0xFF
        bytes[12] = 0x04
        bytes[13] = sumChecksum(bytes, 13)
        return bytes
    }

    private fun encodeMitsubishi(state: AcState): IntArray {
        val out = ArrayList<Int>(240)
        appendPdmFrame(out, buildMitsubishiBytes(state), false, 3500, 1650, 490, 385, 1225)
        out.add(490); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildGreeBytes(state: AcState): IntArray {
        val bytes = IntArray(8)
        val modeBits = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.COOL -> 0x1; AcMode.DRY -> 0x2; AcMode.FAN -> 0x3; AcMode.HEAT -> 0x4
        }
        val powerBit = if (state.power) 0x08 else 0x00
        val fanBits = when (state.fan) {
            AcFanSpeed.AUTO -> 0x00; AcFanSpeed.LOW -> 0x10; AcFanSpeed.MEDIUM -> 0x20
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x30
        }
        val sleepBit = if (state.sleep) 0x80 else 0x00
        bytes[0] = (modeBits or powerBit or fanBits or sleepBit or if (state.swing) 0x40 else 0x00) and 0xFF
        // Byte 1 high nibble: timer half-hour bit 4, tens of hours bits 5-6, enable bit 7.
        val timerHours = state.offTimerHours.coerceIn(0, 24)
        val timerBits = if (timerHours > 0) 0x80 or ((timerHours / 10) shl 5) else 0x00
        bytes[1] = (state.tempC - 16).coerceIn(0, 14) or timerBits
        bytes[2] = (timerHours % 10) or (if (state.powerful) 0x10 else 0x00) or (if (state.light) 0x20 else 0x00)
        bytes[3] = 0x50
        bytes[4] = if (state.swing) 0x01 else 0x00
        bytes[5] = 0x40
        val chk = ((bytes[0] and 0xF) + (bytes[1] and 0xF) + (bytes[2] and 0xF) + (bytes[3] and 0xF) +
            (bytes[4] ushr 4) + (bytes[5] ushr 4) + (bytes[6] ushr 4) + 10) and 0xF
        bytes[7] = (chk shl 4) and 0xFF
        return bytes
    }

    private fun encodeGree(state: AcState): IntArray {
        val bytes = buildGreeBytes(state)
        val out = ArrayList<Int>(150)
        out.add(9000); out.add(4500)
        appendBytesLsb(out, bytes, 0, 4, 630, 560, 1660)
        appendBit(out, false, 630, 560, 1660)
        appendBit(out, true, 630, 560, 1660)
        appendBit(out, false, 630, 560, 1660)
        out.add(630); out.add(20000)
        appendBytesLsb(out, bytes, 4, 4, 630, 560, 1660)
        out.add(630); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildLgCode(state: AcState): Int {
        if (!state.power) return 0x88C0051
        val modeNib = when (state.mode) {
            AcMode.COOL -> 0x0; AcMode.DRY -> 0x1; AcMode.FAN -> 0x2; AcMode.AUTO -> 0x3; AcMode.HEAT -> 0x4
        }
        val tempNib = (state.tempC - 15).coerceIn(3, 15)
        val fanNib = when (state.fan) {
            AcFanSpeed.LOW -> 0x0; AcFanSpeed.MEDIUM -> 0x2
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x4; AcFanSpeed.AUTO -> 0x5
        }
        val upper24 = (0x880 shl 12) or (modeNib shl 8) or (tempNib shl 4) or fanNib
        var chk = 0
        for (shift in 0 until 24 step 4) chk += (upper24 ushr shift) and 0xF
        return (upper24 shl 4) or (chk and 0xF)
    }

    private fun encodeLg(state: AcState): IntArray = lgPattern(buildLgCode(state))

    private fun lgPattern(code: Int): IntArray {
        val out = ArrayList<Int>(64)
        out.add(8450); out.add(4200)
        for (bit in 27 downTo 0) appendBit(out, ((code ushr bit) and 1) == 1, 530, 540, 1565)
        out.add(530); out.add(10000)
        return out.toIntArray()
    }

    internal fun buildSamsungSections(state: AcState): List<IntArray> {
        val sec0 = applySamsungChecksum(intArrayOf(0x02, 0x02, 0x00, 0x00, 0x00, 0x00, 0xF0))
        val sec1 = IntArray(7)
        sec1[0] = 0x01; sec1[1] = 0x02
        sec1[2] = 0xA0
        sec1[3] = if (state.light) 0x71 else 0x61
        sec1[4] = (((state.tempC - 16).coerceIn(0, 14)) shl 4) and 0xFF
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.COOL -> 0x1; AcMode.DRY -> 0x2; AcMode.FAN -> 0x3; AcMode.HEAT -> 0x4
        }
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0x0; AcFanSpeed.LOW -> 0x5; AcFanSpeed.MEDIUM -> 0x9
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0xB
        }
        sec1[5] = ((modeNib shl 4) or fanNib) and 0xFF
        sec1[6] = if (state.power) 0xF0 else 0xC0
        return listOf(sec0, applySamsungChecksum(sec1))
    }

    internal fun applySamsungChecksum(section: IntArray): IntArray {
        val out = section.copyOf()
        out[1] = out[1] and 0x0F
        out[2] = out[2] and 0xF0
        var ones = 0
        for (b in out) ones += Integer.bitCount(b and 0xFF)
        val chk = (0xFF - ones) and 0xFF
        out[1] = (out[1] and 0x0F) or ((chk and 0x0F) shl 4)
        out[2] = (out[2] and 0xF0) or ((chk ushr 4) and 0x0F)
        return out
    }

    private fun encodeSamsung(state: AcState): IntArray {
        val sections = buildSamsungSections(state)
        val out = ArrayList<Int>(260)
        out.add(600); out.add(17800)
        sections.forEachIndexed { idx, sec ->
            appendPdmFrame(out, sec, false, 3000, 8950, 510, 495, 1495)
            out.add(510); out.add(if (idx < sections.lastIndex) 2970 else 10000)
        }
        return out.toIntArray()
    }

    internal fun buildToshibaBytes(state: AcState): IntArray {
        val bytes = IntArray(9)
        bytes[0] = 0xF2; bytes[1] = 0x0D; bytes[2] = 0x03; bytes[3] = 0xFC; bytes[4] = 0x01
        val tempNib = (state.tempC - 17).coerceIn(0, 13)
        bytes[5] = ((tempNib shl 4) or if (state.swing) 0x04 else 0x00) and 0xFF
        val modeBits = if (!state.power) 0x07 else when (state.mode) {
            AcMode.AUTO -> 0x00; AcMode.COOL -> 0x01; AcMode.DRY -> 0x02; AcMode.HEAT -> 0x03; AcMode.FAN -> 0x04
        }
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0x0; AcFanSpeed.LOW -> 0x4; AcFanSpeed.MEDIUM -> 0x8
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0xC
        }
        bytes[6] = ((fanNib shl 4) or modeBits) and 0xFF
        bytes[8] = (bytes[4] xor bytes[5] xor bytes[6] xor bytes[7]) and 0xFF
        return bytes
    }

    private fun encodeToshiba(state: AcState): IntArray {
        val frame = buildToshibaBytes(state)
        val out = ArrayList<Int>(310)
        repeat(2) { rep ->
            appendPdmFrame(out, frame, true, 4400, 4400, 540, 550, 1620)
            out.add(540); out.add(if (rep == 0) 7400 else 10000)
        }
        return out.toIntArray()
    }

    internal fun buildSharpBytes(state: AcState): IntArray {
        val bytes = IntArray(13)
        bytes[0] = 0xAA; bytes[1] = 0x5A; bytes[2] = 0xCF; bytes[3] = 0x10
        bytes[4] = (0xC0 or (state.tempC - 15).coerceIn(1, 15)) and 0xFF
        bytes[5] = if (state.power) 0x11 else 0x21
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.HEAT -> 0x1; AcMode.COOL -> 0x2; AcMode.DRY -> 0x3; AcMode.FAN -> 0x4
        }
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0x2; AcFanSpeed.LOW -> 0x4; AcFanSpeed.MEDIUM -> 0x3
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x5
        }
        bytes[6] = ((fanNib shl 4) or modeNib) and 0xFF
        bytes[8] = if (state.swing) 0x0F else 0x00
        bytes[9] = 0x80; bytes[11] = 0xE0; bytes[12] = 0x01
        var x = 0
        for (i in 0 until 12) x = x xor bytes[i]
        x = x xor (bytes[12] and 0x0F)
        bytes[12] = ((((x ushr 4) xor (x and 0x0F)) and 0x0F) shl 4) or (bytes[12] and 0x0F)
        return bytes
    }

    private fun encodeSharp(state: AcState): IntArray {
        val out = ArrayList<Int>(220)
        appendPdmFrame(out, buildSharpBytes(state), false, 3830, 1890, 465, 460, 1420)
        out.add(465); out.add(10000)
        return out.toIntArray()
    }

    fun matchClosestIrdbButton(signals: List<IrSignal>, state: AcState): IrSignal? {
        if (signals.isEmpty()) return null
        if (!state.power) {
            return signals.firstOrNull {
                val n = it.name.lowercase(Locale.ROOT)
                n == "off" || n == "power_off" || n == "pwr_off"
            } ?: signals.firstOrNull { it.name.lowercase(Locale.ROOT).contains("power") } ?: signals.first()
        }
        val tagged = signals.map { it to parseButtonTag(it.name) }
        val modeMatches = tagged.filter { (_, tag) -> tag.mode == state.mode }
        val pool = modeMatches.ifEmpty { tagged }
        val withTemp = pool.filter { (_, tag) -> tag.tempC != null }
        if (withTemp.isNotEmpty()) {
            return withTemp.minByOrNull { (_, tag) -> abs((tag.tempC ?: state.tempC) - state.tempC) }?.first
        }
        return modeMatches.firstOrNull()?.first
            ?: signals.firstOrNull {
                val lower = it.name.lowercase(Locale.ROOT)
                lower.contains("power") || lower == "on"
            }
            ?: signals.first()
    }

    private fun parseButtonTag(rawName: String): Pair<AcMode?, Int?> {
        val lower = rawName.lowercase(Locale.ROOT)
        val firstToken = lower.split(Regex("[^a-z0-9]+")).firstOrNull { it.isNotEmpty() }
        val mode = when {
            lower.contains("cool") || lower.contains("cold") -> AcMode.COOL
            lower.contains("heat") || lower.contains("warm") -> AcMode.HEAT
            lower.contains("dry") || lower.contains("dehum") || lower == "dh" -> AcMode.DRY
            firstToken == "fan" -> AcMode.FAN
            lower.contains("auto") -> AcMode.AUTO
            lower.contains("fan") -> AcMode.FAN
            else -> null
        }
        val temp = TEMP_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return mode to temp
    }

    private val Pair<AcMode?, Int?>.mode: AcMode? get() = first
    private val Pair<AcMode?, Int?>.tempC: Int? get() = second

    private fun sumChecksum(bytes: IntArray, count: Int): Int {
        var sum = 0
        for (i in 0 until count) sum += bytes[i] and 0xFF
        return sum and 0xFF
    }

    private fun appendPdmFrame(
        out: MutableList<Int>,
        bytes: IntArray,
        msbFirst: Boolean,
        hdrMark: Int,
        hdrSpace: Int,
        bitMark: Int,
        zeroSpace: Int,
        oneSpace: Int,
    ) {
        out.add(hdrMark); out.add(hdrSpace)
        if (msbFirst) {
            for (b in bytes) {
                for (bit in 7 downTo 0) appendBit(out, ((b ushr bit) and 1) == 1, bitMark, zeroSpace, oneSpace)
            }
        } else {
            appendBytesLsb(out, bytes, 0, bytes.size, bitMark, zeroSpace, oneSpace)
        }
    }

    private fun appendBytesLsb(
        out: MutableList<Int>,
        bytes: IntArray,
        offset: Int,
        length: Int,
        bitMark: Int,
        zeroSpace: Int,
        oneSpace: Int,
    ) {
        for (i in offset until offset + length) {
            val b = bytes[i]
            for (bit in 0 until 8) appendBit(out, ((b ushr bit) and 1) == 1, bitMark, zeroSpace, oneSpace)
        }
    }

    private fun appendBit(out: MutableList<Int>, isOne: Boolean, bitMark: Int, zeroSpace: Int, oneSpace: Int) {
        out.add(bitMark); out.add(if (isOne) oneSpace else zeroSpace)
    }
}
