package com.ez.flipperremote.catalog

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import java.util.Locale

@Immutable
data class ParsedCommandKey(
    val protocol: String,
    val addressHex: String,
    val commandHex: String,
) {
    val protocolAddress: String = "$protocol:$addressHex"
    internal val commandByte0Hex: String = if (commandHex.length <= 2) commandHex else commandHex.substring(0, 2)
    internal val isNecFamily: Boolean = protocol == "NEC" || protocol == "NECEXT"
    internal val necAddrByte0Value: Int = if (isNecFamily && addressHex.length >= 2) {
        parseHexByte(addressHex, 0)
    } else {
        -1
    }
    internal val necAddrByte1Value: Int = if (isNecFamily && addressHex.length >= 4) {
        parseHexByte(addressHex, 2)
    } else {
        -1
    }

    /**
     * Alternate NEC/NECEXT command representation between 1-byte `b0` and inverted 2-byte
     * `b0 || (b0 xor 0xFF)`. Returns `null` for non-NEC protocols or non-inverted 2-byte commands.
     */
    internal val necAlternateCommandHex: String? = if (!isNecFamily) {
        null
    } else {
        when (commandHex.length) {
            2 -> {
                val b0 = parseHexByte(commandHex, 0)
                if (b0 >= 0) {
                    val inv = b0 xor 0xFF
                    String(
                        charArrayOf(
                            HEX_UPPER[(b0 ushr 4) and 0xF],
                            HEX_UPPER[b0 and 0xF],
                            HEX_UPPER[(inv ushr 4) and 0xF],
                            HEX_UPPER[inv and 0xF],
                        )
                    )
                } else {
                    null
                }
            }
            4 -> {
                val b0 = parseHexByte(commandHex, 0)
                val b1 = parseHexByte(commandHex, 2)
                if (b0 >= 0 && b1 >= 0 && (b0 xor b1) == 0xFF) {
                    String(charArrayOf(HEX_UPPER[(b0 ushr 4) and 0xF], HEX_UPPER[b0 and 0xF]))
                } else {
                    null
                }
            }
            else -> null
        }
    }

    companion object {
        private val HEX_UPPER = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
        )

        internal val HEX_VAL = ByteArray(128) { i ->
            when (i.toChar()) {
                in '0'..'9' -> (i - '0'.code).toByte()
                in 'A'..'F' -> (i - 'A'.code + 10).toByte()
                in 'a'..'f' -> (i - 'a'.code + 10).toByte()
                else -> -1
            }
        }

        internal fun parseHexByte(s: String, offset: Int): Int {
            if (offset + 1 >= s.length) return -1
            val c0 = s[offset].code
            val c1 = s[offset + 1].code
            if ((c0 or c1) >= 128) return -1
            val hi = HEX_VAL[c0].toInt()
            val lo = HEX_VAL[c1].toInt()
            return if ((hi or lo) >= 0) (hi shl 4) or lo else -1
        }
    }
}

@Immutable
data class RawWaveformSignature(
    val enc: Char,
    val bitCount: Int,
    val hdrMark100: Int,
    val hdrSpace100: Int,
    val short100: Int,
    val long100: Int,
    val bitsHex: String,
) {
    /**
     * MSB-aligned 64-bit packed bitstream for fast XOR+popcnt similarity.
     * [packedNibbles] is `bitsHex.length` (0..16) when all characters are valid hex digits,
     * or `-1` when fallback nibble-by-nibble comparison is required.
     */
    internal val bits64: Long
    internal val packedNibbles: Int

    init {
        val len = bitsHex.length
        if (len <= 16) {
            var acc = 0L
            var ok = true
            val hexTable = ParsedCommandKey.HEX_VAL
            for (i in 0 until len) {
                val c = bitsHex[i].code
                if (c >= 128) {
                    ok = false
                    break
                }
                val v = hexTable[c].toInt()
                if (v < 0) {
                    ok = false
                    break
                }
                acc = acc or (v.toLong() shl (60 - (i shl 2)))
            }
            if (ok) {
                bits64 = acc
                packedNibbles = len
            } else {
                bits64 = 0L
                packedNibbles = -1
            }
        } else {
            bits64 = 0L
            packedNibbles = -1
        }
    }

    fun toCompactString(): String = "$enc:$bitCount:$hdrMark100:$hdrSpace100:$short100:$long100:$bitsHex"

    companion object {
        private fun parseIntSlice(s: String, start: Int, end: Int): Int {
            if (start >= end) return -1
            var value = 0
            for (i in start until end) {
                val d = s[i] - '0'
                if (d !in 0..9) return -1
                value = value * 10 + d
            }
            return value
        }

        fun parse(encoded: String): RawWaveformSignature? = parseBounded(encoded, encoded.length)

        internal fun parseToken(token: String): RawWaveformSignature? {
            val at = token.indexOf('@')
            return parseBounded(token, if (at > 0) at else token.length)
        }

        private fun parseBounded(encoded: String, limit: Int): RawWaveformSignature? {
            if (limit < 13) return null
            val c1 = encoded.indexOf(':')
            if (c1 != 1 || c1 >= limit) return null
            val c2 = encoded.indexOf(':', c1 + 1)
            if (c2 < 0 || c2 >= limit) return null
            val c3 = encoded.indexOf(':', c2 + 1)
            if (c3 < 0 || c3 >= limit) return null
            val c4 = encoded.indexOf(':', c3 + 1)
            if (c4 < 0 || c4 >= limit) return null
            val c5 = encoded.indexOf(':', c4 + 1)
            if (c5 < 0 || c5 >= limit) return null
            val c6 = encoded.indexOf(':', c5 + 1)
            if (c6 < 0 || c6 + 1 >= limit) return null

            val enc = encoded[0]
            val bitCount = parseIntSlice(encoded, c1 + 1, c2)
            val hdrM = parseIntSlice(encoded, c2 + 1, c3)
            val hdrS = parseIntSlice(encoded, c3 + 1, c4)
            val shortQ = parseIntSlice(encoded, c4 + 1, c5)
            val longQ = parseIntSlice(encoded, c5 + 1, c6)
            if (bitCount < 0 || hdrM < 0 || hdrS < 0 || shortQ < 0 || longQ < 0) return null
            val c7 = encoded.indexOf(':', c6 + 1)
            val bitsEnd = if (c7 in (c6 + 1) until limit) c7 else limit
            var hasLower = false
            for (i in (c6 + 1) until bitsEnd) {
                if (encoded[i] in 'a'..'f') {
                    hasLower = true
                    break
                }
            }
            val rawBits = encoded.substring(c6 + 1, bitsEnd)
            val bits = if (!hasLower) rawBits else rawBits.uppercase(Locale.ROOT)
            return RawWaveformSignature(enc, bitCount, hdrM, hdrS, shortQ, longQ, bits)
        }
    }
}

