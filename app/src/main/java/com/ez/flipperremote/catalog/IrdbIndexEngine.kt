package com.ez.flipperremote.catalog

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.model.DeviceCategory
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Locale

object IrdbIndexEngine {
    const val PINNED_IRDB_REVISION = "d126fb1b6f1e114c52b4a8c19839ea65e3a9c24d"
    const val DEFAULT_SEARCH_LIMIT = 120
    const val DEFAULT_SIBLING_LIMIT = 60
    private const val CONVERTED_PREFIX = "Converted ("

    val STATEFUL_AC_SOURCE = CatalogSource(
        id = IrdbRemoteEntry.SOURCE_STATEFUL_AC,
        name = "Stateful AC",
        repo = "builtin/stateful-ac",
        rev = "local",
    )

    val DEFAULT_SOURCES: List<CatalogSource> = listOf(
        CatalogSource(
            id = IrdbRemoteEntry.SOURCE_MI_REMOTE,
            name = "Mi Remote",
            repo = "flipperdevices/IRDB",
            rev = "f7b15366521cc81ba11b341538f0097bddbb748b",
        ),
        CatalogSource(
            id = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
            name = "Flipper-IRDB",
            repo = "Lucaslhm/Flipper-IRDB",
            rev = PINNED_IRDB_REVISION,
        ),
        CatalogSource(
            id = IrdbRemoteEntry.SOURCE_SMART_IR,
            name = "SmartIR",
            repo = "smartHomeHub/SmartIR",
            rev = "3dca407e3c475b57c02c08b97ae521a4ef0bbf43",
        ),
    )

    val AUDIO_CATEGORY_GROUP: Set<String> = setOf(
        "Audio and Video Receivers",
        "SoundBars",
        "Speakers",
    )

    val SUPPORTED_PROTOCOLS: List<String> = listOf(
        "NEC", "NECEXT", "SAMSUNG32", "RC5", "RC5X", "RC6",
        "SIRC", "SIRC15", "SIRC20", "KASEIKYO", "PIONEER", "RCA",
    )

    private val EMPTY_INT_ARRAY = IntArray(0)

    private class SearchScratch {
        val singleSlice = CatalogTrigramIndex.ShortSliceResult()

        var matchIdx = IntArray(512)
        var matchScores = IntArray(512)
        var matchCount = 0
        var excludedConverted = 0

        // O(1) dense mirror-group dedup arrays
        var mgStamp = IntArray(0)
        var mgToLocal = IntArray(0)
        var mgCurStamp = 0

        // Fallback 128-bit open-addressed table for unindexed lists (< 64 entries) or tiny cold queries
        var tableLo = LongArray(1024)
        var tableHi = LongArray(1024)
        var tableGroup = IntArray(1024)
        var tableStamp = IntArray(1024)
        var stamp = 0

        var groupHead = IntArray(512)
        var groupBest = IntArray(512)
        var groupSize = IntArray(512)
        var nextInGroup = IntArray(512)

        fun resetMatches() {
            matchCount = 0
            excludedConverted = 0
        }

        fun addMatch(entryIdx: Int, score: Int, hasFreeTokens: Boolean) {
            val c = matchCount
            if (c == matchIdx.size) {
                val next = c shl 1
                matchIdx = matchIdx.copyOf(next)
                matchScores = matchScores.copyOf(next)
            }
            matchIdx[c] = entryIdx
            if (hasFreeTokens) matchScores[c] = score
            matchCount = c + 1
        }

        fun prepareMirrorGroupDedup(groupCount: Int, matchCount: Int): Int {
            if (mgStamp.size < groupCount) {
                val next = nextPow2(groupCount)
                mgStamp = IntArray(next)
                mgToLocal = IntArray(next)
                mgCurStamp = 0
            }
            if (groupHead.size < matchCount) {
                val next = nextPow2(matchCount)
                groupHead = IntArray(next)
                groupBest = IntArray(next)
                groupSize = IntArray(next)
                nextInGroup = IntArray(next)
            }
            mgCurStamp++
            if (mgCurStamp == Int.MAX_VALUE) {
                Arrays.fill(mgStamp, 0)
                mgCurStamp = 1
            }
            return mgCurStamp
        }

        fun prepareDigestDedup(matchCount: Int): Int {
            val cap = nextPow2(matchCount * 2)
            if (tableLo.size < cap) {
                tableLo = LongArray(cap)
                tableHi = LongArray(cap)
                tableGroup = IntArray(cap)
                tableStamp = IntArray(cap)
                stamp = 0
            }
            if (groupHead.size < matchCount) {
                val next = nextPow2(matchCount)
                groupHead = IntArray(next)
                groupBest = IntArray(next)
                groupSize = IntArray(next)
                nextInGroup = IntArray(next)
            }
            stamp++
            if (stamp == Int.MAX_VALUE) {
                Arrays.fill(tableStamp, 0)
                stamp = 1
            }
            return cap - 1
        }

        fun maybeShrink() {
            singleSlice.postings = null
            if (matchIdx.size > MAX_RETAINED_MATCH_CAP) {
                matchIdx = IntArray(512)
                matchScores = IntArray(512)
            }
            if (mgStamp.size > MAX_RETAINED_MG_CAP) {
                mgStamp = IntArray(0)
                mgToLocal = IntArray(0)
                mgCurStamp = 0
            }
            if (tableLo.size > MAX_RETAINED_TABLE_CAP) {
                tableLo = LongArray(1024)
                tableHi = LongArray(1024)
                tableGroup = IntArray(1024)
                tableStamp = IntArray(1024)
                stamp = 0
            }
            if (groupHead.size > MAX_RETAINED_MATCH_CAP) {
                groupHead = IntArray(512)
                groupBest = IntArray(512)
                groupSize = IntArray(512)
                nextInGroup = IntArray(512)
            }
        }

        companion object {
            private const val MAX_RETAINED_MATCH_CAP = 16_384
            private const val MAX_RETAINED_MG_CAP = 16_384
            private const val MAX_RETAINED_TABLE_CAP = 16_384
        }
    }

    private val searchScratch = object : ThreadLocal<SearchScratch>() {
        override fun initialValue(): SearchScratch = SearchScratch()
    }

