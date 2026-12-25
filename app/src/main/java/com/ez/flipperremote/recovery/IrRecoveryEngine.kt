package com.ez.flipperremote.recovery

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.ir.IrSignal
import java.util.Locale

enum class IrScanProtocol(
    val flipperName: String,
    val defaultAddress: String,
    val maxCommand: Int,
) {
    NEC("NEC", "00 00 00 00", 0xFF),
    NEC_EXT("NECext", "00 00 00 00", 0xFF),
    FAN_PWM_12("FanPWM12", "36", 0x3F),
    SAMSUNG32("Samsung32", "07 00 00 00", 0xFF),
    RC5("RC5", "00 00 00 00", 0x3F),
    RC6("RC6", "00 00 00 00", 0xFF),
    SIRC("SIRC", "01 00 00 00", 0x7F),
    SIRC15("SIRC15", "01 00 00 00", 0x7F),
    SIRC20("SIRC20", "01 00 00 00", 0x7F),
    PIONEER("Pioneer", "A5 00 00 00", 0xFF),
    RCA("RCA", "0F 00 00 00", 0xFF),
    ;

    companion object {
        fun fromFlipperName(raw: String): IrScanProtocol? =
            entries.firstOrNull { it.flipperName.equals(raw.trim(), ignoreCase = true) }
    }
}

@Immutable
data class DraftButton(
    val id: Long,
    val signal: IrSignal,
    val sourceLabel: String,
)

object IrRecoveryEngine {
    val quickLabelPresets: List<String> = listOf(
        "Power", "Power_On", "Power_Off", "Speed", "Speed_1", "Speed_2", "Speed_3",
        "Swing", "Timer", "Mode", "Light", "Sleep", "Natural", "Mute",
    )

    /** Most common 6-bit prefixes observed across 167 12-bit Asian PWM fan remotes. */
    val fanPwm12PrefixPresets: List<Pair<String, String>> = listOf(
        "36" to "0x36 (Senko/Midea/3M)",
        "37" to "0x37 (Midea/OEM)",
        "30" to "0x30 (OEM)",
        "32" to "0x32",
        "33" to "0x33",
    )

    /** Most common NEC fan addresses (Daewoo, Japan, Sharp, Hatari, Asian OEM fans). */
    val necFanAddressPresets: List<Pair<String, String>> = listOf(
        "00 00 00 00" to "00 (Daewoo/OEM)",
        "80 00 00 00" to "80 (Japan/OEM)",
        "01 00 00 00" to "01 (Sharp/OEM)",
        "02 00 00 00" to "02 (Hatari/OEM)",
        "4B 00 00 00" to "4B (Toshiba)",
    )

    fun extractFingerprints(signals: List<IrSignal>): Set<String> {
        val result = LinkedHashSet<String>()
        for (sig in signals) {
            when (sig) {
                is IrSignal.Parsed -> {
                    val proto = sig.protocol.trim().uppercase(Locale.ROOT)
                    val addr = normalizeAddressHexStrict(sig.address)?.replace(" ", "")
                    if (proto.isNotEmpty() && addr != null) result.add("$proto:$addr")
                }

                is IrSignal.Raw -> {
                    val analyzed = IrSignalMatcher.analyzeSignal(sig)
                    val pk = analyzed.parsedKey
                    val rawSig = analyzed.rawSignature
                    if (pk != null) {
                        result.add(pk.protocolAddress)
                    } else if (rawSig != null && rawSig.enc == 'B' && rawSig.bitCount == 12) {
                        val word12 = rawSig.bitsHex.toIntOrNull(16) ?: continue
                        val prefix6 = (word12 ushr 6) and 0x3F
                        result.add(String.format(Locale.ROOT, "FANPWM12:%02X", prefix6))
                    }
                }
            }
        }
        return result
    }

    fun extractPrimaryProtocolAndAddress(signals: List<IrSignal>): Pair<IrScanProtocol, String>? {
        val counts = LinkedHashMap<Pair<IrScanProtocol, String>, Int>()
        for (sig in signals) {
            when (sig) {
                is IrSignal.Parsed -> {
                    val proto = IrScanProtocol.fromFlipperName(sig.protocol) ?: continue
                    val addr = normalizeAddressHexStrict(sig.address) ?: continue
                    val key = proto to addr
                    counts[key] = (counts[key] ?: 0) + 1
                }

                is IrSignal.Raw -> {
                    val analyzed = IrSignalMatcher.analyzeSignal(sig)
                    val pk = analyzed.parsedKey
                    val rawSig = analyzed.rawSignature
                    if (pk != null) {
                        val proto = IrScanProtocol.fromFlipperName(pk.protocol) ?: continue
                        val addr = normalizeAddressHexStrict(pk.addressHex) ?: continue
                        val key = proto to addr
                        counts[key] = (counts[key] ?: 0) + 1
                    } else if (rawSig != null && rawSig.enc == 'B' && rawSig.bitCount == 12) {
                        val word12 = rawSig.bitsHex.toIntOrNull(16) ?: continue
                        val prefix6 = (word12 ushr 6) and 0x3F
                        val key = IrScanProtocol.FAN_PWM_12 to String.format(Locale.ROOT, "%02X", prefix6)
                        counts[key] = (counts[key] ?: 0) + 1
                    }
                }
            }
        }
        return counts.maxByOrNull { it.value }?.key
    }

