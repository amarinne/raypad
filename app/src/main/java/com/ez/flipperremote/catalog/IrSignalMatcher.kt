package com.ez.flipperremote.catalog

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrSignal
import java.util.Collections
import java.util.Locale
import kotlin.math.min

/**
 * Multi-catalog IR signal matcher ("Shazam for IR Remotes").
 *
 * Matches 1 or more captured Flipper Zero IR signals (both parsed protocols and raw bursts)
 * across Mi Remote (flipperdevices/IRDB), Flipper-IRDB, SmartIR, and built-in Stateful AC families.
 */
object IrSignalMatcher {
    private val protoAliases = mapOf(
        "nec" to "NEC",
        "necext" to "NECEXT",
        "nec42" to "NEC42",
        "nec42ext" to "NEC42EXT",
        "samsung32" to "SAMSUNG32",
        "rc5" to "RC5",
        "rc5x" to "RC5X",
        "rc6" to "RC6",
        "sirc" to "SIRC",
        "sirc15" to "SIRC15",
        "sirc20" to "SIRC20",
        "kaseikyo" to "KASEIKYO",
        "pioneer" to "PIONEER",
        "rca" to "RCA",
    )

    private val acReferenceSignatures: List<Pair<AcProtocolFamily, List<RawWaveformSignature>>> by lazy {
        AcProtocolFamily.entries.map { family ->
            val samples = listOf(
                AcState(power = true),
                AcState(power = false),
            ).mapNotNull { st ->
                val burst = StatefulAcEncoder.encode(family, st)
                IrRawWaveformCodec.computeRawSignature(burst.patternUs)
            }
            family to samples
        }
    }

    fun analyzeSignal(signal: IrSignal): AnalyzedSignal {
        return when (signal) {
            is IrSignal.Parsed -> {
                val proto = canonProto(signal.protocol)
                val addr = IrRawWaveformCodec.normalizeHex4Bytes(signal.address)
                val cmd = IrRawWaveformCodec.compactCmdHex(signal.command)
                val key = if (proto.isNotEmpty() && addr.isNotEmpty() && cmd.isNotEmpty()) {
                    ParsedCommandKey(proto, addr, cmd)
                } else {
                    null
                }
                val summary = key?.let { "${it.protocol} · Addr ${it.addressHex.take(4)} · Cmd 0x${it.commandHex}" }
                    ?: signal.protocol
                AnalyzedSignal(signal = signal, parsedKey = key, rawSignature = null, summary = summary)
            }
            is IrSignal.Raw -> {
                val timings = IrRawWaveformCodec.parseTimings(signal.data)
                val demod = if (timings.size >= 12) IrRawWaveformCodec.demodulateRawToParsed(timings) else null
                val rawSig = if (timings.size >= 16) IrRawWaveformCodec.computeRawSignature(timings) else null
                val summary = when {
                    demod != null -> "RAW → ${demod.protocol} · Addr ${demod.addressHex.take(4)} · Cmd 0x${demod.commandHex}"
                    rawSig != null -> {
                        val encLabel = when (rawSig.enc) {
                            'B' -> "PWM"
                            'M' -> "Mark"
                            else -> "Space"
                        }
                        "RAW $encLabel · ${rawSig.bitCount}b · ${rawSig.bitsHex.take(8)}"
                    }
                    else -> "RAW · ${timings.size} pulses"
                }
                AnalyzedSignal(signal = signal, parsedKey = demod, rawSignature = rawSig, summary = summary)
            }
        }
    }