    internal fun resolveBrandTypoFix(trimmedLower: String): String? = IrdbQueryEngine.brandTypoFixes[trimmedLower]

    internal fun isTrigramIndexBuilt(entries: List<IrdbRemoteEntry>): Boolean =
        CatalogLookupIndex.forEntries(entries)?.hasTrigramIndex == true

    fun buildStatefulAcCatalogEntries(): List<IrdbRemoteEntry> {
        return AcProtocolFamily.entries.map { family ->
            val keywords = family.brands.split(',', '/', '&')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            IrdbRemoteEntry(
                path = "stateful_ac/${family.name}",
                category = "ACs",
                brand = family.displayName,
                model = family.brands,
                buttons = listOf("Power", "Off", "Cool", "Dry", "Fan", "Heat", "Auto", "Swing") + keywords,
                isAc = true,
                sourceId = IrdbRemoteEntry.SOURCE_STATEFUL_AC,
                sourceName = STATEFUL_AC_SOURCE.name,
                totalButtonCount = (family.maxTempC - family.minTempC + 1) * 5,
                deviceCategory = DeviceCategory.AC,
            )
        }
    }

    fun resolveStatefulAcFamily(entry: IrdbRemoteEntry): AcProtocolFamily? {
        if (entry.sourceId != IrdbRemoteEntry.SOURCE_STATEFUL_AC) return null
        val name = entry.path.removePrefix("stateful_ac/").uppercase(Locale.ROOT)
        return AcProtocolFamily.entries.firstOrNull { it.name == name }
    }

    fun parseIndexJson(rawJson: String): List<IrdbRemoteEntry> = parseCatalogIndex(rawJson).entries

    fun parseCatalogIndex(rawJson: String): ParsedCatalogIndex {
        val bytes = rawJson.toByteArray(StandardCharsets.UTF_8)
        return IrdbCatalogParser(bytes, bytes.size).parse()
    }

    fun parseCatalogIndex(input: InputStream): ParsedCatalogIndex =
        IrdbCatalogParser(input).parse()

    internal class ByteBufferSlice(val data: ByteArray, val length: Int)

    internal fun readAllStreamBytes(input: InputStream): ByteBufferSlice {
        val avail = runCatching { input.available() }.getOrDefault(0)
        // Only trust available() as an exact pre-sizing hint when it is >= 64 bytes
        // (GZIPInputStream.available() returns 1 while not at EOF).
        if (avail >= 64) {
            val direct = ByteArray(avail)
            var off = 0
            while (off < avail) {
                val n = input.read(direct, off, avail - off)
                if (n < 0) return ByteBufferSlice(direct, off)
                off += n
            }
            val next = input.read()
            if (next < 0) return ByteBufferSlice(direct, off)
            return readRemainingChunked(input, direct, off, next)
        }
        val firstChunk = ByteArray(65_536)
        var off = 0
        while (off < firstChunk.size) {
            val n = input.read(firstChunk, off, firstChunk.size - off)
            if (n < 0) return ByteBufferSlice(firstChunk, off)
            off += n
        }
        val next = input.read()
        if (next < 0) return ByteBufferSlice(firstChunk, off)
        return readRemainingChunked(input, firstChunk, off, next)
    }

    private fun readRemainingChunked(
        input: InputStream,
        first: ByteArray,
        firstLen: Int,
        nextByte: Int,
    ): ByteBufferSlice {
        val chunks = ArrayList<ByteArray>(16)
        val chunkLens = IntArray(64)
        var chunkCount = 0
        chunks.add(first)
        chunkLens[chunkCount++] = firstLen
        var total = firstLen

        var chunkCap = maxOf(firstLen, 131_072).coerceAtMost(1_048_576)
        var cur = ByteArray(chunkCap)
        cur[0] = nextByte.toByte()
        var curOff = 1

        while (true) {
            val n = input.read(cur, curOff, cur.size - curOff)
            if (n < 0) {
                if (curOff > 0) {
                    chunks.add(cur)
                    if (chunkCount == chunkLens.size) {
                        val merged = ByteArray(total + curOff)
                        var dst = 0
                        for (i in 0 until chunkCount) {
                            val l = chunkLens[i]
                            System.arraycopy(chunks[i], 0, merged, dst, l)
                            dst += l
                        }
                        System.arraycopy(cur, 0, merged, dst, curOff)
                        return ByteBufferSlice(merged, total + curOff)
                    }
                    chunkLens[chunkCount++] = curOff
                    total += curOff
                }
                break
            }
            curOff += n
            if (curOff == cur.size) {
                chunks.add(cur)
                if (chunkCount == chunkLens.size) {
                    val consolidated = ByteArray(total + curOff)
                    var dst = 0
                    for (i in 0 until chunkCount) {
                        val l = chunkLens[i]
                        System.arraycopy(chunks[i], 0, consolidated, dst, l)
                        dst += l
                    }
                    System.arraycopy(cur, 0, consolidated, dst, curOff)
                    chunks.clear()
                    chunks.add(consolidated)
                    chunkLens[0] = total + curOff
                    chunkCount = 1
                    total += curOff
                } else {
                    chunkLens[chunkCount++] = curOff
                    total += curOff
                }
                if (chunkCap < 1_048_576) chunkCap = (chunkCap shl 1).coerceAtMost(1_048_576)
                cur = ByteArray(chunkCap)
                curOff = 0
            }
        }

        val combined = ByteArray(total)
        var dst = 0
        for (i in 0 until chunkCount) {
            val l = chunkLens[i]
            System.arraycopy(chunks[i], 0, combined, dst, l)
            dst += l
        }
        return ByteBufferSlice(combined, total)
    }