@Immutable
data class AnalyzedSignal(
    val signal: IrSignal,
    val parsedKey: ParsedCommandKey?,
    val rawSignature: RawWaveformSignature?,
    val summary: String,
)

@Immutable
data class SignalMatchResult(
    val entry: IrdbRemoteEntry,
    val score: Int,
    val matchedCapturedCount: Int,
    val totalCapturedCount: Int,
    val exactButtonHits: Int,
    val protocolAddressHits: Int,
    val rawWaveformHits: Int,
    val reason: String,
)

@Immutable
data class StatefulAcFamilyMatch(
    val family: AcProtocolFamily,
    val confidencePercent: Int,
    val reason: String,
)

@Immutable
data class MatchReport(
    val analyzedSignals: List<AnalyzedSignal> = emptyList(),
    val matches: List<SignalMatchResult> = emptyList(),
    val statefulAcMatches: List<StatefulAcFamilyMatch> = emptyList(),
)

enum class ButtonRole(val label: String) {
    POWER("Power"),
    OFF("Off"),
    ON_SPEED("On / Speed"),
    SPEED("Speed"),
    SPEED_UP("Speed +"),
    SPEED_DOWN("Speed −"),
    SWING("Swing"),
    MODE("Mode"),
    TIMER("Timer"),
    COOL("Cool"),
    HEAT("Heat"),
    LIGHT("Light"),
    ION("Ion"),
    MUTE("Mute"),
    VOL_UP("Vol +"),
    VOL_DOWN("Vol −"),
    CH_UP("Ch +"),
    CH_DOWN("Ch −"),
    OTHER("Other");

