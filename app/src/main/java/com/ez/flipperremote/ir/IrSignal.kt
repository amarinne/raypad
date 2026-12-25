package com.ez.flipperremote.ir

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
sealed interface IrSignal {
    val name: String

    data class Parsed(
        override val name: String,
        val protocol: String,
        val address: String,
        val command: String,
    ) : IrSignal

    data class Raw(
        override val name: String,
        val frequency: String,
        val dutyCycle: String,
        val data: String,
    ) : IrSignal

    fun renamed(newName: String): IrSignal = when (this) {
        is Parsed -> copy(name = newName)
        is Raw -> copy(name = newName)
    }
}

class IrBurst(
    val frequencyHz: Int,
    val patternUs: IntArray,
    val repeatPatternUs: IntArray? = null,
    val repeatPeriodMs: Long = 108L,
)

sealed interface IrEncodeResult {
    data class Success(val burst: IrBurst) : IrEncodeResult
    data class UnsupportedProtocol(val protocol: String) : IrEncodeResult
    data class InvalidSignal(val reason: String) : IrEncodeResult
}

object IrFileCodec {
    fun parse(content: String): List<IrSignal> {
        val len = content.length
        if (len == 0) return emptyList()
        val out = ArrayList<IrSignal>((len ushr 7).coerceIn(8, 128))

        var hasAnyField = false
        var name = ""
        var typeKind = 0 // 1 = parsed, 2 = raw
        var protocol = ""
        var address = ""
        var command = ""
        var frequency = ""
        var dutyCycle = ""
        var data = ""

        var lastProtocol = ""
        var lastAddress = ""
        var lastFrequency = ""
        var lastDutyCycle = ""

        fun flushBlock() {
            if (!hasAnyField) return
            if (name.isNotEmpty()) {
                when (typeKind) {
                    1 -> out.add(
                        IrSignal.Parsed(
                            name = name,
                            protocol = protocol,
                            address = address,
                            command = command,
                        )
                    )
                    2 -> out.add(
                        IrSignal.Raw(
                            name = name,
                            frequency = frequency,
                            dutyCycle = dutyCycle.ifEmpty { "0.330000" },
                            data = data,
                        )
                    )
                }
            }
            hasAnyField = false
            name = ""
            typeKind = 0
            protocol = ""
            address = ""
            command = ""
            frequency = ""
            dutyCycle = ""
            data = ""
        }

        var pos = 0
        var nextColon = -1
        while (pos < len) {
            var lineEnd = content.indexOf('\n', pos)
            if (lineEnd < 0) lineEnd = len
            var s = pos
            var e = lineEnd
            pos = lineEnd + 1
            while (s < e && content[s] <= ' ') s++
            while (e > s && content[e - 1] <= ' ') e--
            if (s >= e || content[s] == '#') continue

            // indexOf is vectorized. Keeping the last hit stops files with many colon-free lines from being rescanned.
            if (nextColon < s) nextColon = content.indexOf(':', s)
            if (nextColon < 0) break
            val colon = nextColon
            if (colon == s || colon >= e) continue

            var ke = colon
            while (ke > s && content[ke - 1] <= ' ') ke--
            val kLen = ke - s
            if (kLen <= 0) continue

            var vs = colon + 1
            while (vs < e && content[vs] <= ' ') vs++
            val vLen = e - vs

            when (kLen) {
                4 -> when (content[s]) {
                    'n' -> if (content[s + 1] == 'a' && content[s + 2] == 'm' && content[s + 3] == 'e') {
                        if (hasAnyField) flushBlock()
                        hasAnyField = true
                        name = content.substring(vs, e)
                    }
                    't' -> if (content[s + 1] == 'y' && content[s + 2] == 'p' && content[s + 3] == 'e') {
                        hasAnyField = true
                        typeKind = when {
                            vLen == 6 && (content[vs] == 'p' || content[vs] == 'P') && content.regionMatches(vs, "parsed", 0, 6, ignoreCase = true) -> 1
                            vLen == 3 && (content[vs] == 'r' || content[vs] == 'R') && content.regionMatches(vs, "raw", 0, 3, ignoreCase = true) -> 2
                            else -> 0
                        }
                    }
                    'd' -> if (content[s + 1] == 'a' && content[s + 2] == 't' && content[s + 3] == 'a') {
                        hasAnyField = true
                        data = content.substring(vs, e)
                    }
                }
                7 -> when (content[s]) {
                    'a' -> if (content.regionMatches(s, "address", 0, 7)) {
                        hasAnyField = true
                        address = if (vLen == lastAddress.length && content.regionMatches(vs, lastAddress, 0, vLen)) {
                            lastAddress
                        } else {
                            content.substring(vs, e).also { lastAddress = it }
                        }
                    }
                    'c' -> if (content.regionMatches(s, "command", 0, 7)) {
                        hasAnyField = true
                        command = content.substring(vs, e)
                    }
                }
                8 -> if (content[s] == 'p' && content.regionMatches(s, "protocol", 0, 8)) {
                    hasAnyField = true
                    protocol = if (vLen == lastProtocol.length && content.regionMatches(vs, lastProtocol, 0, vLen)) {
                        lastProtocol
                    } else {
                        content.substring(vs, e).also { lastProtocol = it }
                    }
                }
                9 -> if (content[s] == 'f' && content.regionMatches(s, "frequency", 0, 9)) {
                    hasAnyField = true
                    frequency = if (vLen == lastFrequency.length && content.regionMatches(vs, lastFrequency, 0, vLen)) {
                        lastFrequency
                    } else {
                        content.substring(vs, e).also { lastFrequency = it }
                    }
                }
                10 -> if (content[s] == 'd' && content.regionMatches(s, "duty_cycle", 0, 10)) {
                    hasAnyField = true
                    dutyCycle = if (vLen == lastDutyCycle.length && content.regionMatches(vs, lastDutyCycle, 0, vLen)) {
                        lastDutyCycle
                    } else {
                        content.substring(vs, e).also { lastDutyCycle = it }
                    }
                }
            }
        }
        flushBlock()
        return out
    }

