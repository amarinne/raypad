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
    SAMSUNG("Samsung", "Samsung Wind-Free & AR series", 16, 30, AcCapabilities(light = true)),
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
        return if (t == tempC && half == tempHalf) this else copy(tempC = t, tempHalf = half)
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
    /** First three bytes of the Midea `A2` command frame; the rest is `FF FF` and the checksum. */
    private const val MIDEA_SWING_TOGGLE = 0xA202FF
    /** Payload of the short Toshiba `F2 0D 01 FE` frame. */
    private const val TOSHIBA_SWING_TOGGLE = 0x2104
    private const val LG_SWING_V_TOGGLE = 0x8810001
    private const val LG_SWING_H_ON = 0x881316B
    private const val LG_SWING_H_OFF = 0x881317C
    private const val LG_LIGHT_TOGGLE = 0x88C00A6

    /**
     * Encodes a key press that moves [before] to [after]. Coolix, Midea, Toshiba and LG carry some features
     * only as toggle commands, not in the state frame, so those keys send the toggle code.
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
            AcProtocolFamily.MIDEA -> if (after.swing != before.swing) MIDEA_SWING_TOGGLE else null
            AcProtocolFamily.TOSHIBA -> if (after.swing != before.swing) TOSHIBA_SWING_TOGGLE else null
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
            AcProtocolFamily.MIDEA -> midea48Pattern(
                intArrayOf((code ushr 16) and 0xFF, (code ushr 8) and 0xFF, code and 0xFF, 0xFF, 0xFF, 0)
                    .also { it[5] = mideaChecksum(it) },
            )
            AcProtocolFamily.TOSHIBA -> {
                val b4 = (code ushr 8) and 0xFF
                val b5 = code and 0xFF
                toshibaPattern(intArrayOf(0xF2, 0x0D, 0x01, 0xFE, b4, b5, b4 xor b5), 7)
            }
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
                // Remotes saved by Recovery carry its note on the same line, after the family name.
                val raw = line.substringAfter(':').trim().substringBefore(' ').uppercase(Locale.ROOT)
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
                // 14-byte 23CB26 frames use another layout that no family encodes, whatever the brand.
                body.startsWith("23CB26") -> return if (body.length == 28) null else AcProtocolFamily.MITSUBISHI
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

    private val COOLIX_TEMP_CODES = intArrayOf(0x0, 0x1, 0x3, 0x2, 0x6, 0x7, 0x5, 0x4, 0xC, 0xD, 0x9, 0x8, 0xA, 0xB)
    private val DAIKIN_FRAME_2 = intArrayOf(0x11, 0xDA, 0x27, 0x00, 0x42, 0x00, 0x00, 0x54)
    private val PANASONIC_HDR = intArrayOf(0x02, 0x20, 0xE0, 0x04, 0x00, 0x00, 0x00, 0x06)
    private val SAMSUNG_SEC0 = applySamsungChecksum(intArrayOf(0x02, 0x02, 0x00, 0x00, 0x00, 0x00, 0xF0))
    private val SAMSUNG_OFF_SEC0 = applySamsungChecksum(intArrayOf(0x02, 0x02, 0x00, 0x00, 0x00, 0x00, 0xC0))
    private val SAMSUNG_OFF_SEC1 = applySamsungChecksum(intArrayOf(0x01, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00))

    private val scratchBytes = ThreadLocal.withInitial { IntArray(20) }

    private val DAIKIN_PREAMBLE = intArrayOf(
        420, 440, 420, 440, 420, 440, 420, 440, 420, 440, 420, 25200,
    )
    private val COOLIX_MSB_NIB = buildMsbNibbleTable(560, 560, 1690)
    private val MIDEA_MSB_NIB = buildMsbNibbleTable(560, 560, 1640)
    private val MIDEA_INV_MSB_NIB = buildMsbNibbleTable(560, 1640, 560)
    private val DAIKIN_LSB_NIB = buildLsbNibbleTable(420, 440, 1300)
    private val PANASONIC_LSB_NIB = buildLsbNibbleTable(415, 470, 1255)
    private val AUX_LSB_NIB = buildLsbNibbleTable(550, 550, 1693)
    private val MITSUBISHI_LSB_NIB = buildLsbNibbleTable(450, 430, 1300)
    private val GREE_LSB_NIB = buildLsbNibbleTable(630, 560, 1660)
    private val LG_MSB_NIB = buildMsbNibbleTable(530, 540, 1565)
    private val SAMSUNG_LSB_NIB = buildLsbNibbleTable(510, 495, 1495)
    private val TOSHIBA_MSB_NIB = buildMsbNibbleTable(540, 550, 1620)
    private val SHARP_LSB_NIB = buildLsbNibbleTable(465, 460, 1420)

    private val DAIKIN_FRAME_2_PULSES = IntArray(132).also { out ->
        var p = writePdmFrameLsb(out, 0, DAIKIN_FRAME_2, 8, 3500, 1700, DAIKIN_LSB_NIB)
        out[p++] = 420; out[p] = 34700
    }
    private val PANASONIC_HDR_PULSES = IntArray(132).also { out ->
        var p = writePdmFrameLsb(out, 0, PANASONIC_HDR, 8, 3490, 1740, PANASONIC_LSB_NIB)
        out[p++] = 415; out[p] = 10010
    }

    internal fun buildCoolixBytes(state: AcState): IntArray {
        val out = IntArray(3)
        fillCoolixBytes(state, out)
        return out
    }

    private fun fillCoolixBytes(state: AcState, bytes: IntArray) {
        if (!state.power) {
            bytes[0] = 0xB2; bytes[1] = 0x7B; bytes[2] = 0xE0
            return
        }
        val tempIdx = (state.tempC - 17).coerceIn(0, COOLIX_TEMP_CODES.lastIndex)
        val tempNib = if (state.mode == AcMode.FAN) 0xE else COOLIX_TEMP_CODES[tempIdx]
        val modeBits = when (state.mode) {
            AcMode.COOL -> 0x0; AcMode.DRY, AcMode.FAN -> 0x4; AcMode.AUTO -> 0x8; AcMode.HEAT -> 0xC
        }
        // Auto and Dry own the fan: remotes send 0x1 there whatever speed is selected.
        val fanBits = if (state.mode == AcMode.AUTO || state.mode == AcMode.DRY) 0x1 else when (state.fan) {
            AcFanSpeed.AUTO -> 0xB; AcFanSpeed.LOW -> 0x9; AcFanSpeed.MEDIUM -> 0x5
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x3
        }
        bytes[0] = 0xB2
        bytes[1] = ((fanBits shl 4) or 0xF) and 0xFF
        bytes[2] = ((tempNib shl 4) or modeBits) and 0xFF
    }

    private fun encodeCoolix(state: AcState): IntArray {
        val buf = scratchBytes.get()!!
        fillCoolixBytes(state, buf)
        return coolixPattern3(buf[0], buf[1], buf[2])
    }

    private fun coolixPattern(base: IntArray): IntArray =
        coolixPattern3(base[0], base[1], base[2])

    private fun coolixPattern3(b0: Int, b1: Int, b2: Int): IntArray {
        val out = IntArray(200)
        val tbl = COOLIX_MSB_NIB
        out[0] = 4500; out[1] = 4500
        var p = 2
        p = writeByteMsbTbl(out, p, b0 and 0xFF, tbl)
        p = writeByteMsbTbl(out, p, b0.inv() and 0xFF, tbl)
        p = writeByteMsbTbl(out, p, b1 and 0xFF, tbl)
        p = writeByteMsbTbl(out, p, b1.inv() and 0xFF, tbl)
        p = writeByteMsbTbl(out, p, b2 and 0xFF, tbl)
        p = writeByteMsbTbl(out, p, b2.inv() and 0xFF, tbl)
        out[p++] = 560; out[p++] = 5200
        System.arraycopy(out, 0, out, p, 98)
        p += 98
        out[p++] = 560; out[p] = 10000
        return out
    }

    internal fun buildMidea48Bytes(state: AcState): IntArray {
        val bytes = IntArray(6)
        fillMidea48Bytes(state, bytes)
        return bytes
    }

    private fun fillMidea48Bytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0xA1
        val powerBit = if (state.power) 0x80 else 0x00
        val modeBits = when (state.mode) {
            AcMode.COOL -> 0x00; AcMode.DRY -> 0x01; AcMode.AUTO -> 0x02; AcMode.HEAT -> 0x03; AcMode.FAN -> 0x04
        }
        // Auto and Dry own the fan, so their fan field stays 0.
        val fanBits = if (state.mode == AcMode.AUTO || state.mode == AcMode.DRY) 0x00 else when (state.fan) {
            AcFanSpeed.AUTO -> 0x20; AcFanSpeed.LOW -> 0x08; AcFanSpeed.MEDIUM -> 0x10
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x18
        }
        bytes[1] = (powerBit or modeBits or fanBits) and 0xFF
        bytes[2] = if (state.mode == AcMode.FAN) 0x5E else 0x40 or (state.tempC - 17).coerceIn(0, 13)
        bytes[3] = 0xFF
        bytes[4] = 0xFF
        bytes[5] = mideaChecksum(bytes)
    }

    /** Two's complement of the byte sum, computed on bit-reversed bytes. */
    private fun mideaChecksum(bytes: IntArray): Int {
        var sum = 0
        for (i in 0 until 5) sum += reverseByte(bytes[i])
        return reverseByte(-sum and 0xFF)
    }

    private fun reverseByte(b: Int): Int = Integer.reverse(b) ushr 24

    private fun encodeMidea48(state: AcState): IntArray {
        val primary = scratchBytes.get()!!
        fillMidea48Bytes(state, primary)
        return midea48Pattern(primary)
    }

    private fun midea48Pattern(frame: IntArray): IntArray {
        val out = IntArray(200)
        var p = writePdmFrameMsb(out, 0, frame, 6, 4400, 4400, MIDEA_MSB_NIB)
        out[p++] = 560; out[p++] = 5200
        p = writePdmFrameMsb(out, p, frame, 6, 4400, 4400, MIDEA_INV_MSB_NIB)
        out[p++] = 560; out[p] = 10000
        return out
    }

    internal fun buildDaikinFrame1(state: AcState): IntArray {
        val bytes = IntArray(8)
        fillDaikinFrame1(state, bytes)
        return bytes
    }

    private fun fillDaikinFrame1(state: AcState, bytes: IntArray) {
        bytes[0] = 0x11; bytes[1] = 0xDA; bytes[2] = 0x27; bytes[3] = 0x00
        bytes[4] = 0xC5; bytes[5] = 0x00
        bytes[6] = if (state.comfort) 0x10 else 0x00
        bytes[7] = sumChecksum(bytes, 7)
    }

    internal fun buildDaikinBytes(state: AcState): IntArray {
        val bytes = IntArray(19)
        fillDaikinBytes(state, bytes)
        return bytes
    }

    private fun fillDaikinBytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0x11; bytes[1] = 0xDA; bytes[2] = 0x27
        bytes[3] = 0; bytes[4] = 0
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.DRY -> 0x2; AcMode.COOL -> 0x3; AcMode.HEAT -> 0x4; AcMode.FAN -> 0x6
        }
        val onHours = state.onTimerHours.coerceIn(0, 24)
        val offHours = state.offTimerHours.coerceIn(0, 24)
        val onTimerBit = if (onHours > 0) 0x02 else 0x00
        val offTimerBit = if (offHours > 0) 0x04 else 0x00
        bytes[5] = ((modeNib shl 4) or offTimerBit or onTimerBit or if (state.power) 0x09 else 0x08) and 0xFF
        bytes[6] = when (state.mode) {
            AcMode.DRY -> 0xC0
            AcMode.FAN -> 0x32
            else -> (state.tempC * 2 + if (state.tempHalf) 1 else 0) and 0xFF
        }
        bytes[7] = 0
        // 0xB is the night/quiet speed, so Turbo sends the top speed. Dry owns the fan.
        val fanNib = if (state.mode == AcMode.DRY) 0xA else when (state.fan) {
            AcFanSpeed.AUTO -> 0xA; AcFanSpeed.LOW -> 0x3; AcFanSpeed.MEDIUM -> 0x5
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x7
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
        bytes[14] = 0
        bytes[15] = 0xC1
        bytes[16] = 0x80 or (if (state.sensor) 0x02 else 0x00) or (if (state.eco) 0x04 else 0x00)
        bytes[17] = 0
        bytes[18] = sumChecksum(bytes, 18)
    }

    private fun encodeDaikin(state: AcState): IntArray {
        val buf = scratchBytes.get()!!
        val out = IntArray(584)
        System.arraycopy(DAIKIN_PREAMBLE, 0, out, 0, 12)
        fillDaikinFrame1(state, buf)
        var p = writePdmFrameLsb(out, 12, buf, 8, 3500, 1700, DAIKIN_LSB_NIB)
        out[p++] = 420; out[p++] = 34700
        System.arraycopy(DAIKIN_FRAME_2_PULSES, 0, out, p, 132)
        p += 132
        fillDaikinBytes(state, buf)
        p = writePdmFrameLsb(out, p, buf, 19, 3500, 1700, DAIKIN_LSB_NIB)
        out[p++] = 420; out[p] = 10000
        return out
    }

    internal fun buildPanasonicFrames(state: AcState): Pair<IntArray, IntArray> {
        val body = IntArray(19)
        fillPanasonicBody(state, body)
        return PANASONIC_HDR.copyOf() to body
    }

    private fun fillPanasonicBody(state: AcState, body: IntArray) {
        body[0] = 0x02; body[1] = 0x20; body[2] = 0xE0; body[3] = 0x04; body[4] = 0
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.DRY -> 0x2; AcMode.COOL -> 0x3; AcMode.HEAT -> 0x4; AcMode.FAN -> 0x6
        }
        body[5] = ((modeNib shl 4) or if (state.power) 0x01 else 0x00) and 0xFF
        body[6] = (state.tempC * 2) and 0xFF
        body[7] = 0x80
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0xA; AcFanSpeed.LOW -> 0x3
            AcFanSpeed.MEDIUM -> 0x5; AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0x7
        }
        // Louver: 0xF swings, 1..5 hold a position. Remotes never send 0; 3 is the middle.
        body[8] = ((fanNib shl 4) or if (state.swing) 0xF else 0x3) and 0xFF
        body[9] = if (state.swingH) 0x0D else 0x00
        body[10] = 0; body[11] = 0x06; body[12] = 0x60
        body[13] = (if (state.powerful) 0x20 else 0x00) or (if (state.quiet) 0x01 else 0x00)
        body[14] = 0; body[15] = 0x80; body[16] = 0; body[17] = 0x06
        body[18] = sumChecksum(body, 18)
    }

    private fun encodePanasonic(state: AcState): IntArray {
        val body = scratchBytes.get()!!
        fillPanasonicBody(state, body)
        val out = IntArray(440)
        System.arraycopy(PANASONIC_HDR_PULSES, 0, out, 0, 132)
        var p = writePdmFrameLsb(out, 132, body, 19, 3490, 1740, PANASONIC_LSB_NIB)
        out[p++] = 415; out[p] = 10000
        return out
    }

    internal fun buildAuxBytes(state: AcState): IntArray {
        val bytes = IntArray(13)
        fillAuxBytes(state, bytes)
        return bytes
    }

    private fun fillAuxBytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0xC3
        val tempOffset = (state.tempC.coerceIn(16, 32) - 8) and 0x1F
        val vSwingBits = if (state.swing) 0x00 else 0x07
        bytes[1] = ((tempOffset shl 3) or vSwingBits) and 0xFF
        bytes[2] = if (state.swingH) 0x00 else 0xE0
        bytes[3] = 0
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
        bytes[7] = 0; bytes[8] = 0
        bytes[9] = if (state.power) 0x20 else 0x00
        bytes[10] = 0
        bytes[11] = if (state.power) 0x00 else 0x05
        bytes[12] = sumChecksum(bytes, 12)
    }

    private fun encodeAux(state: AcState): IntArray {
        val buf = scratchBytes.get()!!
        fillAuxBytes(state, buf)
        val out = IntArray(212)
        var p = writePdmFrameLsb(out, 0, buf, 13, 8979, 4525, AUX_LSB_NIB)
        out[p++] = 550; out[p] = 10000
        return out
    }

    internal fun buildMitsubishiBytes(state: AcState): IntArray {
        val bytes = IntArray(18)
        fillMitsubishiBytes(state, bytes)
        return bytes
    }

    private fun fillMitsubishiBytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0x23; bytes[1] = 0xCB; bytes[2] = 0x26; bytes[3] = 0x01; bytes[4] = 0
        bytes[5] = if (state.power) 0x20 else 0x00
        bytes[6] = when (state.mode) {
            AcMode.HEAT -> 0x08; AcMode.DRY -> 0x10; AcMode.COOL -> 0x18; AcMode.AUTO -> 0x20; AcMode.FAN -> 0x38
        }
        bytes[7] = (state.tempC - 16).coerceIn(0, 15)
        bytes[8] = when (state.mode) {
            AcMode.COOL, AcMode.AUTO -> 0x36; AcMode.DRY -> 0x32; AcMode.HEAT, AcMode.FAN -> 0x30
        }
        // 5 is the quiet speed; 4 is the highest. Bit 6 marks the louver field (bits 3-5) as set.
        val fanBits = when (state.fan) {
            AcFanSpeed.AUTO -> 0x00; AcFanSpeed.LOW -> 0x01; AcFanSpeed.MEDIUM -> 0x02
            AcFanSpeed.HIGH -> 0x03; AcFanSpeed.TURBO -> 0x04
        }
        bytes[9] = 0x40 or fanBits or if (state.swing) 0x38 else 0x00
        for (i in 10..16) bytes[i] = 0
        bytes[17] = sumChecksum(bytes, 17)
    }

    private fun encodeMitsubishi(state: AcState): IntArray {
        val buf = scratchBytes.get()!!
        fillMitsubishiBytes(state, buf)
        val out = IntArray(584)
        var p = writePdmFrameLsb(out, 0, buf, 18, 3400, 1700, MITSUBISHI_LSB_NIB)
        out[p++] = 450; out[p++] = 17000
        System.arraycopy(out, 0, out, p, 292)
        out[583] = 10000
        return out
    }

    internal fun buildGreeBytes(state: AcState): IntArray {
        val bytes = IntArray(8)
        fillGreeBytes(state, bytes)
        return bytes
    }

    private fun fillGreeBytes(state: AcState, bytes: IntArray) {
        val modeBits = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.COOL -> 0x1; AcMode.DRY -> 0x2; AcMode.FAN -> 0x3; AcMode.HEAT -> 0x4
        }
        val powerBit = if (state.power) 0x08 else 0x00
        // Dry always runs at the lowest fan speed.
        val fanBits = if (state.mode == AcMode.DRY) 0x10 else when (state.fan) {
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
        bytes[6] = 0
        val chk = ((bytes[0] and 0xF) + (bytes[1] and 0xF) + (bytes[2] and 0xF) + (bytes[3] and 0xF) +
            (bytes[4] ushr 4) + (bytes[5] ushr 4) + (bytes[6] ushr 4) + 10) and 0xF
        bytes[7] = (chk shl 4) and 0xFF
    }

    private fun encodeGree(state: AcState): IntArray {
        val bytes = scratchBytes.get()!!
        fillGreeBytes(state, bytes)
        val out = IntArray(140)
        var p = 0
        out[p++] = 9000; out[p++] = 4500
        p = writeBytesLsbTbl(out, p, bytes, 0, 4, GREE_LSB_NIB)
        out[p++] = 630; out[p++] = 560
        out[p++] = 630; out[p++] = 1660
        out[p++] = 630; out[p++] = 560
        out[p++] = 630; out[p++] = 20000
        p = writeBytesLsbTbl(out, p, bytes, 4, 4, GREE_LSB_NIB)
        out[p++] = 630; out[p] = 10000
        return out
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
        val chk = (upper24 and 0xF) +
            ((upper24 ushr 4) and 0xF) +
            ((upper24 ushr 8) and 0xF) +
            ((upper24 ushr 12) and 0xF) +
            ((upper24 ushr 16) and 0xF) +
            ((upper24 ushr 20) and 0xF)
        return (upper24 shl 4) or (chk and 0xF)
    }

    private fun encodeLg(state: AcState): IntArray = lgPattern(buildLgCode(state))

    private fun lgPattern(code: Int): IntArray {
        val out = IntArray(60)
        val tbl = LG_MSB_NIB
        out[0] = 8450; out[1] = 4200
        System.arraycopy(tbl, ((code ushr 24) and 0xF) shl 3, out, 2, 8)
        System.arraycopy(tbl, ((code ushr 20) and 0xF) shl 3, out, 10, 8)
        System.arraycopy(tbl, ((code ushr 16) and 0xF) shl 3, out, 18, 8)
        System.arraycopy(tbl, ((code ushr 12) and 0xF) shl 3, out, 26, 8)
        System.arraycopy(tbl, ((code ushr 8) and 0xF) shl 3, out, 34, 8)
        System.arraycopy(tbl, ((code ushr 4) and 0xF) shl 3, out, 42, 8)
        System.arraycopy(tbl, (code and 0xF) shl 3, out, 50, 8)
        out[58] = 530; out[59] = 10000
        return out
    }

    internal fun buildSamsungSections(state: AcState): List<IntArray> {
        val sec1 = IntArray(7)
        fillSamsungSec1(state, sec1)
        return if (state.power) {
            listOf(SAMSUNG_SEC0.copyOf(), sec1)
        } else {
            listOf(SAMSUNG_OFF_SEC0.copyOf(), SAMSUNG_OFF_SEC1.copyOf(), sec1)
        }
    }

    private fun fillSamsungSec1(state: AcState, sec1: IntArray) {
        sec1[0] = 0x01; sec1[1] = 0x02
        // Bits 4-6 hold the louver: 0x2 swings, 0x7 is still. The checksum fills the low nibble.
        sec1[2] = if (state.swing) 0xA0 else 0xF0
        sec1[3] = if (state.light) 0x71 else 0x61
        sec1[4] = (((state.tempC - 16).coerceIn(0, 14)) shl 4) and 0xFF
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.COOL -> 0x1; AcMode.DRY -> 0x2; AcMode.FAN -> 0x3; AcMode.HEAT -> 0x4
        }
        // Bit 0 is always set. Auto and Dry own the fan, and Fan mode has no automatic speed.
        val fanNib = when (state.mode) {
            AcMode.AUTO -> 0xD
            AcMode.DRY -> 0x1
            else -> when (state.fan) {
                AcFanSpeed.AUTO -> if (state.mode == AcMode.FAN) 0x5 else 0x1
                AcFanSpeed.LOW -> 0x5; AcFanSpeed.MEDIUM -> 0x9
                AcFanSpeed.HIGH -> 0xB; AcFanSpeed.TURBO -> 0xF
            }
        }
        sec1[5] = ((modeNib shl 4) or fanNib) and 0xFF
        sec1[6] = if (state.power) 0xF0 else 0xC0
        applySamsungChecksumInPlace(sec1, 7)
    }

    internal fun applySamsungChecksum(section: IntArray): IntArray =
        applySamsungChecksumInPlace(section.copyOf(), section.size)

    private fun applySamsungChecksumInPlace(out: IntArray, len: Int): IntArray {
        out[1] = out[1] and 0x0F
        out[2] = out[2] and 0xF0
        var ones = 0
        for (i in 0 until len) ones += Integer.bitCount(out[i] and 0xFF)
        val chk = (0xFF - ones) and 0xFF
        out[1] = (out[1] and 0x0F) or ((chk and 0x0F) shl 4)
        out[2] = (out[2] and 0xF0) or ((chk ushr 4) and 0x0F)
        return out
    }

    private fun encodeSamsung(state: AcState): IntArray {
        val sections = buildSamsungSections(state)
        val out = IntArray(2 + sections.size * 116)
        out[0] = 600; out[1] = 17800
        var p = 2
        for (section in sections) {
            p = writePdmFrameLsb(out, p, section, 7, 3000, 8950, SAMSUNG_LSB_NIB)
            out[p++] = 510; out[p++] = 2970
        }
        out[p - 1] = 10000
        return out
    }

    internal fun buildToshibaBytes(state: AcState): IntArray {
        val bytes = IntArray(9)
        fillToshibaBytes(state, bytes)
        return bytes
    }

    private fun fillToshibaBytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0xF2; bytes[1] = 0x0D; bytes[2] = 0x03; bytes[3] = 0xFC; bytes[4] = 0x01
        val tempNib = (state.tempC - 17).coerceIn(0, 13)
        bytes[5] = tempNib shl 4
        val modeBits = if (!state.power) 0x07 else when (state.mode) {
            AcMode.AUTO -> 0x00; AcMode.COOL -> 0x01; AcMode.DRY -> 0x02; AcMode.HEAT -> 0x03; AcMode.FAN -> 0x04
        }
        // Dry owns the fan.
        val fanNib = if (state.mode == AcMode.DRY) 0x0 else when (state.fan) {
            AcFanSpeed.AUTO -> 0x0; AcFanSpeed.LOW -> 0x4; AcFanSpeed.MEDIUM -> 0x8
            AcFanSpeed.HIGH, AcFanSpeed.TURBO -> 0xC
        }
        bytes[6] = ((fanNib shl 4) or modeBits) and 0xFF
        bytes[7] = 0
        bytes[8] = (bytes[4] xor bytes[5] xor bytes[6] xor bytes[7]) and 0xFF
    }

    private fun encodeToshiba(state: AcState): IntArray {
        val frame = scratchBytes.get()!!
        fillToshibaBytes(state, frame)
        return toshibaPattern(frame, 9)
    }

    /** Sends a [length]-byte Toshiba frame twice. */
    private fun toshibaPattern(frame: IntArray, length: Int): IntArray {
        val frameSize = 2 + length * 16 + 2
        val out = IntArray(frameSize * 2)
        val p = writePdmFrameMsb(out, 0, frame, length, 4400, 4400, TOSHIBA_MSB_NIB)
        out[p] = 540; out[p + 1] = 7400
        System.arraycopy(out, 0, out, frameSize, frameSize)
        out[out.lastIndex] = 10000
        return out
    }

    internal fun buildSharpBytes(state: AcState): IntArray {
        val bytes = IntArray(13)
        fillSharpBytes(state, bytes)
        return bytes
    }

    private fun fillSharpBytes(state: AcState, bytes: IntArray) {
        bytes[0] = 0xAA; bytes[1] = 0x5A; bytes[2] = 0xCF; bytes[3] = 0x10
        bytes[4] = (0xC0 or (state.tempC - 15).coerceIn(1, 15)) and 0xFF
        bytes[5] = if (state.power) 0x11 else 0x21
        val modeNib = when (state.mode) {
            AcMode.AUTO -> 0x0; AcMode.HEAT -> 0x1; AcMode.COOL -> 0x2; AcMode.DRY -> 0x3; AcMode.FAN -> 0x4
        }
        val fanNib = when (state.fan) {
            AcFanSpeed.AUTO -> 0x2; AcFanSpeed.LOW -> 0x4; AcFanSpeed.MEDIUM -> 0x3
            AcFanSpeed.HIGH -> 0x5; AcFanSpeed.TURBO -> 0x7
        }
        bytes[6] = ((fanNib shl 4) or modeNib) and 0xFF
        bytes[7] = 0
        // Bit 3 is always set; the low bits hold the louver.
        bytes[8] = if (state.swing) 0x0F else 0x08
        bytes[9] = 0x80; bytes[10] = 0; bytes[11] = 0xE0; bytes[12] = 0x01
        var x = 0
        for (i in 0 until 12) x = x xor bytes[i]
        x = x xor (bytes[12] and 0x0F)
        bytes[12] = ((((x ushr 4) xor (x and 0x0F)) and 0x0F) shl 4) or (bytes[12] and 0x0F)
    }

    private fun encodeSharp(state: AcState): IntArray {
        val buf = scratchBytes.get()!!
        fillSharpBytes(state, buf)
        val out = IntArray(212)
        var p = writePdmFrameLsb(out, 0, buf, 13, 3830, 1890, SHARP_LSB_NIB)
        out[p++] = 465; out[p] = 10000
        return out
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

    private fun buildLsbNibbleTable(bitMark: Int, zeroSpace: Int, oneSpace: Int): IntArray {
        val t = IntArray(128)
        for (nib in 0 until 16) {
            val off = nib shl 3
            t[off] = bitMark; t[off + 1] = if ((nib and 1) != 0) oneSpace else zeroSpace
            t[off + 2] = bitMark; t[off + 3] = if ((nib and 2) != 0) oneSpace else zeroSpace
            t[off + 4] = bitMark; t[off + 5] = if ((nib and 4) != 0) oneSpace else zeroSpace
            t[off + 6] = bitMark; t[off + 7] = if ((nib and 8) != 0) oneSpace else zeroSpace
        }
        return t
    }

    private fun buildMsbNibbleTable(bitMark: Int, zeroSpace: Int, oneSpace: Int): IntArray {
        val t = IntArray(128)
        for (nib in 0 until 16) {
            val off = nib shl 3
            t[off] = bitMark; t[off + 1] = if ((nib and 8) != 0) oneSpace else zeroSpace
            t[off + 2] = bitMark; t[off + 3] = if ((nib and 4) != 0) oneSpace else zeroSpace
            t[off + 4] = bitMark; t[off + 5] = if ((nib and 2) != 0) oneSpace else zeroSpace
            t[off + 6] = bitMark; t[off + 7] = if ((nib and 1) != 0) oneSpace else zeroSpace
        }
        return t
    }

    private fun writeByteMsbTbl(out: IntArray, pos: Int, b: Int, tbl: IntArray): Int {
        System.arraycopy(tbl, ((b ushr 4) and 0xF) shl 3, out, pos, 8)
        System.arraycopy(tbl, (b and 0xF) shl 3, out, pos + 8, 8)
        return pos + 16
    }

    private fun writePdmFrameMsb(
        out: IntArray,
        pos: Int,
        bytes: IntArray,
        length: Int,
        hdrMark: Int,
        hdrSpace: Int,
        tbl: IntArray,
    ): Int {
        var p = pos
        out[p++] = hdrMark
        out[p++] = hdrSpace
        for (i in 0 until length) {
            val b = bytes[i]
            System.arraycopy(tbl, ((b ushr 4) and 0xF) shl 3, out, p, 8)
            System.arraycopy(tbl, (b and 0xF) shl 3, out, p + 8, 8)
            p += 16
        }
        return p
    }

    private fun writePdmFrameLsb(
        out: IntArray,
        pos: Int,
        bytes: IntArray,
        length: Int,
        hdrMark: Int,
        hdrSpace: Int,
        tbl: IntArray,
    ): Int {
        out[pos] = hdrMark
        out[pos + 1] = hdrSpace
        return writeBytesLsbTbl(out, pos + 2, bytes, 0, length, tbl)
    }

    private fun writeBytesLsbTbl(
        out: IntArray,
        pos: Int,
        bytes: IntArray,
        offset: Int,
        length: Int,
        tbl: IntArray,
    ): Int {
        var p = pos
        val end = offset + length
        for (i in offset until end) {
            val b = bytes[i]
            System.arraycopy(tbl, (b and 0xF) shl 3, out, p, 8)
            System.arraycopy(tbl, ((b ushr 4) and 0xF) shl 3, out, p + 8, 8)
            p += 16
        }
        return p
    }
}
