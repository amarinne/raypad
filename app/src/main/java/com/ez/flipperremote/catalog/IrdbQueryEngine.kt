package com.ez.flipperremote.catalog

import com.ez.flipperremote.recovery.IrRecoveryEngine
import java.util.Collections
import java.util.Locale

internal object IrdbQueryEngine {
    val brandTypoFixes: Map<String, String> = mapOf(
        "mitsubushi" to "Mitsubishi",
        "daikin" to "Daikin",
    )

    val searchAliases: Map<String, List<String>> = mapOf(
        "mitsubishi" to listOf("mitsubushi"),
        "mitsubushi" to listOf("mitsubishi"),
        "funiki" to listOf("coolix", "midea", "gree"),
        "aikibi" to listOf("aux"),
        "casper" to listOf("coolix", "midea"),
        "kdk" to listOf("lesheng", "panasonic"),
        "westinghouse" to listOf("longsheng"),
        "daewoo" to listOf("longsheng"),
        "xiaomi" to listOf("mi"),
        "mi" to listOf("xiaomi"),
    )

    private val protocolAliases: Map<String, String> = mapOf(
        "nec" to "NEC",
        "necext" to "NECEXT",
        "nec_ext" to "NECEXT",
        "nec42" to "NEC42",
        "nec42ext" to "NEC42EXT",
        "samsung" to "SAMSUNG32",
        "samsung32" to "SAMSUNG32",
        "rc5" to "RC5",
        "rc5x" to "RC5X",
        "rc6" to "RC6",
        "sirc" to "SIRC",
        "sony" to "SIRC",
        "sirc15" to "SIRC15",
        "sirc20" to "SIRC20",
        "kaseikyo" to "KASEIKYO",
        "pioneer" to "PIONEER",
        "rca" to "RCA",
    )

    private val rawProtocolAliases: Set<String> = setOf("raw", "raw_only", "rawonly", "fanpwm12", "b12", "pwm12")

    private val sourceAliases: Map<String, Int> = mapOf(
        "stateful" to IrdbRemoteEntry.SOURCE_STATEFUL_AC,
        "ac" to IrdbRemoteEntry.SOURCE_STATEFUL_AC,
        "mi" to IrdbRemoteEntry.SOURCE_MI_REMOTE,
        "miremote" to IrdbRemoteEntry.SOURCE_MI_REMOTE,
        "kukong" to IrdbRemoteEntry.SOURCE_MI_REMOTE,
        "irdb" to IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
        "flipper" to IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
        "flipperirdb" to IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
        "smartir" to IrdbRemoteEntry.SOURCE_SMART_IR,
        "smart" to IrdbRemoteEntry.SOURCE_SMART_IR,
    )

    private val KNOWN_QUERY_OPERATORS = setOf(
        "proto", "protocol", "addr", "address", "key", "btn", "button",
        "src", "source", "cached", "offline",
    )

    private val EMPTY_PARSED_QUERY = ParsedCatalogQuery(raw = "")