    fun match(
        capturedSignals: List<IrSignal>,
        entries: List<IrdbRemoteEntry>,
        sourceFilter: Int? = null,
        categoryFilter: String? = null,
        limit: Int = 60,
    ): MatchReport {
        if (capturedSignals.isEmpty() || limit <= 0) return MatchReport()
        val analyzed = capturedSignals.map(::analyzeSignal)
        val total = analyzed.size
        val kCap = min(limit, entries.size)
        val topIdx = IntArray(kCap)
        val topScore = IntArray(kCap)
        val topExact = IntArray(kCap)
        val topMatched = IntArray(kCap)
        val topPa = IntArray(kCap)
        val topRaw = IntArray(kCap)
        var topSize = 0
        val scratch = IntArray(5)

        val lookup = CatalogLookupIndex.forEntries(entries)
        var queryCmdBloom = 0L
        var allHaveBloomableCmd = true
        var anyHasRaw = false
        for (item in analyzed) {
            if (item.rawSignature != null) anyHasRaw = true
            val pk = item.parsedKey
            if (pk != null && pk.commandHex.length >= 2) {
                val b = ParsedCommandKey.parseHexByte(pk.commandHex, 0)
                if (b >= 0) queryCmdBloom = queryCmdBloom or (1L shl (b and 63)) else allHaveBloomableCmd = false
            } else {
                allHaveBloomableCmd = false
            }
        }
        val cmdBlooms = if (lookup != null && allHaveBloomableCmd && !anyHasRaw && queryCmdBloom != 0L) {
            lookup.cmdBloomMasks()
        } else {
            null
        }
        val allQueryCmdsDistinctMod64 = cmdBlooms != null && java.lang.Long.bitCount(queryCmdBloom) == total
        val fastParsedBatch = if (!anyHasRaw) buildFastParsedMatchBatch(analyzed) else null
        val exactHitsMaskScratch = if (fastParsedBatch != null) LongArray(4) else null
        val compatHitsMaskScratch = if (fastParsedBatch != null) LongArray(4) else null

        val rawEntryMasks = if (anyHasRaw && lookup != null) lookup.rawPrefilterMasks() else null
        val rawBitMasks = if (anyHasRaw) {
            LongArray(total) { i -> analyzed[i].rawSignature?.let { CatalogLookupIndex.queryRawBitMask(it.bitCount) } ?: 0L }
        } else {
            null
        }
        val rawHdrMasks = if (anyHasRaw) {
            LongArray(total) { i -> analyzed[i].rawSignature?.let { CatalogLookupIndex.queryRawHdrMask(it.hdrMark100) } ?: 0L }
        } else {
            null
        }

        fun considerEntry(entryIdx: Int) {
            val entry = entries[entryIdx]
            if (sourceFilter != null && entry.sourceId != sourceFilter) return
            if (!categoryFilter.isNullOrBlank() && entry.category != categoryFilter) return
            // Exact upper-bound pruning via 64-bit command Bloom mask when top-K is already full.
            if (cmdBlooms != null && topSize == kCap && topExact[kCap - 1] > 0) {
                val overlap = cmdBlooms[entryIdx] and queryCmdBloom
                if (overlap == 0L) return
                if (allQueryCmdsDistinctMod64 && java.lang.Long.bitCount(overlap) < topExact[kCap - 1]) return
            }
            val matchedOk = if (fastParsedBatch != null) {
                scoreRemoteFastParsed(entry, fastParsedBatch, exactHitsMaskScratch!!, compatHitsMaskScratch!!, scratch)
            } else {
                scoreRemoteInto(entry, entryIdx, analyzed, rawEntryMasks, rawBitMasks, rawHdrMasks, scratch)
            }
            if (!matchedOk) return
            val score = scratch[0]
            val exact = scratch[1]
            val matched = scratch[2]
            if (topSize == kCap) {
                val w = topSize - 1
                if (compareMatchCandidate(entry, exact, matched, score, entries[topIdx[w]], topExact[w], topMatched[w], topScore[w]) >= 0) {
                    return
                }
            }
            var lo = 0
            var hi = topSize
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (compareMatchCandidate(entry, exact, matched, score, entries[topIdx[mid]], topExact[mid], topMatched[mid], topScore[mid]) < 0) {
                    hi = mid
                } else {
                    lo = mid + 1
                }
            }
            if (lo < kCap) {
                val newSize = if (topSize < kCap) topSize + 1 else kCap
                if (lo < newSize - 1) {
                    val shift = newSize - 1 - lo
                    System.arraycopy(topIdx, lo, topIdx, lo + 1, shift)
                    System.arraycopy(topScore, lo, topScore, lo + 1, shift)
                    System.arraycopy(topExact, lo, topExact, lo + 1, shift)
                    System.arraycopy(topMatched, lo, topMatched, lo + 1, shift)
                    System.arraycopy(topPa, lo, topPa, lo + 1, shift)
                    System.arraycopy(topRaw, lo, topRaw, lo + 1, shift)
                }
                topIdx[lo] = entryIdx
                topScore[lo] = score
                topExact[lo] = exact
                topMatched[lo] = matched
                topPa[lo] = scratch[3]
                topRaw[lo] = scratch[4]
                topSize = newSize
            }
        }

        if (lookup != null) {
            val postingLists = ArrayList<IntArray>(analyzed.size * 3 + 3)
            var rawEncMask = 0
            var anyHasParsed = false
            for (item in analyzed) {
                item.parsedKey?.let { pk ->
                    anyHasParsed = true
                    val compatible = lookup.postingListsForCompatiblePa(pk)
                    for (c in compatible.indices) addUniqueRef(postingLists, compatible[c])
                }
                item.rawSignature?.let { raw ->
                    rawEncMask = rawEncMask or when (raw.enc) {
                        'B' -> 1
                        'S' -> 2
                        'M' -> 4
                        else -> 8
                    }
                }
            }
            if ((rawEncMask and 8) != 0) {
                addUniqueRef(postingLists, lookup.rawEntryIndices())
            } else {
                if ((rawEncMask and 1) != 0) addUniqueRef(postingLists, lookup.rawEntriesForEnc('B'))
                if ((rawEncMask and 2) != 0) addUniqueRef(postingLists, lookup.rawEntriesForEnc('S'))
                if ((rawEncMask and 4) != 0) addUniqueRef(postingLists, lookup.rawEntriesForEnc('M'))
            }
            if (postingLists.size == 1) {
                val arr = postingLists[0]
                if (!anyHasParsed && total == 1 && rawEntryMasks != null) {
                    val qb = rawBitMasks!![0]
                    val qh = rawHdrMasks!![0]
                    for (k in arr.indices) {
                        val idx = arr[k]
                        val em = rawEntryMasks[idx]
                        if ((em and qb) == 0L || (em and qh) == 0L) continue
                        considerEntry(idx)
                    }
                } else {
                    for (k in arr.indices) considerEntry(arr[k])
                }
            } else if (postingLists.size > 1) {
                val seen = BooleanArray(entries.size)
                for (p in postingLists.indices) {
                    val arr = postingLists[p]
                    for (k in arr.indices) {
                        val idx = arr[k]
                        if (seen[idx]) continue
                        seen[idx] = true
                        considerEntry(idx)
                    }
                }
            }
        } else {
            for (i in entries.indices) considerEntry(i)
        }