    companion object {
        private val ON_SPEED_SET = setOf("on_speed", "power_speed", "boot")
        private val OFF_SET = setOf("power_off", "pwr_off", "off", "shutdown", "fan_off")
        private val POWER_SET = setOf("power", "pwr", "on_off", "power_toggle", "power_on", "pwr_on", "on", "power_r", "vent_on_off", "fire_power")
        private val SPEED_UP_SET = setOf("speed_up", "speed_plus", "speedup", "fanspeed_plus", "fan_up", "fan_plus", "wind_up", "increase_fan_speed", "up")
        private val SPEED_DOWN_SET = setOf("speed_dn", "speed_down", "speed_minus", "speed_dwn", "speeddown", "fanspeed_minus", "fan_dn", "fan_down", "fan_minus", "wind_dn", "wind_down", "decrease_fan_speed", "down")
        private val SPEED_LITERAL_SET = setOf("low", "med", "medium", "high", "hi_lo", "high_low", "1", "2", "3", "p0w")
        private val classifyCache = java.util.concurrent.ConcurrentHashMap<String, ButtonRole>(256)

        fun classify(rawName: String): ButtonRole {
            classifyCache[rawName]?.let { return it }
            val result = classifyUncached(rawName)
            if (classifyCache.size < 1024) classifyCache[rawName] = result
            return result
        }

        private fun classifyUncached(rawName: String): ButtonRole {
            val k = IrPrimarySignalSelector.normalizeKey(rawName)
            if (k.isEmpty()) return OTHER
            return when {
                k in ON_SPEED_SET -> ON_SPEED
                k in OFF_SET -> OFF
                k in POWER_SET -> POWER
                k in SPEED_UP_SET -> SPEED_UP
                k in SPEED_DOWN_SET -> SPEED_DOWN
                k.contains("vol") && (k.contains("up") || k.contains("plus")) -> VOL_UP
                k.contains("vol") && (k.contains("dn") || k.contains("down") || k.contains("minus")) -> VOL_DOWN
                (k.startsWith("ch_") || k.contains("channel")) && (k.contains("up") || k.contains("plus") || k.contains("next")) -> CH_UP
                (k.startsWith("ch_") || k.contains("channel")) && (k.contains("dn") || k.contains("down") || k.contains("minus") || k.contains("prev")) -> CH_DOWN
                k.contains("mute") || k.contains("silent") -> MUTE
                k.contains("speed") || k.contains("velocidad") || k.contains("fan_level") || k.contains("airflow") || k in SPEED_LITERAL_SET -> SPEED
                k.contains("swing") || k.contains("osc") || k.contains("shake") || k.contains("rotate") || k.contains("spin") || k.contains("wind_direction") || k.contains("left_right") || k == "turn" -> SWING
                k.contains("timer") || k.contains("tiempo") || k.contains("timeout") || k == "time" || k.endsWith("hr") || k.endsWith("_hr") -> TIMER
                k.contains("mode") || k == "mod" || k.contains("wind_type") || k.contains("breeze") || k.contains("natural") || k.contains("sleep") || k.contains("gentle") || k.contains("soft_wind") || k == "eco" || k == "wind" -> MODE
                k.contains("cool") || k.contains("cold") || k.contains("frio") || k.contains("refresh") || k.contains("mist") || k.contains("moist") || k.contains("humid") || k.contains("atomization") -> COOL
                k.contains("heat") || k.contains("calor") || k.contains("warm") -> HEAT
                k.contains("light") || k.contains("led") || k.contains("lamp") || k == "lap" || k.contains("lantern") || k.contains("display") || k.contains("screen") || k.contains("dimmer") -> LIGHT
                k.contains("ion") || k.contains("purify") || k.contains("fresh") || k.contains("plasma") -> ION
                k.startsWith("power") || k.startsWith("pwr") -> POWER
                else -> OTHER
            }
        }

        fun classifyNames(names: List<String>, hasSeparateOff: Boolean = false): ButtonRole =
            classifyNamesLazy(names) { hasSeparateOff }

        internal inline fun classifyNamesLazy(names: List<String>, hasSeparateOff: () -> Boolean): ButtonRole {
            if (names.isEmpty()) return OTHER
            var hasPower = false
            var hasSpeed = false
            var firstNonOther: ButtonRole? = null
            var hasBareOn = false
            for (i in names.indices) {
                val n = names[i]
                val role = classify(n)
                if (role == ON_SPEED) return ON_SPEED
                if (role == POWER) {
                    hasPower = true
                    if (!hasBareOn && IrPrimarySignalSelector.normalizeKey(n) == "on") hasBareOn = true
                }
                if (role == SPEED) hasSpeed = true
                if (firstNonOther == null && role != OTHER) firstNonOther = role
            }
            if (hasPower && hasSpeed) return ON_SPEED
            if (hasBareOn && hasSeparateOff()) return ON_SPEED
            return firstNonOther ?: OTHER
        }

        fun isCompatible(expected: ButtonRole, actual: ButtonRole): Boolean {
            if (expected == actual) return true
            return when (expected) {
                ON_SPEED -> actual == POWER || actual == SPEED
                POWER -> actual == ON_SPEED || actual == OFF
                SPEED -> actual == ON_SPEED || actual == SPEED_UP
                else -> false
            }
        }
    }
}

@Immutable
data class ButtonSignalQuery(
    val signal: IrSignal,
    val sourceButtonName: String = signal.name,
    val expectedRole: ButtonRole? = null,
)

@Immutable
data class MatchedButtonMapping(
    val sourceButtonName: String,
    val signalCodeLabel: String,
    val candidateButtonNames: List<String>,
    val candidateRole: ButtonRole,
    val matchScore: Int,
) {
    val displayButtonName: String get() = candidateButtonNames.firstOrNull() ?: ""
}

@Immutable
data class SignalPivotMatch(
    val entry: IrdbRemoteEntry,
    val score: Int,
    val matchedButtons: List<MatchedButtonMapping>,
    val siblingOverlapCount: Int,
    val totalSiblingCount: Int,
    val alternateSources: List<String> = emptyList(),
) {
    val primaryMapping: MatchedButtonMapping? get() = matchedButtons.firstOrNull()
    val primaryRole: ButtonRole get() = primaryMapping?.candidateRole ?: ButtonRole.OTHER
}

@Immutable
data class SignalPivotReport(
    val analyzedQueries: List<AnalyzedSignal> = emptyList(),
    val matches: List<SignalPivotMatch> = emptyList(),
    val categoryCounts: List<Pair<String, Int>> = emptyList(),
    val roleCounts: List<Pair<ButtonRole, Int>> = emptyList(),
    val totalCategoryMatches: Int = 0,
)