    fun parseCatalogQuery(rawQuery: String): ParsedCatalogQuery {
        val qLen = rawQuery.length
        if (qLen == 0) return EMPTY_PARSED_QUERY
        var start = 0
        while (start < qLen && rawQuery[start].isWhitespace()) start++
        if (start >= qLen) return ParsedCatalogQuery(raw = rawQuery)
        var end = qLen
        while (end > start && rawQuery[end - 1].isWhitespace()) end--
        var hasSpecial = false
        var hasInternalWs = false
        for (i in start until end) {
            val c = rawQuery[i]
            if (c == ':' || c == '"') {
                hasSpecial = true
                break
            }
            if (c.isWhitespace()) hasInternalWs = true
        }
        if (!hasSpecial) {
            if (!hasInternalWs) {
                val slice = if (start == 0 && end == qLen) rawQuery else rawQuery.substring(start, end)
                val tok = IrdbRemoteEntry.asciiLowercase(slice)
                return ParsedCatalogQuery(raw = rawQuery, freeTokens = Collections.singletonList(tok))
            }
            val tokens = splitLowerTokens(rawQuery)
            return if (tokens.isEmpty()) {
                ParsedCatalogQuery(raw = rawQuery)
            } else {
                ParsedCatalogQuery(raw = rawQuery, freeTokens = tokens)
            }
        }
        val tokens = tokenizeQuotedQuery(rawQuery)
        if (tokens.isEmpty()) return ParsedCatalogQuery(raw = rawQuery)

        val freeTokens = ArrayList<String>(tokens.size)
        var proto: String? = null
        var rawOnly = false
        var addrHex: String? = null
        var keyFilter: String? = null
        var srcFilter: Int? = null
        var cachedOnly: Boolean? = null
        val warnings = ArrayList<String>(2)

        for (rawTok in tokens) {
            val colon = rawTok.indexOf(':')
            if (colon <= 0) {
                freeTokens.add(IrdbRemoteEntry.asciiLowercase(rawTok))
                continue
            }
            val opRaw = rawTok.substring(0, colon)
            val op = IrdbRemoteEntry.asciiLowercase(opRaw)
            if (colon == rawTok.lastIndex) {
                val opNorm = op.replace("-", "").replace("_", "")
                if (op in KNOWN_QUERY_OPERATORS || opNorm in protocolAliases) continue
                freeTokens.add(IrdbRemoteEntry.asciiLowercase(rawTok))
                continue
            }
            val value = rawTok.substring(colon + 1).trim().trim('"')
            if (value.isEmpty()) continue

            when (op) {
                "proto", "protocol" -> {
                    val vNorm = value.lowercase(Locale.ROOT).replace("-", "").replace(" ", "")
                    when {
                        vNorm in rawProtocolAliases -> rawOnly = true
                        protocolAliases.containsKey(vNorm) -> proto = protocolAliases[vNorm]
                        else -> warnings.add("Unknown proto '$value' (try NEC, NECEXT, SAMSUNG32, RC5, RC6, SIRC, RAW)")
                    }
                }
                "addr", "address" -> {
                    val parsedAddr = parseStrictHexAddress(value)
                    if (parsedAddr == null) {
                        warnings.add("Invalid hex address '$value'")
                    } else {
                        addrHex = parsedAddr
                    }
                }
                "key", "btn", "button" -> keyFilter = normalizeKeySearch(value)
                "src", "source" -> {
                    val sNorm = value.lowercase(Locale.ROOT).replace("-", "").replace("_", "").replace(" ", "")
                    val mapped = sourceAliases[sNorm]
                    if (mapped != null) srcFilter = mapped
                    else warnings.add("Unknown src '$value' (try stateful, mi, irdb, smartir)")
                }
                "cached", "offline" -> {
                    when (value.lowercase(Locale.ROOT)) {
                        "true", "yes", "1" -> cachedOnly = true
                        "false", "no", "0" -> cachedOnly = false
                        else -> warnings.add("Use cached:true or cached:false")
                    }
                }
                else -> {
                    val protoNorm = op.replace("-", "").replace("_", "")
                    val mappedProto = protocolAliases[protoNorm]
                    val parsedAddr = if (mappedProto != null) parseStrictHexAddress(value) else null
                    if (mappedProto != null && parsedAddr != null) {
                        proto = mappedProto
                        addrHex = parsedAddr
                    } else if (mappedProto != null) {
                        warnings.add("Invalid hex address '$value'")
                    } else {
                        warnings.add("Unknown filter '$opRaw:' (use proto:, addr:, key:, src:, cached:)")
                    }
                }
            }
        }

        if (rawOnly) {
            proto = null
            addrHex = null
        }

        val chip = when {
            rawOnly -> "Raw only"
            proto != null && addrHex != null -> "$proto:$addrHex"
            proto != null -> proto
            addrHex != null -> "Addr $addrHex"
            else -> null
        }

        return ParsedCatalogQuery(
            raw = rawQuery,
            freeTokens = freeTokens,
            protocolFilter = proto,
            rawOnly = rawOnly,
            addressHex = addrHex,
            keyFilter = keyFilter,
            sourceIdFilter = srcFilter,
            cachedOnly = cachedOnly,
            normalizedChip = chip,
            warning = warnings.firstOrNull(),
        )
    }