    internal fun resolveButtonIndicesSlice(
        source: String,
        start: Int,
        end: Int,
        buttons: List<String>,
    ): List<String> {
        if (start >= end || buttons.isEmpty()) return emptyList()
        var out: ArrayList<String>? = null
        var single: String? = null
        var pos = start
        while (pos < end) {
            var comma = pos
            while (comma < end && source[comma] != ',') comma++
            var idx = 0
            var digits = 0
            for (i in pos until comma) {
                val d = source[i] - '0'
                if (d in 0..9) {
                    idx = idx * 10 + d
                    digits++
                } else {
                    digits = -1
                    break
                }
            }
            if (digits > 0 && idx < buttons.size) {
                val name = buttons[idx]
                if (single == null && out == null) {
                    single = name
                } else if (out == null) {
                    if (name != single) {
                        out = ArrayList<String>(2).apply {
                            add(single!!)
                            add(name)
                        }
                    }
                } else if (name !in out) {
                    out.add(name)
                }
            }
            pos = comma + 1
        }
        return out ?: if (single != null) listOf(single) else emptyList()
    }

    fun summarizeCategories(
        entries: List<IrdbRemoteEntry>,
        dedupMirrors: Boolean = false,
        sourceId: Int? = null,
        isCached: (IrdbRemoteEntry) -> Boolean,
    ): List<IrdbCategorySummary> = IrdbCatalogAnalytics.summarizeCategories(entries, dedupMirrors, sourceId, isCached)

    fun parseCatalogQuery(rawQuery: String): ParsedCatalogQuery = IrdbQueryEngine.parseCatalogQuery(rawQuery)

    fun exactMirrorKey(entry: IrdbRemoteEntry): String? = IrdbMirrorDigest.exactMirrorKey(entry)

    internal fun ensureMirrorDigest(entry: IrdbRemoteEntry): Boolean = IrdbMirrorDigest.ensureMirrorDigest(entry)