    fun serialize(signals: List<IrSignal>, headerComment: String? = null): String {
        val deduped = deduplicate(signals)
        val sb = StringBuilder()
        sb.appendLine("Filetype: IR signals file")
        sb.appendLine("Version: 1")
        val cleanHeader = headerComment?.let(::sanitizeSingleLine)?.takeIf { it.isNotEmpty() }
        if (cleanHeader != null) {
            sb.appendLine("# $cleanHeader")
        }
        for (sig in deduped) {
            sb.appendLine("#")
            sb.appendLine("name: ${sanitizeSingleLine(sig.name)}")
            when (sig) {
                is IrSignal.Parsed -> {
                    sb.appendLine("type: parsed")
                    sb.appendLine("protocol: ${sanitizeSingleLine(sig.protocol)}")
                    sb.appendLine("address: ${sanitizeSingleLine(sig.address)}")
                    sb.appendLine("command: ${sanitizeSingleLine(sig.command)}")
                }

                is IrSignal.Raw -> {
                    sb.appendLine("type: raw")
                    sb.appendLine("frequency: ${sanitizeSingleLine(sig.frequency)}")
                    sb.appendLine("duty_cycle: ${sanitizeSingleLine(sig.dutyCycle)}")
                    sb.appendLine("data: ${sanitizeSingleLine(sig.data)}")
                }
            }
        }
        return sb.toString()
    }

    private fun sanitizeSingleLine(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').trim()

    private fun deduplicate(signals: List<IrSignal>): List<IrSignal> {
        val used = HashSet<String>()
        return signals.mapIndexed { idx, sig ->
            val base = sanitizeSingleLine(sig.name).ifEmpty { "Button_${idx + 1}" }
            var candidate = base
            var n = 2
            while (!used.add(candidate.lowercase(Locale.ROOT))) {
                candidate = "${base}_$n"
                n++
            }
            if (candidate == sig.name) sig else sig.renamed(candidate)
        }
    }
}