    fun matchesStructuredFilters(
        entry: IrdbRemoteEntry,
        protoFilter: String?,
        rawOnly: Boolean,
        addrHex: String?,
        keyFilter: String?,
        cachedOnly: Boolean?,
        cachedKeys: Set<String>,
    ): Boolean {
        if (cachedOnly != null) {
            val isCached = entry.isStatefulAcPreset || entry.uniqueKey in cachedKeys
            if (isCached != cachedOnly) return false
        }
        if (rawOnly) {
            if (entry.isStatefulAcPreset || entry.commandGroups.isNotEmpty() || !entry.hasRawSignatures) {
                return false
            }
        }
        if (protoFilter != null || addrHex != null) {
            if (entry.isStatefulAcPreset) return false
            var matchedPa = false
            val fps = entry.fingerprints
            for (i in fps.indices) {
                val fp = fps[i]
                val colon = fp.indexOf(':')
                if (colon <= 0 || colon >= fp.lastIndex) continue
                val protoOk = protoFilter == null || equalsAsciiUpperSlice(fp, 0, colon, protoFilter)
                val addrOk = addrHex == null || equalsAsciiUpperNoSpaces(fp, colon + 1, fp.length, addrHex)
                if (protoOk && addrOk) {
                    matchedPa = true
                    break
                }
            }
            if (!matchedPa) return false
        }
        if (!keyFilter.isNullOrEmpty()) {
            var foundKey = false
            val btns = entry.buttons
            for (i in btns.indices) {
                if (containsNormalizedKey(btns[i], keyFilter)) {
                    foundKey = true
                    break
                }
            }
            if (!foundKey) return false
        }
        return true
    }

    fun scoreEntry(entry: IrdbRemoteEntry, tokens: List<String>): Int {
        var total = 0
        val n = tokens.size
        if (n == 1) {
            val tok = tokens[0]
            var s = scoreSingleToken(entry, tok)
            if (s == 0) {
                val aliases = searchAliases[tok]
                if (aliases != null) {
                    var bestAlt = 0
                    for (j in aliases.indices) {
                        val altScore = scoreSingleToken(entry, aliases[j])
                        if (altScore > bestAlt) bestAlt = altScore
                    }
                    if (bestAlt > 0) {
                        s = (bestAlt * 0.85).toInt().coerceAtLeast(1)
                    }
                }
            }
            if (s == 0) return 0
            total = s
        } else {
            var deferredMask = 0
            for (i in 0 until n) {
                val tok = tokens[i]
                val s = scoreSingleToken(entry, tok)
                if (s > 0) {
                    total += s
                } else if (searchAliases[tok] != null) {
                    deferredMask = if (i < 32) deferredMask or (1 shl i) else -1
                } else {
                    return 0
                }
            }
            if (deferredMask != 0) {
                for (i in 0 until n) {
                    if (deferredMask != -1 && (deferredMask and (1 shl i)) == 0) continue
                    val tok = tokens[i]
                    if (deferredMask == -1 && scoreSingleToken(entry, tok) > 0) continue
                    val aliases = searchAliases[tok] ?: return 0
                    var bestAlt = 0
                    for (j in aliases.indices) {
                        val altScore = scoreSingleToken(entry, aliases[j])
                        if (altScore > bestAlt) bestAlt = altScore
                    }
                    if (bestAlt == 0) return 0
                    total += (bestAlt * 0.85).toInt().coerceAtLeast(1)
                }
            }
        }
        if (!entry.isConverted) total += 25
        if (entry.isStatefulAcPreset) total += 18
        return total
    }

    fun splitLowerTokens(query: String): List<String> {
        val len = query.length
        var i = 0
        while (i < len && query[i].isWhitespace()) i++
        if (i >= len) return emptyList()
        var single: String? = null
        var list: ArrayList<String>? = null
        while (i < len) {
            val start = i
            while (i < len && !query[i].isWhitespace()) i++
            val tok = IrdbRemoteEntry.asciiLowercase(query.substring(start, i))
            if (single == null && list == null) {
                single = tok
            } else if (list == null) {
                list = ArrayList<String>(4).apply {
                    add(single!!)
                    add(tok)
                }
            } else {
                list.add(tok)
            }
            while (i < len && query[i].isWhitespace()) i++
        }
        return list ?: if (single != null) listOf(single) else emptyList()
    }

    /**
     * Fast-path scorer for a single non-aliased token (already guaranteed not in [searchAliases]).
     */
    internal fun scorePlainSingleToken(entry: IrdbRemoteEntry, tok: String): Int {
        var s = scoreSingleToken(entry, tok)
        if (s == 0) return 0
        if (!entry.isConverted) s += 25
        if (entry.isStatefulAcPreset) s += 18
        return s
    }