    fun searchCatalog(
        entries: List<IrdbRemoteEntry>,
        query: String = "",
        category: String? = null,
        categoryGroup: Set<String>? = null,
        brandExact: String? = null,
        sourceId: Int? = null,
        protocolFilter: String? = null,
        rawOnly: Boolean = false,
        includeConverted: Boolean = false,
        cachedOnly: Boolean = false,
        dedupMirrors: Boolean = true,
        cachedUniqueKeys: Set<String> = emptySet(),
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): CatalogSearchResult {
        val parsed = IrdbQueryEngine.parseCatalogQuery(query)
        if (limit <= 0 || entries.isEmpty()) {
            return CatalogSearchResult(parsedQuery = parsed)
        }
        val effectiveSource = parsed.sourceIdFilter ?: sourceId
        val effectiveRawOnly = parsed.rawOnly || rawOnly
        val effectiveProto = if (effectiveRawOnly) {
            null
        } else {
            parsed.protocolFilter ?: protocolFilter?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
        }
        val effectiveCached = parsed.cachedOnly ?: if (cachedOnly) true else null
        val effectiveIncludeConverted = includeConverted || (category != null && category.startsWith(CONVERTED_PREFIX))
        val brandExactLower = brandExact?.let { IrdbRemoteEntry.asciiLowercase(it.trim()) }?.ifEmpty { null }
        val catFilter = category?.takeIf { it.isNotBlank() }
        val catGroup = categoryGroup?.takeIf { it.isNotEmpty() }
        val hasFreeTokens = parsed.freeTokens.isNotEmpty()

        val lookup = CatalogLookupIndex.forEntries(entries)
        val isUnfilteredEmpty = !hasFreeTokens && catFilter == null && catGroup == null &&
            brandExactLower == null && effectiveSource == null && effectiveProto == null &&
            !effectiveRawOnly && parsed.addressHex == null && parsed.keyFilter.isNullOrEmpty() &&
            effectiveCached == null

        if (isUnfilteredEmpty && lookup != null) {
            lookup.getCachedEmptySearch(effectiveIncludeConverted, dedupMirrors, limit)?.let { hit ->
                val slice = if (hit.items.size <= limit) hit.items else hit.items.subList(0, limit)
                return CatalogSearchResult(slice, hit.totalMatchedCount, hit.excludedConvertedCount, parsed)
            }
        }

        var candidateIndices: IntArray? = null
        var candidateGroupLists: ArrayList<IntArray>? = null
        var shortPostings: ShortArray? = null
        var shortOff = 0
        var shortLen = 0
        var checkProto = effectiveProto
        var checkAddr = parsed.addressHex
        var checkCat = catFilter
        var checkBrand = brandExactLower
        var checkSource = effectiveSource

        val scratch = searchScratch.get()!!
        if (lookup != null) {
            if (brandExactLower != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForBrandLower(brandExactLower))
                checkBrand = null
            }
            if (effectiveProto != null && parsed.addressHex != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForPa("$effectiveProto:${parsed.addressHex}"))
                checkProto = null
                checkAddr = null
            } else if (parsed.addressHex != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForAddr(parsed.addressHex))
                checkAddr = null
            } else if (effectiveProto != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForProto(effectiveProto))
                checkProto = null
            }
            if (catFilter != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForCategory(catFilter))
                checkCat = null
            }
            if (effectiveSource != null) {
                candidateIndices = intersectNullable(candidateIndices, lookup.entriesForSource(effectiveSource))
                checkSource = null
            }
            if (effectiveRawOnly) {
                candidateIndices = intersectNullable(candidateIndices, lookup.rawEntryIndices())
            }
            if (hasFreeTokens && (candidateIndices == null || candidateIndices.isNotEmpty())) {
                val trigram = lookup.trigramIndexForFreeText()
                if (trigram != null) {
                    if (candidateIndices == null && parsed.freeTokens.size == 1) {
                        val sLen = trigram.findSingleTokenSlice(
                            parsed.freeTokens[0],
                            IrdbQueryEngine.searchAliases::get,
                            scratch.singleSlice,
                        )
                        if (sLen == 0) {
                            return CatalogSearchResult(emptyList(), 0, 0, parsed)
                        } else if (sLen > 0) {
                            shortPostings = scratch.singleSlice.postings
                            shortOff = scratch.singleSlice.offset
                            shortLen = sLen
                        } else {
                            val narrowed = trigram.findCandidates(parsed.freeTokens, IrdbQueryEngine.searchAliases::get, null)
                            if (narrowed != null) candidateIndices = narrowed
                        }
                    } else {
                        val narrowed = trigram.findCandidates(parsed.freeTokens, IrdbQueryEngine.searchAliases::get, candidateIndices)
                        if (narrowed != null) candidateIndices = narrowed
                    }
                }
            }
            if (candidateIndices == null && shortPostings == null && catGroup != null) {
                val groupLists = ArrayList<IntArray>(catGroup.size)
                for (c in catGroup) {
                    val arr = lookup.entriesForCategory(c)
                    if (arr.isNotEmpty()) groupLists.add(arr)
                }
                candidateGroupLists = groupLists
            }
        }

        try {
            scratch.resetMatches()
            val checkCatGroup = if (candidateGroupLists != null) null else catGroup

            if (shortPostings != null) {
                val end = shortOff + shortLen
                if (checkCat == null && checkCatGroup == null && checkBrand == null && checkSource == null &&
                    checkProto == null && !effectiveRawOnly && checkAddr == null &&
                    parsed.keyFilter.isNullOrEmpty() && effectiveCached == null
                ) {
                    // Tight fast loop for plain single-token free-text queries (no structured filters)
                    val tok = parsed.freeTokens[0]
                    for (k in shortOff until end) {
                        val entryIdx = shortPostings[k].toInt()
                        val e = entries[entryIdx]
                        val s = IrdbQueryEngine.scorePlainSingleToken(e, tok)
                        if (s <= 0) continue
                        if (e.isConverted && !effectiveIncludeConverted) {
                            scratch.excludedConverted++
                            continue
                        }
                        scratch.addMatch(entryIdx, s, true)
                    }
                } else {
                    for (k in shortOff until end) {
                        collectCandidate(
                            entries, shortPostings[k].toInt(), scratch, checkCat, checkCatGroup, checkBrand, checkSource,
                            checkProto, effectiveRawOnly, checkAddr, parsed.keyFilter, effectiveCached, cachedUniqueKeys,
                            hasFreeTokens, parsed.freeTokens, effectiveIncludeConverted,
                        )
                    }
                }
            } else if (candidateIndices != null) {
                for (k in candidateIndices.indices) {
                    collectCandidate(
                        entries, candidateIndices[k], scratch, checkCat, checkCatGroup, checkBrand, checkSource,
                        checkProto, effectiveRawOnly, checkAddr, parsed.keyFilter, effectiveCached, cachedUniqueKeys,
                        hasFreeTokens, parsed.freeTokens, effectiveIncludeConverted,
                    )
                }
            } else if (candidateGroupLists != null) {
                for (l in candidateGroupLists.indices) {
                    val arr = candidateGroupLists[l]
                    for (k in arr.indices) {
                        collectCandidate(
                            entries, arr[k], scratch, checkCat, checkCatGroup, checkBrand, checkSource,
                            checkProto, effectiveRawOnly, checkAddr, parsed.keyFilter, effectiveCached, cachedUniqueKeys,
                            hasFreeTokens, parsed.freeTokens, effectiveIncludeConverted,
                        )
                    }
                }
            } else {
                val isPlainUnfilteredSingle = hasFreeTokens && parsed.freeTokens.size == 1 &&
                    checkCat == null && checkCatGroup == null && checkBrand == null && checkSource == null &&
                    checkProto == null && !effectiveRawOnly && checkAddr == null &&
                    parsed.keyFilter.isNullOrEmpty() && effectiveCached == null &&
                    IrdbQueryEngine.searchAliases[parsed.freeTokens[0]] == null
                if (isPlainUnfilteredSingle) {
                    val tok = parsed.freeTokens[0]
                    val n = entries.size
                    for (i in 0 until n) {
                        val e = entries[i]
                        val s = IrdbQueryEngine.scorePlainSingleToken(e, tok)
                        if (s <= 0) continue
                        if (e.isConverted && !effectiveIncludeConverted) {
                            scratch.excludedConverted++
                            continue
                        }
                        scratch.addMatch(i, s, true)
                    }
                } else if (!hasFreeTokens && checkCat == null && checkCatGroup == null && checkBrand == null &&
                    checkSource == null && checkProto == null && !effectiveRawOnly && checkAddr == null &&
                    parsed.keyFilter.isNullOrEmpty() && effectiveCached == null
                ) {
                    val n = entries.size
                    if (effectiveIncludeConverted) {
                        for (i in 0 until n) scratch.addMatch(i, 0, false)
                    } else {
                        for (i in 0 until n) {
                            if (entries[i].isConverted) {
                                scratch.excludedConverted++
                            } else {
                                scratch.addMatch(i, 0, false)
                            }
                        }
                    }
                } else {
                    for (i in entries.indices) {
                        collectCandidate(
                            entries, i, scratch, checkCat, checkCatGroup, checkBrand, checkSource,
                            checkProto, effectiveRawOnly, checkAddr, parsed.keyFilter, effectiveCached, cachedUniqueKeys,
                            hasFreeTokens, parsed.freeTokens, effectiveIncludeConverted,
                        )
                    }
                }
            }

            val matchCount = scratch.matchCount
            val excludedConverted = scratch.excludedConverted
            if (matchCount == 0) {
                return CatalogSearchResult(emptyList(), 0, excludedConverted, parsed)
            }

            val effectiveLimit = if (isUnfilteredEmpty && lookup != null) maxOf(limit, DEFAULT_SEARCH_LIMIT) else limit
            val res = if (dedupMirrors && matchCount > 1) {
                if (lookup != null && (lookup.hasMirrorGroupTable(effectiveIncludeConverted) || matchCount >= 64)) {
                    dedupAndTakeTopKFast(
                        entries,
                        lookup.mirrorGroupTable(effectiveIncludeConverted),
                        scratch,
                        matchCount,
                        hasFreeTokens,
                        effectiveLimit,
                        excludedConverted,
                        parsed,
                    )
                } else {
                    dedupAndTakeTopKDigest(entries, scratch, matchCount, hasFreeTokens, effectiveLimit, excludedConverted, parsed)
                }
            } else {
                takeTopKDirect(entries, scratch.matchIdx, scratch.matchScores, matchCount, hasFreeTokens, effectiveLimit, excludedConverted, parsed)
            }

            if (isUnfilteredEmpty && lookup != null) {
                lookup.putCachedEmptySearch(
                    effectiveIncludeConverted,
                    dedupMirrors,
                    CatalogLookupIndex.CachedEmptySearch(res.items, res.totalMatchedCount, res.excludedConvertedCount, effectiveLimit),
                )
                if (res.items.size > limit) {
                    return res.copy(items = res.items.subList(0, limit))
                }
            }
            return res
        } finally {
            scratch.maybeShrink()
        }
    }

    private fun collectCandidate(
        entries: List<IrdbRemoteEntry>,
        entryIdx: Int,
        scratch: SearchScratch,
        checkCat: String?,
        checkCatGroup: Set<String>?,
        checkBrand: String?,
        effectiveSource: Int?,
        checkProto: String?,
        effectiveRawOnly: Boolean,
        checkAddr: String?,
        keyFilter: String?,
        effectiveCached: Boolean?,
        cachedUniqueKeys: Set<String>,
        hasFreeTokens: Boolean,
        freeTokens: List<String>,
        effectiveIncludeConverted: Boolean,
    ) {
        val e = entries[entryIdx]
        if (checkCat != null && e.category != checkCat) return
        if (checkCatGroup != null && e.category !in checkCatGroup) return
        if (checkBrand != null && e.brandLower != checkBrand) return
        if (effectiveSource != null && e.sourceId != effectiveSource) return
        if (!IrdbQueryEngine.matchesStructuredFilters(e, checkProto, effectiveRawOnly, checkAddr, keyFilter, effectiveCached, cachedUniqueKeys)) {
            return
        }
        val score = if (hasFreeTokens) {
            val s = IrdbQueryEngine.scoreEntry(e, freeTokens)
            if (s <= 0) return
            s
        } else {
            0
        }
        if (e.isConverted && !effectiveIncludeConverted) {
            scratch.excludedConverted++
            return
        }
        scratch.addMatch(entryIdx, score, hasFreeTokens)
    }

    /**
     * O(1) zero-hash mirror deduplication using dense `mirrorGroupIds` and a stamped `IntArray`.
     */
    private fun dedupAndTakeTopKFast(
        entries: List<IrdbRemoteEntry>,
        mgTable: CatalogLookupIndex.MirrorGroupTable,
        scratch: SearchScratch,
        matchCount: Int,
        hasFreeTokens: Boolean,
        limit: Int,
        excludedConverted: Int,
        parsed: ParsedCatalogQuery,
    ): CatalogSearchResult {
        val stamp = scratch.prepareMirrorGroupDedup(mgTable.groupCount, matchCount)
        val groupIds = mgTable.groupIds
        val mgStamp = scratch.mgStamp
        val mgToLocal = scratch.mgToLocal
        val matchIdx = scratch.matchIdx
        val matchScores = scratch.matchScores
        val groupHead = scratch.groupHead
        val groupBest = scratch.groupBest
        val groupSize = scratch.groupSize
        val nextInGroup = scratch.nextInGroup
        var numGroups = 0

        for (m in 0 until matchCount) {
            val entryIdx = matchIdx[m]
            val mg = groupIds[entryIdx]
            if (mg < 0) {
                val g = numGroups++
                groupHead[g] = m
                groupBest[g] = m
                groupSize[g] = 1
                nextInGroup[m] = -1
            } else if (mgStamp[mg] != stamp) {
                mgStamp[mg] = stamp
                val g = numGroups++
                mgToLocal[mg] = g
                groupHead[g] = m
                groupBest[g] = m
                groupSize[g] = 1
                nextInGroup[m] = -1
            } else {
                val existing = mgToLocal[mg]
                nextInGroup[m] = groupHead[existing]
                groupHead[existing] = m
                groupSize[existing]++
                val bestM = groupBest[existing]
                if (isBetterMirrorPrimary(
                        entries[entryIdx],
                        if (hasFreeTokens) matchScores[m] else 0,
                        entries[matchIdx[bestM]],
                        if (hasFreeTokens) matchScores[bestM] else 0,
                    )
                ) {
                    groupBest[existing] = m
                }
            }
        }

        return finalizeDedupTopK(entries, scratch, numGroups, hasFreeTokens, limit, excludedConverted, parsed)
    }

    private fun dedupAndTakeTopKDigest(
        entries: List<IrdbRemoteEntry>,
        scratch: SearchScratch,
        matchCount: Int,
        hasFreeTokens: Boolean,
        limit: Int,
        excludedConverted: Int,
        parsed: ParsedCatalogQuery,
    ): CatalogSearchResult {
        val mask = scratch.prepareDigestDedup(matchCount)
        val stamp = scratch.stamp
        val tableLo = scratch.tableLo
        val tableHi = scratch.tableHi
        val tableGroup = scratch.tableGroup
        val tableStamp = scratch.tableStamp
        val matchIdx = scratch.matchIdx
        val matchScores = scratch.matchScores
        val groupHead = scratch.groupHead
        val groupBest = scratch.groupBest
        val groupSize = scratch.groupSize
        val nextInGroup = scratch.nextInGroup
        var numGroups = 0

        for (m in 0 until matchCount) {
            val e = entries[matchIdx[m]]
            if (!ensureMirrorDigest(e)) {
                val g = numGroups++
                groupHead[g] = m
                groupBest[g] = m
                groupSize[g] = 1
                nextInGroup[m] = -1
                continue
            }
            val lo = e.mirrorDigestLo
            val hi = e.mirrorDigestHi
            var slot = (lo xor (lo ushr 32) xor hi).toInt() and mask
            while (true) {
                if (tableStamp[slot] != stamp) {
                    val g = numGroups++
                    tableStamp[slot] = stamp
                    tableLo[slot] = lo
                    tableHi[slot] = hi
                    tableGroup[slot] = g
                    groupHead[g] = m
                    groupBest[g] = m
                    groupSize[g] = 1
                    nextInGroup[m] = -1
                    break
                }
                if (tableLo[slot] == lo && tableHi[slot] == hi) {
                    val existing = tableGroup[slot]
                    nextInGroup[m] = groupHead[existing]
                    groupHead[existing] = m
                    groupSize[existing]++
                    if (isBetterMirrorPrimary(
                            e,
                            if (hasFreeTokens) matchScores[m] else 0,
                            entries[matchIdx[groupBest[existing]]],
                            if (hasFreeTokens) matchScores[groupBest[existing]] else 0,
                        )
                    ) {
                        groupBest[existing] = m
                    }
                    break
                }
                slot = (slot + 1) and mask
            }
        }

        return finalizeDedupTopK(entries, scratch, numGroups, hasFreeTokens, limit, excludedConverted, parsed)
    }

    private fun finalizeDedupTopK(
        entries: List<IrdbRemoteEntry>,
        scratch: SearchScratch,
        numGroups: Int,
        hasFreeTokens: Boolean,
        limit: Int,
        excludedConverted: Int,
        parsed: ParsedCatalogQuery,
    ): CatalogSearchResult {
        val matchIdx = scratch.matchIdx
        val matchScores = scratch.matchScores
        val groupHead = scratch.groupHead
        val groupBest = scratch.groupBest
        val groupSize = scratch.groupSize
        val nextInGroup = scratch.nextInGroup

        val kCap = minOf(limit, numGroups)
        val topGroups = IntArray(kCap)
        var topSize = 0
        var worstScore = Int.MIN_VALUE
        for (g in 0 until numGroups) {
            val bestM = groupBest[g]
            val candScore = if (hasFreeTokens) matchScores[bestM] else 0
            if (topSize == kCap && hasFreeTokens && candScore < worstScore) continue
            val candEntry = entries[matchIdx[bestM]]
            if (topSize == kCap) {
                val worstM = groupBest[topGroups[topSize - 1]]
                val cmpWorst = if (hasFreeTokens) {
                    compareScored(candEntry, candScore, entries[matchIdx[worstM]], matchScores[worstM])
                } else {
                    compareEmptyQueryEntries(candEntry, entries[matchIdx[worstM]])
                }
                if (cmpWorst >= 0) continue
            }
            var lo = 0
            var hi = topSize
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val midM = groupBest[topGroups[mid]]
                val cmp = if (hasFreeTokens) {
                    compareScored(candEntry, candScore, entries[matchIdx[midM]], matchScores[midM])
                } else {
                    compareEmptyQueryEntries(candEntry, entries[matchIdx[midM]])
                }
                if (cmp < 0) hi = mid else lo = mid + 1
            }
            if (lo < kCap) {
                val newSize = if (topSize < kCap) topSize + 1 else kCap
                if (lo < newSize - 1) {
                    System.arraycopy(topGroups, lo, topGroups, lo + 1, newSize - 1 - lo)
                }
                topGroups[lo] = g
                topSize = newSize
                if (hasFreeTokens && topSize == kCap) worstScore = matchScores[groupBest[topGroups[topSize - 1]]]
            }
        }

        val items = ArrayList<CatalogDisplayItem>(topSize)
        for (t in 0 until topSize) {
            val g = topGroups[t]
            val gSz = groupSize[g]
            if (gSz == 1) {
                val entry = entries[matchIdx[groupBest[g]]]
                items.add(CatalogDisplayItem(entry, 1, listOf(entry)))
            } else {
                val members = IntArray(gSz)
                var cur = groupHead[g]
                var idx = 0
                while (cur >= 0) {
                    members[idx++] = cur
                    cur = nextInGroup[cur]
                }
                for (a in 1 until gSz) {
                    val keyM = members[a]
                    val keyEntry = entries[matchIdx[keyM]]
                    val keyScore = if (hasFreeTokens) matchScores[keyM] else 0
                    var b = a - 1
                    while (b >= 0) {
                        val prevM = members[b]
                        if (isBetterMirrorPrimary(
                                keyEntry,
                                keyScore,
                                entries[matchIdx[prevM]],
                                if (hasFreeTokens) matchScores[prevM] else 0,
                            )
                        ) {
                            members[b + 1] = prevM
                            b--
                        } else {
                            break
                        }
                    }
                    members[b + 1] = keyM
                }
                val mirrors = ArrayList<IrdbRemoteEntry>(gSz)
                for (a in 0 until gSz) mirrors.add(entries[matchIdx[members[a]]])
                items.add(CatalogDisplayItem(mirrors[0], gSz, mirrors))
            }
        }
        return CatalogSearchResult(items, numGroups, excludedConverted, parsed)
    }

    private fun takeTopKDirect(
        entries: List<IrdbRemoteEntry>,
        matchIdx: IntArray,
        matchScores: IntArray,
        matchCount: Int,
        hasFreeTokens: Boolean,
        limit: Int,
        excludedConverted: Int,
        parsed: ParsedCatalogQuery,
    ): CatalogSearchResult {
        val kCap = minOf(limit, matchCount)
        val topMatches = IntArray(kCap)
        var topSize = 0
        for (m in 0 until matchCount) {
            val candEntry = entries[matchIdx[m]]
            val candScore = if (hasFreeTokens) matchScores[m] else 0
            if (topSize == kCap) {
                val worstM = topMatches[topSize - 1]
                val cmpWorst = if (hasFreeTokens) {
                    compareScored(candEntry, candScore, entries[matchIdx[worstM]], matchScores[worstM])
                } else {
                    compareEmptyQueryEntries(candEntry, entries[matchIdx[worstM]])
                }
                if (cmpWorst >= 0) continue
            }
            var lo = 0
            var hi = topSize
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val midM = topMatches[mid]
                val cmp = if (hasFreeTokens) {
                    compareScored(candEntry, candScore, entries[matchIdx[midM]], matchScores[midM])
                } else {
                    compareEmptyQueryEntries(candEntry, entries[matchIdx[midM]])
                }
                if (cmp < 0) hi = mid else lo = mid + 1
            }
            if (lo < kCap) {
                val newSize = if (topSize < kCap) topSize + 1 else kCap
                if (lo < newSize - 1) {
                    System.arraycopy(topMatches, lo, topMatches, lo + 1, newSize - 1 - lo)
                }
                topMatches[lo] = m
                topSize = newSize
            }
        }
        val items = ArrayList<CatalogDisplayItem>(topSize)
        for (t in 0 until topSize) {
            val entry = entries[matchIdx[topMatches[t]]]
            items.add(CatalogDisplayItem(entry, 1, listOf(entry)))
        }
        return CatalogSearchResult(items, matchCount, excludedConverted, parsed)
    }

    fun summarizeBrands(
        entries: List<IrdbRemoteEntry>,
        category: String? = null,
        categoryGroup: Set<String>? = null,
        includeConverted: Boolean = false,
        dedupMirrors: Boolean = true,
        sourceId: Int? = null,
    ): List<CatalogBrandSummary> =
        IrdbCatalogAnalytics.summarizeBrands(entries, category, categoryGroup, includeConverted, dedupMirrors, sourceId)

    private fun isBetterMirrorPrimary(
        cand: IrdbRemoteEntry,
        candScore: Int,
        best: IrdbRemoteEntry,
        bestScore: Int,
    ): Boolean {
        if (candScore != bestScore) return candScore > bestScore
        if (cand.isConverted != best.isConverted) return !cand.isConverted
        val pA = mirrorSourcePreference(cand.sourceId)
        val pB = mirrorSourcePreference(best.sourceId)
        if (pA != pB) return pA < pB
        if (cand.model.length != best.model.length) return cand.model.length < best.model.length
        return cand.uniqueKey < best.uniqueKey
    }

    private fun mirrorSourcePreference(sourceId: Int): Int = when (sourceId) {
        IrdbRemoteEntry.SOURCE_STATEFUL_AC -> 0
        IrdbRemoteEntry.SOURCE_MI_REMOTE -> 1
        IrdbRemoteEntry.SOURCE_FLIPPER_IRDB -> 2
        IrdbRemoteEntry.SOURCE_SMART_IR -> 3
        else -> 4
    }

    fun search(
        entries: List<IrdbRemoteEntry>,
        query: String,
        category: String? = null,
        sourceId: Int? = null,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<IrdbRemoteEntry> {
        if (limit <= 0 || entries.isEmpty()) return emptyList()
        val catFilter = category?.takeIf { it.isNotBlank() }
        val tokens = IrdbQueryEngine.splitLowerTokens(query)
        val lookup = CatalogLookupIndex.forEntries(entries)
        if (tokens.isEmpty()) {
            if (catFilter == null && sourceId == null && lookup != null) {
                lookup.getCachedSimpleEmptySearch(limit)?.let { cached ->
                    return if (cached.size <= limit) cached else cached.subList(0, limit)
                }
            }
            val effectiveLimit = if (catFilter == null && sourceId == null && lookup != null) maxOf(limit, DEFAULT_SEARCH_LIMIT) else limit
            val top = ArrayList<IrdbRemoteEntry>(minOf(effectiveLimit, entries.size))
            if (catFilter != null && lookup != null) {
                val arr = lookup.entriesForCategory(catFilter)
                for (k in arr.indices) {
                    val e = entries[arr[k]]
                    if (sourceId != null && e.sourceId != sourceId) continue
                    insertTopKEntry(top, e, effectiveLimit)
                }
            } else if (sourceId != null && lookup != null) {
                val arr = lookup.entriesForSource(sourceId)
                for (k in arr.indices) {
                    insertTopKEntry(top, entries[arr[k]], effectiveLimit)
                }
            } else {
                for (i in entries.indices) {
                    val e = entries[i]
                    if (catFilter != null && e.category != catFilter) continue
                    if (sourceId != null && e.sourceId != sourceId) continue
                    insertTopKEntry(top, e, effectiveLimit)
                }
            }
            if (catFilter == null && sourceId == null && lookup != null) {
                lookup.putCachedSimpleEmptySearch(top)
                if (top.size > limit) return top.subList(0, limit)
            }
            return top
        }

        val catArr = if (catFilter != null && lookup != null) lookup.entriesForCategory(catFilter) else null
        var shortPostings: ShortArray? = null
        var shortOff = 0
        var shortLen = 0
        var candidates: IntArray? = catArr
        if (lookup != null) {
            val trigram = lookup.trigramIndexForFreeText()
            if (trigram != null) {
                if (catArr == null && tokens.size == 1) {
                    val scratch = searchScratch.get()!!
                    val sLen = trigram.findSingleTokenSlice(tokens[0], IrdbQueryEngine.searchAliases::get, scratch.singleSlice)
                    if (sLen == 0) return emptyList()
                    if (sLen > 0) {
                        shortPostings = scratch.singleSlice.postings
                        shortOff = scratch.singleSlice.offset
                        shortLen = sLen
                    } else {
                        candidates = trigram.findCandidates(tokens, IrdbQueryEngine.searchAliases::get, null)
                    }
                } else {
                    candidates = trigram.findCandidates(tokens, IrdbQueryEngine.searchAliases::get, catArr) ?: catArr
                }
            }
        }

        val kCap = minOf(limit, entries.size)
        val topEntries = ArrayList<IrdbRemoteEntry>(minOf(kCap, 128))
        val topScores = IntArray(kCap)
        val checkCat = catFilter != null && (catArr == null)
        if (shortPostings != null) {
            val tok = tokens[0]
            val end = shortOff + shortLen
            for (k in shortOff until end) {
                val e = entries[shortPostings[k].toInt()]
                if (sourceId != null && e.sourceId != sourceId) continue
                val score = IrdbQueryEngine.scorePlainSingleToken(e, tok)
                if (score > 0) insertTopKScored(topEntries, topScores, e, score, kCap)
            }
        } else if (candidates != null) {
            for (k in candidates.indices) {
                val e = entries[candidates[k]]
                if (checkCat && e.category != catFilter) continue
                if (sourceId != null && e.sourceId != sourceId) continue
                val score = IrdbQueryEngine.scoreEntry(e, tokens)
                if (score > 0) insertTopKScored(topEntries, topScores, e, score, kCap)
            }
        } else {
            for (i in entries.indices) {
                val e = entries[i]
                if (checkCat && e.category != catFilter) continue
                if (sourceId != null && e.sourceId != sourceId) continue
                val score = IrdbQueryEngine.scoreEntry(e, tokens)
                if (score > 0) insertTopKScored(topEntries, topScores, e, score, kCap)
            }
        }
        return topEntries
    }

    private fun compareEmptyQueryEntries(a: IrdbRemoteEntry, b: IrdbRemoteEntry): Int {
        if (a.isConverted != b.isConverted) return if (a.isConverted) 1 else -1
        if (a.sourceId != b.sourceId) return a.sourceId.compareTo(b.sourceId)
        val br = a.brandLower.compareTo(b.brandLower)
        if (br != 0) return br
        return a.modelLower.compareTo(b.modelLower)
    }

    private fun insertTopKEntry(top: ArrayList<IrdbRemoteEntry>, candidate: IrdbRemoteEntry, limit: Int) {
        val size = top.size
        if (size == limit && compareEmptyQueryEntries(candidate, top[size - 1]) >= 0) return
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareEmptyQueryEntries(candidate, top[mid]) < 0) hi = mid else lo = mid + 1
        }
        if (lo < limit) {
            if (size == limit) top.removeAt(size - 1)
            top.add(lo, candidate)
        }
    }

    private fun categorySearchPriority(category: String): Int = when (category) {
        "TVs" -> 0
        "ACs" -> 1
        "Fans" -> 2
        "LED Lighting" -> 3
        "Projectors" -> 4
        "SoundBars" -> 5
        "Streaming Devices" -> 6
        "Audio and Video Receivers" -> 7
        "Speakers" -> 8
        "DVD Players" -> 9
        "Cable Boxes" -> 10
        "Air Purifiers" -> 11
        "Heaters" -> 12
        "Cameras" -> 13
        else -> 20
    }

    private fun compareScored(entryA: IrdbRemoteEntry, scoreA: Int, entryB: IrdbRemoteEntry, scoreB: Int): Int {
        if (scoreA != scoreB) return scoreB.compareTo(scoreA)
        val br = entryA.brandLower.compareTo(entryB.brandLower)
        if (br != 0) return br
        val cat = categorySearchPriority(entryA.category).compareTo(categorySearchPriority(entryB.category))
        if (cat != 0) return cat
        return entryA.modelLower.compareTo(entryB.modelLower)
    }

    private fun insertTopKScored(
        topEntries: ArrayList<IrdbRemoteEntry>,
        topScores: IntArray,
        candidate: IrdbRemoteEntry,
        score: Int,
        limit: Int,
    ) {
        val size = topEntries.size
        if (size == limit && compareScored(candidate, score, topEntries[size - 1], topScores[size - 1]) >= 0) return
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareScored(candidate, score, topEntries[mid], topScores[mid]) < 0) hi = mid else lo = mid + 1
        }
        if (lo < limit) {
            val newSize = if (size < limit) size + 1 else limit
            if (size == limit) topEntries.removeAt(size - 1)
            topEntries.add(lo, candidate)
            if (lo < newSize - 1) System.arraycopy(topScores, lo, topScores, lo + 1, newSize - 1 - lo)
            topScores[lo] = score
        }
    }

    fun findSiblings(
        entries: List<IrdbRemoteEntry>,
        fingerprints: Set<String>,
        excludePath: String? = null,
        limit: Int = DEFAULT_SIBLING_LIMIT,
    ): List<IrdbRemoteEntry> = IrdbCatalogAnalytics.findSiblings(entries, fingerprints, excludePath, limit)

    fun normalizeFingerprint(raw: String): String {
        val len = raw.length
        var start = 0
        while (start < len && raw[start].isWhitespace()) start++
        var end = len
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start >= end) return ""

        var colon = -1
        var clean = (start == 0 && end == len)
        for (i in start until end) {
            val c = raw[i]
            if (c == ':' && colon < 0) {
                colon = i
            } else if (c == ' ' || c in 'a'..'z') {
                clean = false
            }
        }
        if (colon <= start || colon + 1 >= end) return ""
        if (clean) return raw

        val proto = raw.substring(start, colon).trim().uppercase(Locale.ROOT)
        val addr = raw.substring(colon + 1, end).replace(" ", "").uppercase(Locale.ROOT)
        return if (proto.isNotEmpty() && addr.isNotEmpty()) "$proto:$addr" else ""
    }

    fun buildRawGithubUrl(revision: String, relPath: String): String =
        buildRawGithubUrl("Lucaslhm/Flipper-IRDB", revision, relPath)

    fun buildRawGithubUrl(repo: String, revision: String, relPath: String): String {
        val encoded = relPath.split("/").filter { it.isNotEmpty() }.joinToString("/") { seg ->
            URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20")
        }
        return "https://raw.githubusercontent.com/$repo/$revision/$encoded"
    }

    fun findByMiRemoteMatchId(
        entries: List<IrdbRemoteEntry>,
        matchId: String,
        brandHint: String? = null,
    ): IrdbRemoteEntry? = IrdbCatalogAnalytics.findByMiRemoteMatchId(entries, matchId, brandHint)

    private fun nextPow2(v: Int): Int {
        var n = 16
        while (n < v) n = n shl 1
        return n
    }

    private fun intersectNullable(cur: IntArray?, next: IntArray): IntArray = when {
        cur == null -> next
        cur.isEmpty() || next.isEmpty() -> EMPTY_INT_ARRAY
        else -> intersectSortedIntArrays(cur, next)
    }

    private fun intersectSortedIntArrays(a: IntArray, b: IntArray): IntArray {
        val small = if (a.size <= b.size) a else b
        val large = if (a.size <= b.size) b else a
        val sLen = small.size
        val lLen = large.size
        if (sLen == 0 || lLen == 0) return EMPTY_INT_ARRAY
        val out = IntArray(sLen)
        var outLen = 0
        var lo = 0
        for (i in 0 until sLen) {
            val target = small[i]
            if (lo >= lLen) break
            if (large[lo] < target) {
                var step = 1
                var prev = lo
                var hi = lo + 1
                while (hi < lLen && large[hi] < target) {
                    prev = hi
                    step = step shl 1
                    hi = prev + step
                }
                if (hi > lLen) hi = lLen
                var l = prev
                var r = hi
                while (l < r) {
                    val mid = (l + r) ushr 1
                    if (large[mid] < target) l = mid + 1 else r = mid
                }
                lo = l
            }
            if (lo < lLen && large[lo] == target) {
                out[outLen++] = target
                lo++
            }
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }
}