        return MatchReport(
            analyzedSignals = analyzed,
            matches = buildMatchResults(entries, topIdx, topScore, topExact, topMatched, topPa, topRaw, topSize, total),
            statefulAcMatches = matchStatefulAcFamilies(analyzed),
        )
    }

    private fun buildMatchResults(
        entries: List<IrdbRemoteEntry>,
        topIdx: IntArray,
        topScore: IntArray,
        topExact: IntArray,
        topMatched: IntArray,
        topPa: IntArray,
        topRaw: IntArray,
        topSize: Int,
        total: Int,
    ): List<SignalMatchResult> {
        val results = ArrayList<SignalMatchResult>(topSize)
        for (i in 0 until topSize) {
            val entry = entries[topIdx[i]]
            val exactHits = topExact[i]
            val paHits = topPa[i]
            val rawHits = topRaw[i]
            val reason = buildString {
                when {
                    exactHits > 0 && rawHits > 0 -> append("$exactHits/$total exact signal match")
                    exactHits > 0 -> append("$exactHits/$total exact button${if (exactHits == 1) "" else "s"}")
                    rawHits > 0 -> append("$rawHits/$total waveform match")
                    paHits > 0 -> append("Same protocol & address ($paHits/$total)")
                }
                if (entry.totalButtonCount > total) {
                    append(" · ${entry.totalButtonCount} total buttons")
                }
            }
            results.add(
                SignalMatchResult(
                    entry = entry,
                    score = topScore[i],
                    matchedCapturedCount = topMatched[i],
                    totalCapturedCount = total,
                    exactButtonHits = exactHits,
                    protocolAddressHits = paHits,
                    rawWaveformHits = rawHits,
                    reason = reason,
                )
            )
        }
        return results
    }

    private class FastParsedMatchBatch(
        val pa: String,
        val sampleKey: ParsedCommandKey,
        val cmdBytes: IntArray,
        val cmdMask: LongArray,
    )

    private fun buildFastParsedMatchBatch(analyzed: List<AnalyzedSignal>): FastParsedMatchBatch? {
        if (analyzed.isEmpty()) return null
        val firstPk = analyzed[0].parsedKey ?: return null
        val pa = firstPk.protocolAddress
        val cmdBytes = IntArray(analyzed.size)
        val mask = LongArray(4)
        for (i in analyzed.indices) {
            val pk = analyzed[i].parsedKey ?: return null
            if (pk.protocolAddress != pa || pk.commandHex.length != 2) return null
            val b = ParsedCommandKey.parseHexByte(pk.commandHex, 0)
            if (b < 0) return null
            cmdBytes[i] = b
            mask[b ushr 6] = mask[b ushr 6] or (1L shl (b and 63))
        }
        return FastParsedMatchBatch(pa, firstPk, cmdBytes, mask)
    }

    private fun scoreRemoteFastParsed(
        entry: IrdbRemoteEntry,
        batch: FastParsedMatchBatch,
        exactHitsMask: LongArray,
        compatHitsMask: LongArray,
        out: IntArray,
    ): Boolean {
        val groups = entry.commandGroups
        if (groups.isEmpty()) return false
        var hasExactPa = false
        var hasCompatPa = false
        for (g in groups.indices) {
            val grp = groups[g]
            if (grp.protocolAddress == batch.pa) {
                if (!hasExactPa) {
                    hasExactPa = true
                    exactHitsMask[0] = 0L
                    exactHitsMask[1] = 0L
                    exactHitsMask[2] = 0L
                    exactHitsMask[3] = 0L
                }
                grp.collectByteCommandHits(batch.cmdMask, exactHitsMask)
            } else if (isNecCompatible(batch.sampleKey, grp.protocolAddress)) {
                if (!hasCompatPa) {
                    hasCompatPa = true
                    compatHitsMask[0] = 0L
                    compatHitsMask[1] = 0L
                    compatHitsMask[2] = 0L
                    compatHitsMask[3] = 0L
                }
                grp.collectByteCommandHits(batch.cmdMask, compatHitsMask)
            }
        }
        if (!hasExactPa && !hasCompatPa) return false
        var score = 0
        var exactHits = 0
        var paHits = 0
        val cmds = batch.cmdBytes
        for (i in cmds.indices) {
            val b = cmds[i]
            val word = b ushr 6
            val bit = 1L shl (b and 63)
            when {
                hasExactPa && (exactHitsMask[word] and bit) != 0L -> {
                    score += 100
                    exactHits++
                }
                hasCompatPa && (compatHitsMask[word] and bit) != 0L -> {
                    score += 78
                    exactHits++
                }
                hasExactPa -> {
                    score += 28
                    paHits++
                }
                else -> {
                    score += 20
                    paHits++
                }
            }
        }
        val matchedCaptured = cmds.size
        score += matchedCaptured * 35
        if (!entry.isConverted) score += 12
        if (entry.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE) score += 6
        out[0] = score
        out[1] = exactHits
        out[2] = matchedCaptured
        out[3] = paHits
        out[4] = 0
        return true
    }

    private fun addUniqueRef(list: ArrayList<IntArray>, arr: IntArray) {
        if (arr.isEmpty()) return
        for (i in list.indices) {
            if (list[i] === arr) return
        }
        list.add(arr)
    }

    private fun compareMatchCandidate(
        eA: IrdbRemoteEntry,
        exactA: Int,
        matchedA: Int,
        scoreA: Int,
        eB: IrdbRemoteEntry,
        exactB: Int,
        matchedB: Int,
        scoreB: Int,
    ): Int {
        if (exactA != exactB) return exactB.compareTo(exactA)
        if (matchedA != matchedB) return matchedB.compareTo(matchedA)
        if (scoreA != scoreB) return scoreB.compareTo(scoreA)
        if (eA.isConverted != eB.isConverted) return if (eA.isConverted) 1 else -1
        if (eA.sourceId != eB.sourceId) return eA.sourceId.compareTo(eB.sourceId)
        return eB.totalButtonCount.compareTo(eA.totalButtonCount)
    }

    fun shortSignalCode(analyzed: AnalyzedSignal): String = when {
        analyzed.parsedKey != null -> "${analyzed.parsedKey.protocol} 0x${analyzed.parsedKey.commandHex}"
        analyzed.rawSignature != null -> analyzed.rawSignature.bitsHex.take(8)
        else -> analyzed.summary
    }

    fun matchByButtonSignals(
        queries: List<ButtonSignalQuery>,
        entries: List<IrdbRemoteEntry>,
        categoryFilter: String? = null,
        sourceFilter: Int? = null,
        roleFilter: ButtonRole? = null,
        excludeUniqueKey: String? = null,
        sourceSiblingSignals: List<IrSignal> = emptyList(),
        limit: Int = 80,
    ): SignalPivotReport {
        if (queries.isEmpty() || limit <= 0) return SignalPivotReport()
        val analyzedQueries = queries.map { analyzeSignal(it.signal) }
        val queryCodeLabels = analyzedQueries.map(::shortSignalCode)

        val analyzedSiblings = LinkedHashMap<String, AnalyzedSignal>()
        for (sig in sourceSiblingSignals) {
            val a = analyzeSignal(sig)
            val dedupKey = a.parsedKey?.let { "P:${it.protocolAddress}:${it.commandHex}" }
                ?: a.rawSignature?.let { "R:${it.enc}:${it.bitCount}:${it.bitsHex}" }
                ?: continue
            analyzedSiblings.putIfAbsent(dedupKey, a)
        }
        val siblingList = analyzedSiblings.values.toList()
        val fastSiblingBatch = buildFastSiblingBatch(siblingList)
        val hitMaskScratch = if (fastSiblingBatch != null) LongArray(4) else null

        // Build required 64-bit command Bloom mask for parsed-only queries
        var requiredCmdBloom = 0L
        var anyRawQuery = false
        for (item in analyzedQueries) {
            if (item.rawSignature != null) {
                anyRawQuery = true
                continue
            }
            val pk = item.parsedKey ?: continue
            if (pk.commandHex.length >= 2) {
                val b = ParsedCommandKey.parseHexByte(pk.commandHex, 0)
                if (b >= 0) requiredCmdBloom = requiredCmdBloom or (1L shl (b and 63))
            }
        }

        val allRawHits = ArrayList<SignalPivotMatch>(min(256, entries.size))
        val lookup = CatalogLookupIndex.forEntries(entries)
        val rawEntryMasks = if (anyRawQuery && lookup != null) lookup.rawPrefilterMasks() else null
        val rawBitMasks = if (anyRawQuery) {
            LongArray(analyzedQueries.size) { i ->
                analyzedQueries[i].rawSignature?.let { CatalogLookupIndex.queryRawBitMask(it.bitCount) } ?: 0L
            }
        } else {
            null
        }
        val rawHdrMasks = if (anyRawQuery) {
            LongArray(analyzedQueries.size) { i ->
                analyzedQueries[i].rawSignature?.let { CatalogLookupIndex.queryRawHdrMask(it.hdrMark100) } ?: 0L
            }
        } else {
            null
        }
        if (lookup != null) {
            val cmdBlooms = if (requiredCmdBloom != 0L) lookup.cmdBloomMasks() else null
            var bestLists: List<IntArray>? = null
            var bestTotalCount = Int.MAX_VALUE
            var impossible = false
            for (item in analyzedQueries) {
                val pk = item.parsedKey
                val raw = item.rawSignature
                if (pk == null && raw == null) {
                    impossible = true
                    break
                }
                val lists = ArrayList<IntArray>(4)
                if (pk != null) lists.addAll(lookup.postingListsForCompatiblePa(pk))
                if (raw != null) {
                    val rawArr = lookup.rawEntriesForEnc(raw.enc)
                    if (rawArr.isNotEmpty()) lists.add(rawArr)
                }
                var sum = 0
                for (a in lists) sum += a.size
                if (sum == 0) {
                    impossible = true
                    break
                }
                if (sum < bestTotalCount) {
                    bestTotalCount = sum
                    bestLists = lists
                }
            }
            if (!impossible && bestLists != null) {
                fun visitIdx(idx: Int) {
                    if (cmdBlooms != null && (cmdBlooms[idx] and requiredCmdBloom) != requiredCmdBloom) return
                    val entry = entries[idx]
                    if (excludeUniqueKey != null && entry.uniqueKey == excludeUniqueKey) return
                    if (sourceFilter != null && entry.sourceId != sourceFilter) return
                    scorePivotEntry(
                        entry, idx, queries, analyzedQueries, queryCodeLabels,
                        siblingList, fastSiblingBatch, hitMaskScratch,
                        rawEntryMasks, rawBitMasks, rawHdrMasks,
                    )?.let(allRawHits::add)
                }
                if (bestLists.size == 1) {
                    val arr = bestLists[0]
                    for (k in arr.indices) visitIdx(arr[k])
                } else {
                    val seen = BooleanArray(entries.size)
                    for (p in bestLists.indices) {
                        val arr = bestLists[p]
                        for (k in arr.indices) {
                            val idx = arr[k]
                            if (seen[idx]) continue
                            seen[idx] = true
                            visitIdx(idx)
                        }
                    }
                }
            }
        } else {
            for (i in entries.indices) {
                val entry = entries[i]
                if (excludeUniqueKey != null && entry.uniqueKey == excludeUniqueKey) continue
                if (sourceFilter != null && entry.sourceId != sourceFilter) continue
                scorePivotEntry(
                    entry, i, queries, analyzedQueries, queryCodeLabels,
                    siblingList, fastSiblingBatch, hitMaskScratch,
                    null, rawBitMasks, rawHdrMasks,
                )?.let(allRawHits::add)
            }
        }

        val dedupedAll = deduplicatePivotMatches(allRawHits)
        val catCountMap = HashMap<String, IntArray>(16)
        for (i in dedupedAll.indices) {
            val c = dedupedAll[i].entry.category
            val box = catCountMap[c]
            if (box == null) catCountMap[c] = intArrayOf(1) else box[0]++
        }
        val categoryCounts = ArrayList<Pair<String, Int>>(catCountMap.size)
        for ((k, v) in catCountMap) categoryCounts.add(k to v[0])
        categoryCounts.sortWith(
            Comparator { a, b ->
                val vc = b.second - a.second
                if (vc != 0) vc else a.first.compareTo(b.first)
            }
        )

        val inCategory: ArrayList<SignalPivotMatch>
        if (categoryFilter.isNullOrBlank()) {
            inCategory = dedupedAll
        } else {
            inCategory = ArrayList(dedupedAll.size)
            for (i in dedupedAll.indices) {
                val m = dedupedAll[i]
                if (m.entry.category == categoryFilter) inCategory.add(m)
            }
        }

        val roleCountArr = IntArray(ButtonRole.entries.size)
        for (i in inCategory.indices) roleCountArr[inCategory[i].primaryRole.ordinal]++
        val roleCounts = ArrayList<Pair<ButtonRole, Int>>(8)
        for (role in ButtonRole.entries) {
            if (role == ButtonRole.OTHER) continue
            val c = roleCountArr[role.ordinal]
            if (c > 0) roleCounts.add(role to c)
        }
        roleCounts.sortWith(
            Comparator { a, b ->
                val vc = b.second - a.second
                if (vc != 0) vc else a.first.ordinal - b.first.ordinal
            }
        )

        val filtered = if (roleFilter != null) {
            val list = ArrayList<SignalPivotMatch>(inCategory.size)
            for (i in inCategory.indices) {
                val m = inCategory[i]
                if (m.primaryRole == roleFilter) list.add(m)
            }
            list
        } else {
            inCategory
        }
        filtered.sortWith(PIVOT_MATCH_COMPARATOR)

        return SignalPivotReport(
            analyzedQueries = analyzedQueries,
            matches = if (filtered.size <= limit) filtered else filtered.subList(0, limit),
            categoryCounts = categoryCounts,
            roleCounts = roleCounts,
            totalCategoryMatches = inCategory.size,
        )
    }

    fun findMatchingSignalNames(
        querySignals: List<IrSignal>,
        candidateSignals: List<IrSignal>,
    ): Map<String, List<String>> {
        if (querySignals.isEmpty() || candidateSignals.isEmpty()) return emptyMap()
        val analyzedQueries = querySignals.map(::analyzeSignal)
        val analyzedCandidates = candidateSignals.map(::analyzeSignal)
        val out = LinkedHashMap<String, List<String>>()

        for (q in analyzedQueries) {
            val matched = ArrayList<String>(2)
            for (c in analyzedCandidates) {
                if (signalsMatchExact(q, c) && c.signal.name !in matched) {
                    matched.add(c.signal.name)
                }
            }
            if (matched.isNotEmpty()) out[q.signal.name] = matched
        }
        return out
    }

    private fun signalsMatchExact(a: AnalyzedSignal, b: AnalyzedSignal): Boolean {
        val pkA = a.parsedKey
        val pkB = b.parsedKey
        if (pkA != null && pkB != null) {
            if (pkA.protocolAddress == pkB.protocolAddress) {
                if (pkA.commandHex == pkB.commandHex) return true
                if (pkA.isNecFamily && necCommandsMatch(pkA, pkB)) return true
            } else if (isNecCompatible(pkA, pkB.protocolAddress) && necCommandsMatch(pkA, pkB)) {
                return true
            }
        }
        val rA = a.rawSignature
        val rB = b.rawSignature
        if (rA != null && rB != null) {
            return IrRawWaveformCodec.compareRawSignatures(rA, rB, allowHeaderPrefixMatch = false) >= 84
        }
        return false
    }

    private fun necCommandsMatch(pkA: ParsedCommandKey, pkB: ParsedCommandKey): Boolean {
        if (pkA.commandHex == pkB.commandHex) return true
        val altA = pkA.necAlternateCommandHex
        return altA != null && altA == pkB.commandHex
    }

    private class FastSiblingBatch(
        val pa: String,
        val sampleKey: ParsedCommandKey,
        val cmdMask: LongArray,
    )

    private fun buildFastSiblingBatch(siblings: List<AnalyzedSignal>): FastSiblingBatch? {
        if (siblings.size < 2) return null
        val firstPk = siblings[0].parsedKey ?: return null
        if (siblings[0].rawSignature != null) return null
        val pa = firstPk.protocolAddress
        val mask = LongArray(4)
        for (i in siblings.indices) {
            val s = siblings[i]
            val pk = s.parsedKey ?: return null
            if (s.rawSignature != null || pk.protocolAddress != pa || pk.commandHex.length != 2) return null
            val b = ParsedCommandKey.parseHexByte(pk.commandHex, 0)
            if (b < 0) return null
            mask[b ushr 6] = mask[b ushr 6] or (1L shl (b and 63))
        }
        return FastSiblingBatch(pa, firstPk, mask)
    }

    private val PIVOT_MATCH_COMPARATOR = Comparator<SignalPivotMatch> { a, b ->
        if (a.score != b.score) return@Comparator b.score - a.score
        if (a.siblingOverlapCount != b.siblingOverlapCount) return@Comparator b.siblingOverlapCount - a.siblingOverlapCount
        if (a.entry.isConverted != b.entry.isConverted) return@Comparator if (a.entry.isConverted) 1 else -1
        if (a.entry.sourceId != b.entry.sourceId) return@Comparator a.entry.sourceId - b.entry.sourceId
        val br = a.entry.brandLower.compareTo(b.entry.brandLower)
        if (br != 0) br else a.entry.modelLower.compareTo(b.entry.modelLower)
    }

    private fun scorePivotEntry(
        entry: IrdbRemoteEntry,
        entryIdx: Int,
        queries: List<ButtonSignalQuery>,
        analyzedQueries: List<AnalyzedSignal>,
        queryCodeLabels: List<String>,
        siblings: List<AnalyzedSignal>,
        fastSiblings: FastSiblingBatch?,
        hitMaskScratch: LongArray?,
        rawEntryMasks: LongArray?,
        rawBitMasks: LongArray?,
        rawHdrMasks: LongArray?,
    ): SignalPivotMatch? {
        var parsedRaws: Array<RawWaveformSignature>? = null
        var hasSeparateOffCached: Boolean? = null
        var singleMapping: MatchedButtonMapping? = null
        var mappings: ArrayList<MatchedButtonMapping>? = null
        var totalScore = 0
        val qSize = queries.size

        for (i in 0 until qSize) {
            val query = queries[i]
            val item = analyzedQueries[i]
            var bestScore = 0
            var bestNames: List<String> = emptyList()

            val pk = item.parsedKey
            if (pk != null && entry.commandGroups.isNotEmpty()) {
                val groups = entry.commandGroups
                val altCmd = pk.necAlternateCommandHex
                for (g in groups.indices) {
                    val grp = groups[g]
                    if (grp.protocolAddress == pk.protocolAddress) {
                        val btns = grp.findButtonsIfContainsCommand(pk.commandHex, altCmd)
                        if (btns != null && 100 > bestScore) {
                            bestScore = 100
                            bestNames = btns
                        }
                    } else if (isNecCompatible(pk, grp.protocolAddress)) {
                        val btns = grp.findButtonsIfContainsCommand(pk.commandHex, altCmd)
                        if (btns != null && 82 > bestScore) {
                            bestScore = 82
                            bestNames = btns
                        }
                    }
                }
            }

            val capRaw = item.rawSignature
            if (capRaw != null && bestScore < 95 && entry.hasRawSignatures) {
                val canMatchRaw = if (rawEntryMasks != null) {
                    val em = rawEntryMasks[entryIdx]
                    (em and rawBitMasks!![i]) != 0L && (em and rawHdrMasks!![i]) != 0L
                } else {
                    true
                }
                if (canMatchRaw) {
                    val raws = parsedRaws ?: entry.parsedRawSignatures.also { parsedRaws = it }
                    for (r in raws.indices) {
                        val rawScore = IrRawWaveformCodec.compareRawSignatures(capRaw, raws[r], allowHeaderPrefixMatch = false)
                        if (rawScore >= 84 && rawScore > bestScore) {
                            bestScore = rawScore
                            bestNames = entry.rawSignatureButtonsAt(r)
                        }
                    }
                }
            }

            if (bestScore < 82) return null

            val role = ButtonRole.classifyNamesLazy(bestNames) {
                hasSeparateOffCached
                    ?: entry.buttons.any { ButtonRole.classify(it) == ButtonRole.OFF }.also { hasSeparateOffCached = it }
            }
            totalScore += bestScore
            val expected = query.expectedRole
            if (expected != null) {
                totalScore += when {
                    role == expected -> 140
                    ButtonRole.isCompatible(expected, role) -> 75
                    else -> 0
                }
            }
            val mapping = MatchedButtonMapping(
                sourceButtonName = query.sourceButtonName,
                signalCodeLabel = queryCodeLabels[i],
                candidateButtonNames = bestNames,
                candidateRole = role,
                matchScore = bestScore,
            )
            if (qSize == 1) {
                singleMapping = mapping
            } else {
                val list = mappings ?: ArrayList<MatchedButtonMapping>(qSize).also { mappings = it }
                list.add(mapping)
            }
        }

        var siblingHits = 0
        if (fastSiblings != null && hitMaskScratch != null && entry.commandGroups.isNotEmpty()) {
            hitMaskScratch[0] = 0L
            hitMaskScratch[1] = 0L
            hitMaskScratch[2] = 0L
            hitMaskScratch[3] = 0L
            var anyGrp = false
            val groups = entry.commandGroups
            for (g in groups.indices) {
                val grp = groups[g]
                if (grp.protocolAddress == fastSiblings.pa || isNecCompatible(fastSiblings.sampleKey, grp.protocolAddress)) {
                    grp.collectByteCommandHits(fastSiblings.cmdMask, hitMaskScratch)
                    anyGrp = true
                }
            }
            if (anyGrp) {
                siblingHits = java.lang.Long.bitCount(hitMaskScratch[0]) +
                    java.lang.Long.bitCount(hitMaskScratch[1]) +
                    java.lang.Long.bitCount(hitMaskScratch[2]) +
                    java.lang.Long.bitCount(hitMaskScratch[3])
            }
        } else if (siblings.isNotEmpty()) {
            for (sib in siblings) {
                if (entryContainsExactSignal(entry, sib, parsedRaws)) siblingHits++
            }
        }
        totalScore += siblingHits * 10
        if (!entry.isConverted) totalScore += 14
        if (entry.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE) totalScore += 4

        val matchedList = when {
            singleMapping != null -> Collections.singletonList(singleMapping)
            mappings != null -> mappings
            else -> emptyList()
        }
        return SignalPivotMatch(
            entry = entry,
            score = totalScore,
            matchedButtons = matchedList,
            siblingOverlapCount = siblingHits,
            totalSiblingCount = siblings.size,
        )
    }

    private fun entryContainsExactSignal(
        entry: IrdbRemoteEntry,
        item: AnalyzedSignal,
        cachedRaws: Array<RawWaveformSignature>?,
    ): Boolean {
        val pk = item.parsedKey
        if (pk != null && entry.commandGroups.isNotEmpty()) {
            val altCmd = pk.necAlternateCommandHex
            for (grp in entry.commandGroups) {
                if (grp.protocolAddress == pk.protocolAddress && grp.containsCommand(pk.commandHex, altCmd)) return true
                if (isNecCompatible(pk, grp.protocolAddress) && grp.containsCommand(pk.commandHex, altCmd)) return true
            }
        }
        val capRaw = item.rawSignature
        if (capRaw != null && entry.hasRawSignatures) {
            val raws = cachedRaws ?: entry.parsedRawSignatures
            for (r in raws.indices) {
                if (IrRawWaveformCodec.compareRawSignatures(capRaw, raws[r], allowHeaderPrefixMatch = false) >= 84) return true
            }
        }
        return false
    }

    private fun deduplicatePivotMatches(matches: ArrayList<SignalPivotMatch>): ArrayList<SignalPivotMatch> {
        if (matches.size <= 1) return matches
        val byKey = LinkedHashMap<String, SignalPivotMatch>(matches.size * 2)
        val keyBuf = StringBuilder(64)
        for (i in matches.indices) {
            val m = matches[i]
            val e = m.entry
            keyBuf.setLength(0)
            keyBuf.append(e.category).append('|').append(e.brandLower).append('|')
            appendNormalizedModel(keyBuf, e.brandLower, e.modelLower)
            keyBuf.append('|').append(m.primaryRole.name)
            val key = keyBuf.toString()
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = m
            } else {
                val preferNew = m.score > existing.score ||
                    (m.score == existing.score && m.entry.sourceId < existing.entry.sourceId)
                val winner = if (preferNew) m else existing
                val loser = if (preferNew) existing else m
                val alts = (winner.alternateSources + loser.entry.sourceName + loser.alternateSources)
                    .filter { it != winner.entry.sourceName }
                    .distinct()
                byKey[key] = winner.copy(alternateSources = alts)
            }
        }
        return ArrayList(byKey.values)
    }

    private fun appendNormalizedModel(sb: StringBuilder, brandLower: String, modelLower: String) {
        val start = if (brandLower.isNotEmpty() && modelLower.startsWith(brandLower)) brandLower.length else 0
        val before = sb.length
        appendAlnum(sb, modelLower, start)
        if (sb.length == before && start > 0) {
            appendAlnum(sb, modelLower, 0)
        }
    }

    private fun appendAlnum(sb: StringBuilder, s: String, start: Int) {
        val len = s.length
        for (i in start until len) {
            val c = s[i]
            if (c in 'a'..'z' || c in '0'..'9' || (c.code >= 128 && c.isLetterOrDigit())) {
                sb.append(c)
            }
        }
    }

    private fun scoreRemoteInto(
        entry: IrdbRemoteEntry,
        entryIdx: Int,
        analyzed: List<AnalyzedSignal>,
        rawEntryMasks: LongArray?,
        rawBitMasks: LongArray?,
        rawHdrMasks: LongArray?,
        out: IntArray,
    ): Boolean {
        var score = 0
        var exactHits = 0
        var paHits = 0
        var rawHits = 0
        var matchedCaptured = 0

        var parsedRawSigs: Array<RawWaveformSignature>? = null

        for (i in analyzed.indices) {
            val item = analyzed[i]
            var bestForThisSignal = 0
            var wasExact = false
            var wasPa = false
            var wasRaw = false

            val pk = item.parsedKey
            if (pk != null && entry.commandGroups.isNotEmpty()) {
                val groups = entry.commandGroups
                val altCmd = pk.necAlternateCommandHex
                for (g in groups.indices) {
                    val grp = groups[g]
                    if (grp.protocolAddress == pk.protocolAddress) {
                        if (grp.containsCommand(pk.commandHex, altCmd)) {
                            if (100 > bestForThisSignal) bestForThisSignal = 100
                            wasExact = true
                        } else {
                            if (28 > bestForThisSignal) bestForThisSignal = 28
                            wasPa = true
                        }
                    } else if (isNecCompatible(pk, grp.protocolAddress)) {
                        if (grp.containsCommand(pk.commandHex, altCmd)) {
                            if (78 > bestForThisSignal) bestForThisSignal = 78
                            wasExact = true
                        } else {
                            if (20 > bestForThisSignal) bestForThisSignal = 20
                            wasPa = true
                        }
                    }
                }
            }

            val capRaw = item.rawSignature
            if (capRaw != null && bestForThisSignal < 95 && entry.hasRawSignatures) {
                val canMatchRaw = if (rawEntryMasks != null) {
                    val em = rawEntryMasks[entryIdx]
                    (em and rawBitMasks!![i]) != 0L && (em and rawHdrMasks!![i]) != 0L
                } else {
                    true
                }
                if (canMatchRaw) {
                    val entryRaws = parsedRawSigs ?: entry.parsedRawSignatures.also {
                        parsedRawSigs = it
                    }
                    for (r in entryRaws.indices) {
                        val rawScore = IrRawWaveformCodec.compareRawSignatures(capRaw, entryRaws[r])
                        if (rawScore > bestForThisSignal) {
                            bestForThisSignal = rawScore
                            wasRaw = true
                            if (rawScore >= 90) wasExact = true
                        }
                    }
                }
            }

            if (bestForThisSignal > 0) {
                matchedCaptured++
                score += bestForThisSignal
                if (wasExact) exactHits++
                if (wasPa && !wasExact) paHits++
                if (wasRaw) rawHits++
            }
        }

        if (score == 0) return false

        score += matchedCaptured * 35
        if (!entry.isConverted) score += 12
        if (entry.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE) score += 6

        out[0] = score
        out[1] = exactHits
        out[2] = matchedCaptured
        out[3] = paHits
        out[4] = rawHits
        return true
    }

    private fun matchStatefulAcFamilies(analyzed: List<AnalyzedSignal>): List<StatefulAcFamilyMatch> {
        val rawSignals = analyzed.mapNotNull { it.rawSignature }
        if (rawSignals.isEmpty()) return emptyList()
        val matches = mutableListOf<StatefulAcFamilyMatch>()
        for ((family, refs) in acReferenceSignatures) {
            var bestScore = 0
            for (cap in rawSignals) {
                for (ref in refs) {
                    val s = IrRawWaveformCodec.compareRawSignatures(cap, ref, allowHeaderPrefixMatch = true)
                    if (s > bestScore) bestScore = s
                }
            }
            if (bestScore >= 55) {
                val conf = bestScore.coerceIn(55, 99)
                val why = if (conf >= 85) {
                    "Exact timing & header match (${family.brands})"
                } else {
                    "Matching AC frame & header timings (${family.brands})"
                }
                matches.add(StatefulAcFamilyMatch(family = family, confidencePercent = conf, reason = why))
            }
        }
        return matches.sortedByDescending { it.confidencePercent }.take(3)
    }

    internal fun compareRawSignatures(
        a: RawWaveformSignature,
        b: RawWaveformSignature,
        allowHeaderPrefixMatch: Boolean = true,
    ): Int = IrRawWaveformCodec.compareRawSignatures(a, b, allowHeaderPrefixMatch)

    internal fun hexBitSimilarity(hexA: String, hexB: String, bitCount: Int): Float =
        IrRawWaveformCodec.hexBitSimilarity(hexA, hexB, bitCount)

    internal fun demodulateRawToParsed(timings: IntArray): ParsedCommandKey? =
        IrRawWaveformCodec.demodulateRawToParsed(timings)

    internal fun computeRawSignature(timings: IntArray): RawWaveformSignature? =
        IrRawWaveformCodec.computeRawSignature(timings)

    internal fun isNecCompatible(pk: ParsedCommandKey, paB: String): Boolean {
        if (!pk.isNecFamily || pk.necAddrByte0Value < 0) return false
        val isNecB = paB.startsWith("NEC:")
        val isNecExtB = !isNecB && paB.startsWith("NECEXT:")
        if (!isNecB && !isNecExtB) return false
        val isNecA = pk.protocol == "NEC"
        if (isNecA && isNecB) return false
        val sep = if (isNecB) 3 else 6
        if (paB.length < sep + 5) return false
        val b0B = ParsedCommandKey.parseHexByte(paB, sep + 1)
        if (b0B != pk.necAddrByte0Value) return false
        val inv = b0B xor 0xFF
        if (!isNecA && isNecExtB) {
            val b1A = pk.necAddrByte1Value
            val b1B = ParsedCommandKey.parseHexByte(paB, sep + 3)
            if (b1A < 0 || b1B < 0 || b1A == b1B) return false
            return (b1A == 0 && b1B == inv) || (b1B == 0 && b1A == inv)
        }
        val extByte1 = if (isNecA) ParsedCommandKey.parseHexByte(paB, sep + 3) else pk.necAddrByte1Value
        return extByte1 == 0 || extByte1 == inv
    }

    internal fun isNecCompatible(paA: String, paB: String): Boolean {
        val isNecA = paA.startsWith("NEC:")
        val isNecExtA = !isNecA && paA.startsWith("NECEXT:")
        if (!isNecA && !isNecExtA) return false
        val isNecB = paB.startsWith("NEC:")
        val isNecExtB = !isNecB && paB.startsWith("NECEXT:")
        if (!isNecB && !isNecExtB) return false
        if (isNecA && isNecB) return false
        val sepA = if (isNecA) 3 else 6
        val sepB = if (isNecB) 3 else 6
        if (paA.length < sepA + 5 || paB.length < sepB + 5) return false
        val b0A = ParsedCommandKey.parseHexByte(paA, sepA + 1)
        val b0B = ParsedCommandKey.parseHexByte(paB, sepB + 1)
        if (b0A < 0 || b0A != b0B) return false
        val inv = b0A xor 0xFF
        if (isNecExtA && isNecExtB) {
            val b1A = ParsedCommandKey.parseHexByte(paA, sepA + 3)
            val b1B = ParsedCommandKey.parseHexByte(paB, sepB + 3)
            if (b1A < 0 || b1B < 0 || b1A == b1B) return false
            return (b1A == 0 && b1B == inv) || (b1B == 0 && b1A == inv)
        }
        val extByte1 = if (isNecA) {
            ParsedCommandKey.parseHexByte(paB, sepB + 3)
        } else {
            ParsedCommandKey.parseHexByte(paA, sepA + 3)
        }
        return extByte1 == 0 || extByte1 == inv
    }

    private fun canonProto(raw: String): String =
        protoAliases[raw.trim().lowercase(Locale.ROOT)] ?: raw.trim().uppercase(Locale.ROOT)
}