    private fun scoreSingleToken(entry: IrdbRemoteEntry, tok: String): Int {
        val bl = entry.brandLower
        if (bl.startsWith(tok)) return 50
        val model = entry.model
        if (IrdbRemoteEntry.startsWithLowerAscii(model, tok)) return 45
        if (IrdbRemoteEntry.listContainsLowerAscii(entry.fingerprints, tok)) return 40
        if (bl.indexOf(tok, 1) >= 0) return 35
        if (IrdbRemoteEntry.containsLowerAsciiFrom(model, tok, 1)) return 30
        if (entry.sourceLower.contains(tok)) return 22
        if (entry.categoryLower.contains(tok)) return 20
        if (IrdbRemoteEntry.listContainsLowerAscii(entry.buttons, tok)) return 10
        return 0
    }

    private fun equalsAsciiUpperSlice(s: String, start: Int, end: Int, upperTarget: String): Boolean {
        if (end - start != upperTarget.length) return false
        for (i in 0 until upperTarget.length) {
            var c = s[start + i]
            if (c in 'a'..'z') c = (c.code - 32).toChar()
            if (c != upperTarget[i]) return false
        }
        return true
    }

    private fun equalsAsciiUpperNoSpaces(s: String, start: Int, end: Int, upperTarget: String): Boolean {
        val targetLen = upperTarget.length
        var tIdx = 0
        for (i in start until end) {
            var c = s[i]
            if (c == ' ') continue
            if (tIdx >= targetLen) return false
            if (c in 'a'..'z') c = (c.code - 32).toChar()
            if (c != upperTarget[tIdx]) return false
            tIdx++
        }
        return tIdx == targetLen
    }

    private fun parseStrictHexAddress(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith('-') || trimmed.endsWith('-')) return null
        val parts = trimmed.split(Regex("[\\s-]+"))
        if (parts.isEmpty()) return null
        var totalHexDigits = 0
        for (part in parts) {
            if (part.isEmpty()) return null
            val clean = if (part.startsWith("0x", ignoreCase = true)) part.substring(2) else part
            if (clean.isEmpty()) return null
            for (i in clean.indices) {
                val c = clean[i]
                if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
            }
            totalHexDigits += clean.length
        }
        if (totalHexDigits == 0 || totalHexDigits > 8) return null
        return IrRecoveryEngine.normalizeAddressHexStrict(trimmed)?.replace(" ", "")
    }

    private fun normalizeKeyChar(c: Char): Char = when {
        c in 'a'..'z' || c in '0'..'9' -> c
        c in 'A'..'Z' -> (c.code + 32).toChar()
        c == '+' -> '+'
        c == '-' || c == '−' -> '-'
        c.code >= 128 && c.isLetterOrDigit() -> c.lowercaseChar()
        else -> '\u0000'
    }

    private fun containsNormalizedKey(rawButton: String, normalizedNeedle: String): Boolean {
        val nLen = normalizedNeedle.length
        if (nLen == 0) return true
        val bLen = rawButton.length
        val firstChar = normalizedNeedle[0]
        for (i in 0 until bLen) {
            val lc = normalizeKeyChar(rawButton[i])
            if (lc == '\u0000' || lc != firstChar) continue
            var nIdx = 1
            var j = i + 1
            while (nIdx < nLen && j < bLen) {
                val lcj = normalizeKeyChar(rawButton[j++])
                if (lcj == '\u0000') continue
                if (lcj != normalizedNeedle[nIdx]) break
                nIdx++
            }
            if (nIdx == nLen) return true
        }
        return false
    }

    private fun normalizeKeySearch(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (i in raw.indices) {
            val nc = normalizeKeyChar(raw[i])
            if (nc != '\u0000') sb.append(nc)
        }
        return sb.toString()
    }

    private fun tokenizeQuotedQuery(query: String): List<String> {
        val out = ArrayList<String>(4)
        val cur = StringBuilder(24)
        var inQuote = false
        for (i in query.indices) {
            val c = query[i]
            when {
                c == '"' -> inQuote = !inQuote
                c.isWhitespace() && !inQuote -> {
                    if (cur.isNotEmpty()) {
                        out.add(cur.toString())
                        cur.setLength(0)
                    }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }
}
