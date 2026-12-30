package com.ez.flipperremote.catalog

import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrSignal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Converter turning MIT-licensed SmartIR JSON files (Broadlink Base64 IR `0x26`
 * and ESPHome Raw microsecond arrays) into standard Flipper `.ir` files.
 */
object SmartIrConverter {
    private val trailingCommaRegex = Regex(",\\s*([}\\]])")
    private val intRegex = Regex("-?\\d+")
    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val BROADLINK_IR_HEADER = 0x26
    private const val BROADLINK_TERMINATOR = 0x0D05
    /** One BroadLink tick is 8192/269 us (about 2^-15 s), the inverse of what [com.ez.flipperremote.ir.external.BroadLinkProtocol] sends. */
    private const val BROADLINK_TICK_US = 8192.0 / 269.0
    /** Tick size used up to 1.0.3, which made every BroadLink recording 7.8% too long. */
    private const val LEGACY_BROADLINK_TICK_US = 269.0 / 8.192
    private const val LEGACY_HEADER = "# Converted from SmartIR ("
    private const val HEADER_SCAN_CHARS = 512

    fun convertJsonToFlipperIr(rawJson: String, label: String = "SmartIR"): Result<String> = runCatching {
        val cleaned = trailingCommaRegex.replace(rawJson, "$1")
        val root = lenientJson.parseToJsonElement(cleaned) as? JsonObject
            ?: error("SmartIR JSON root is not an object")
        val ctrl = (root["supportedController"] as? JsonPrimitive)?.content.orEmpty()
        val enc = (root["commandsEncoding"] as? JsonPrimitive)?.content.orEmpty()
        val commandsObj = root["commands"] as? JsonObject
            ?: error("SmartIR JSON missing commands block")

        val flattened = mutableListOf<Pair<String, String>>()
        flattenCommands(commandsObj, "", flattened)

        val signals = mutableListOf<IrSignal>()
        for ((name, payload) in flattened) {
            val timings = when {
                ctrl == "Broadlink" && enc == "Base64" -> decodeBroadlinkBase64(payload)
                ctrl == "ESPHome" && enc == "Raw" -> parseEspHomeRaw(payload)
                else -> null
            } ?: continue
            signals.add(
                IrSignal.Raw(
                    name = name,
                    frequency = "38000",
                    dutyCycle = "0.330000",
                    data = timings.joinToString(" "),
                )
            )
        }
        if (signals.isEmpty()) error("No decodable IR signals in $label")
        IrFileCodec.serialize(signals, headerComment = "Converted from SmartIR: $label")
    }

    /**
     * Corrects recordings converted up to 1.0.3 without downloading them again. Each stored duration was a rounded
     * multiple of the old tick, so the original tick count is recovered exactly. ESPHome recordings carry the same
     * header but real microseconds, which do not all sit on that grid, so they are returned unchanged.
     */
    fun repairLegacyTiming(text: String): String {
        val scanLimit = minOf(text.length, HEADER_SCAN_CHARS) - 1
        if (scanLimit < 0 || text.lastIndexOf(LEGACY_HEADER, startIndex = scanLimit) < 0) return text
        val lines = text.split('\n').toMutableList()
        var repaired = false
        for (i in lines.indices) {
            val line = lines[i]
            if (!line.startsWith("data:")) continue
            val rawParts = line.substringAfter(':').trim().split(' ')
            val fixed = ArrayList<Int>(rawParts.size)
            for (part in rawParts) {
                val us = part.toIntOrNull() ?: return text
                val ticks = (us / LEGACY_BROADLINK_TICK_US).roundToInt()
                if (ticks <= 0 || (ticks * LEGACY_BROADLINK_TICK_US).roundToInt() != us) return text
                fixed.add((ticks * BROADLINK_TICK_US).roundToInt())
            }
            val suffix = if (line.endsWith('\r')) "\r" else ""
            lines[i] = fixed.joinToString(" ", prefix = "data: ", postfix = suffix)
            repaired = true
        }
        if (!repaired) return text
        return lines.joinToString("\n").replaceFirst(LEGACY_HEADER, "# Converted from SmartIR: (")
    }

    fun decodeBroadlinkBase64(b64: String): IntArray? {
        val bytes = runCatching { Base64.getMimeDecoder().decode(b64.trim()) }.getOrNull() ?: return null
        if (bytes.size < 8 || (bytes[0].toInt() and 0xFF) != BROADLINK_IR_HEADER) return null
        val len = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
        val end = minOf(bytes.size, 4 + len)
        val out = ArrayList<Int>((end - 4).coerceAtLeast(0))
        var i = 4
        while (i < end) {
            var v = bytes[i++].toInt() and 0xFF
            if (v == 0) {
                if (i + 1 >= end) break
                v = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
                i += 2
                if (v == BROADLINK_TERMINATOR) break
                if (v == 0) return null
            }
            val us = (v * BROADLINK_TICK_US).roundToInt()
            if (us <= 0) return null
            out.add(us)
        }
        return if (out.size >= 12) out.toIntArray() else null
    }

    fun parseEspHomeRaw(raw: String): IntArray? {
        val out = ArrayList<Int>(64)
        for (match in intRegex.findAll(raw)) {
            val signed = match.value.toIntOrNull() ?: return null
            if (signed == 0 || signed == Int.MIN_VALUE) return null
            out.add(abs(signed))
        }
        return if (out.size >= 12) out.toIntArray() else null
    }

    private const val MAX_JSON_DEPTH = 16

    private fun sanitizeCommandName(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').trim().ifEmpty { "Cmd" }

    private fun flattenCommands(
        element: JsonElement,
        prefix: String,
        out: MutableList<Pair<String, String>>,
        depth: Int = 0,
    ) {
        if (depth > MAX_JSON_DEPTH) return
        when (element) {
            is JsonPrimitive -> {
                val txt = element.content.trim()
                if (txt.isNotEmpty()) out.add(sanitizeCommandName(prefix) to txt)
            }

            is JsonArray -> {
                if (element.isNotEmpty() && element.all { it is JsonPrimitive && !it.isString && it.content.trim().toIntOrNull() != null }) {
                    val joined = element.joinToString(" ") { (it as JsonPrimitive).content.trim() }
                    if (joined.isNotEmpty()) out.add(sanitizeCommandName(prefix) to joined)
                }
            }

            is JsonObject -> {
                for ((k, v) in element) {
                    val safeKey = k.replace('\r', ' ').replace('\n', ' ')
                    val next = if (prefix.isEmpty()) safeKey else "${prefix}_$safeKey"
                    flattenCommands(v, next, out, depth + 1)
                }
            }
        }
    }
}