    fun normalizeAddressHexStrict(raw: String): String? {
        val rawTokens = raw.trim()
            .split(Regex("[\\s,:-]+"))
            .filter { it.isNotEmpty() }
        if (rawTokens.isEmpty()) return null

        val byteValues = ArrayList<Int>(4)
        for (tok in rawTokens) {
            val clean = tok.removePrefix("0x").removePrefix("0X")
            if (clean.isEmpty()) return null
            if (clean.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
            val chunks = if (clean.length > 2) clean.chunked(2) else listOf(clean)
            for (chunk in chunks) {
                val parsed = chunk.toIntOrNull(16) ?: return null
                if (parsed !in 0..0xFF) return null
                byteValues.add(parsed)
                if (byteValues.size > 4) return null
            }
        }
        if (byteValues.isEmpty()) return null
        val bytes = IntArray(4)
        byteValues.forEachIndexed { i, v -> bytes[i] = v and 0xFF }
        return bytes.joinToString(" ") { String.format(Locale.ROOT, "%02X", it) }
    }

    fun normalizeAddressHex(raw: String): String =
        normalizeAddressHexStrict(raw) ?: "00 00 00 00"

    fun normalizeFanPwmPrefix(raw: String): Int {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X").takeWhile { it.isLetterOrDigit() }
        val parsed = clean.toIntOrNull(16) ?: 0x36
        return parsed and 0x3F
    }

    fun formatCommandHex(commandCode: Int): String {
        val safe = commandCode.coerceAtLeast(0)
        return String.format(Locale.ROOT, "%02X %02X 00 00", safe and 0xFF, (safe ushr 8) and 0xFF)
    }

    fun buildFingerprint(protocol: IrScanProtocol, addressRaw: String): String {
        if (protocol == IrScanProtocol.FAN_PWM_12) {
            return "FANPWM12:${String.format(Locale.ROOT, "%02X", normalizeFanPwmPrefix(addressRaw))}"
        }
        return "${protocol.flipperName.uppercase(Locale.ROOT)}:${normalizeAddressHex(addressRaw).replace(" ", "")}"
    }

    fun buildScanSignal(
        protocol: IrScanProtocol,
        addressRaw: String,
        commandCode: Int,
        name: String? = null,
    ): IrSignal {
        val clamped = commandCode.coerceIn(0, protocol.maxCommand)
        if (protocol == IrScanProtocol.FAN_PWM_12) {
            return buildFanPwm12Signal(
                prefix6 = normalizeFanPwmPrefix(addressRaw),
                command6 = clamped,
                name = name,
            )
        }
        val signalName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: String.format(Locale.ROOT, "Cmd_%02X", clamped)
        return IrSignal.Parsed(
            name = signalName,
            protocol = protocol.flipperName,
            address = normalizeAddressHex(addressRaw),
            // NECext carries a raw 16-bit command, and real remotes send the code followed by its inverse.
            command = formatCommandHex(
                if (protocol == IrScanProtocol.NEC_EXT) clamped or ((clamped.inv() and 0xFF) shl 8) else clamped,
            ),
        )
    }

    /**
     * Encodes a 12-bit Asian PWM fan command (PT2248 / SC6121 / Senko / Midea / 3M style):
     * 12 bits MSB-first (`prefix6 << 6 | command6`), bit 1 = 1260us mark + 420us space,
     * bit 0 = 420us mark + 1260us space, 8000us inter-frame gap, repeated 4 times at 38 kHz.
     */
    fun buildFanPwm12Signal(
        prefix6: Int,
        command6: Int,
        name: String? = null,
    ): IrSignal.Raw {
        val word12 = ((prefix6 and 0x3F) shl 6) or (command6 and 0x3F)
        val signalName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: String.format(Locale.ROOT, "Fan_%03X", word12)
        val pattern = ArrayList<Int>(24 * 4)
        repeat(4) {
            for (bit in 11 downTo 0) {
                val isOne = ((word12 ushr bit) and 1) == 1
                if (isOne) {
                    pattern.add(1260)
                    pattern.add(if (bit == 0) 8000 else 420)
                } else {
                    pattern.add(420)
                    pattern.add(if (bit == 0) 8000 else 1260)
                }
            }
        }
        return IrSignal.Raw(
            name = signalName,
            frequency = "38000",
            dutyCycle = "0.330000",
            data = pattern.joinToString(" "),
        )
    }
}
