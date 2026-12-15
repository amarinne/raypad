package com.ez.flipperremote.catalog

import java.util.Locale

internal object IrdbCatalogAnalytics {
    private const val CONVERTED_PREFIX = "Converted ("
    private val EMPTY_INT_ARRAY = IntArray(0)
    private val EMPTY_LONG_ARRAY = LongArray(0)

    private val curatedCategoryOrderMap: Map<String, Int> = listOf(
        "ACs", "Fans", "TVs", "LED Lighting", "Projectors", "SoundBars",
        "Audio and Video Receivers", "Air Purifiers", "Heaters", "Speakers",
        "Cable Boxes", "Streaming Devices", "DVD Players", "Cameras",
    ).withIndex().associate { it.value to it.index }

    fun summarizeCategories(
        entries: List<IrdbRemoteEntry>,
        dedupMirrors: Boolean = false,
        sourceId: Int? = null,
        isCached: (IrdbRemoteEntry) -> Boolean,
    ): List<IrdbCategorySummary> {
        val lookup = CatalogLookupIndex.forEntries(entries)
        if (lookup != null) {
            val table = lookup.sortedCategories(curatedCategoryOrderMap)
            val names = table.names
            val postings = table.postings
            val converted = table.isConverted
            val out = ArrayList<IrdbCategorySummary>(names.size)
            for (c in names.indices) {
                val arr = postings[c]
                var cached = 0
                val uniqueCount = if (dedupMirrors && arr.size > 1) {
                    countUniqueInCategory(entries, arr, sourceId) { e -> if (isCached(e)) cached++ }
                } else if (sourceId != null) {
                    var matched = 0
                    for (k in arr.indices) {
                        val e = entries[arr[k]]
                        if (e.sourceId != sourceId) continue
                        matched++
                        if (isCached(e)) cached++
                    }
                    matched
                } else {
                    for (k in arr.indices) {
                        if (isCached(entries[arr[k]])) cached++
                    }
                    arr.size
                }
                if (sourceId != null && uniqueCount == 0) continue
                out.add(IrdbCategorySummary(names[c], uniqueCount, cached, converted[c]))
            }
            if (dedupMirrors || sourceId != null) {
                out.sortWith(
                    compareBy<IrdbCategorySummary> { it.isConverted }
                        .thenBy { curatedCategoryOrderMap[it.name] ?: Int.MAX_VALUE }
                        .thenByDescending { it.remoteCount }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
            }
            return out
        }
        val countsByCat = HashMap<String, IntArray>(64)
        val seenMirrors = if (dedupMirrors) HashSet<Pair<Long, Long>>(entries.size) else null
        for (i in entries.indices) {
            val e = entries[i]
            if (sourceId != null && e.sourceId != sourceId) continue
            val c = countsByCat[e.category] ?: IntArray(2).also { countsByCat[e.category] = it }
            val unique = seenMirrors == null || !IrdbMirrorDigest.ensureMirrorDigest(e) ||
                seenMirrors.add(e.mirrorDigestLo to e.mirrorDigestHi)
            if (unique) c[0]++
            if (isCached(e)) c[1]++
        }
        val list = ArrayList<IrdbCategorySummary>(countsByCat.size)
        for ((name, c) in countsByCat) {
            list.add(IrdbCategorySummary(name, c[0], c[1], name.startsWith(CONVERTED_PREFIX)))
        }
        list.sortWith(
            compareBy<IrdbCategorySummary> { it.isConverted }
                .thenBy { curatedCategoryOrderMap[it.name] ?: Int.MAX_VALUE }
                .thenByDescending { it.remoteCount }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
        return list
    }

    private inline fun countUniqueInCategory(
        entries: List<IrdbRemoteEntry>,
        arr: IntArray,
        sourceId: Int?,
        onEntry: (IrdbRemoteEntry) -> Unit,
    ): Int {
        val cap = nextPow2(arr.size * 2)
        val mask = cap - 1
        val used = BooleanArray(cap)
        val loArr = LongArray(cap)
        val hiArr = LongArray(cap)
        var unique = 0
        for (k in arr.indices) {
            val e = entries[arr[k]]
            if (sourceId != null && e.sourceId != sourceId) continue
            onEntry(e)
            if (!IrdbMirrorDigest.ensureMirrorDigest(e)) {
                unique++
                continue
            }
            val lo = e.mirrorDigestLo
            val hi = e.mirrorDigestHi
            var slot = (lo xor (lo ushr 32) xor hi).toInt() and mask
            while (true) {
                if (!used[slot]) {
                    used[slot] = true
                    loArr[slot] = lo
                    hiArr[slot] = hi
                    unique++
                    break
                }
                if (loArr[slot] == lo && hiArr[slot] == hi) break
                slot = (slot + 1) and mask
            }
        }
        return unique
    }

    private class BrandAggregator(estimatedEntries: Int, private val dedupMirrors: Boolean) {
        private val initBrands = if (estimatedEntries > 2048) 4096 else 256
        private val brandIdMap = HashMap<String, Int>(initBrands * 2)
        private var brandNames = arrayOfNulls<String>(initBrands)
        private var rawCounts = IntArray(initBrands)
        private var uniqueCounts = IntArray(initBrands)
        private var brandCount = 0

        private var setCap = if (dedupMirrors) nextPow2(estimatedEntries * 2).coerceAtMost(32_768) else 0
        private var setMask = setCap - 1
        private var setSize = 0
        private var setBrand = if (dedupMirrors) IntArray(setCap) { -1 } else EMPTY_INT_ARRAY
        private var setLo = if (dedupMirrors) LongArray(setCap) else EMPTY_LONG_ARRAY
        private var setHi = if (dedupMirrors) LongArray(setCap) else EMPTY_LONG_ARRAY

        fun add(e: IrdbRemoteEntry) {
            if (e.isStatefulAcPreset) return
            val brand = e.brand
            var bId = brandIdMap[brand]
            if (bId == null) {
                bId = brandCount++
                brandIdMap[brand] = bId
                if (bId >= rawCounts.size) {
                    val newLen = rawCounts.size shl 1
                    brandNames = brandNames.copyOf(newLen)
                    rawCounts = rawCounts.copyOf(newLen)
                    uniqueCounts = uniqueCounts.copyOf(newLen)
                }
                brandNames[bId] = brand
            }
            rawCounts[bId]++
            if (!dedupMirrors || !IrdbMirrorDigest.ensureMirrorDigest(e)) {
                uniqueCounts[bId]++
            } else if (insertBrandDigest(bId, e.mirrorDigestLo, e.mirrorDigestHi)) {
                uniqueCounts[bId]++
            }
        }

        private fun insertBrandDigest(bId: Int, lo: Long, hi: Long): Boolean {
            if ((setSize + 1) * 2 >= setCap) {
                val newCap = setCap shl 1
                val newMask = newCap - 1
                val nBrand = IntArray(newCap) { -1 }
                val nLo = LongArray(newCap)
                val nHi = LongArray(newCap)
                for (s in 0 until setCap) {
                    val oldB = setBrand[s]
                    if (oldB >= 0) {
                        val oLo = setLo[s]
                        val oHi = setHi[s]
                        var slot = (oLo xor (oLo ushr 32) xor oHi xor (oldB.toLong() * 0x9E3779B9L)).toInt() and newMask
                        while (nBrand[slot] >= 0) slot = (slot + 1) and newMask
                        nBrand[slot] = oldB
                        nLo[slot] = oLo
                        nHi[slot] = oHi
                    }
                }
                setCap = newCap
                setMask = newMask
                setBrand = nBrand
                setLo = nLo
                setHi = nHi
            }
            var slot = (lo xor (lo ushr 32) xor hi xor (bId.toLong() * 0x9E3779B9L)).toInt() and setMask
            while (true) {
                val curB = setBrand[slot]
                if (curB < 0) {
                    setBrand[slot] = bId
                    setLo[slot] = lo
                    setHi[slot] = hi
                    setSize++
                    return true
                }
                if (curB == bId && setLo[slot] == lo && setHi[slot] == hi) return false
                slot = (slot + 1) and setMask
            }
        }

        fun finish(): List<CatalogBrandSummary> {
            val out = ArrayList<CatalogBrandSummary>(brandCount)
            for (bId in 0 until brandCount) {
                out.add(CatalogBrandSummary(brandNames[bId]!!, uniqueCounts[bId], rawCounts[bId], false))
            }
            out.sortWith(
                compareByDescending<CatalogBrandSummary> { it.uniqueCount }
                    .thenBy { IrdbRemoteEntry.asciiLowercase(it.brand) }
            )
            return out
        }
    }

    fun summarizeBrands(
        entries: List<IrdbRemoteEntry>,
        category: String?,
        categoryGroup: Set<String>?,
        includeConverted: Boolean,
        dedupMirrors: Boolean,
        sourceId: Int? = null,
    ): List<CatalogBrandSummary> {
        val catFilter = category?.takeIf { it.isNotBlank() }
        val catGroup = categoryGroup?.takeIf { it.isNotEmpty() }
        if (catFilter != null && catGroup != null && catFilter !in catGroup) {
            return emptyList()
        }
        val effectiveIncludeConverted = includeConverted || (catFilter?.startsWith("Converted (") == true)
        val lookup = CatalogLookupIndex.forEntries(entries)
        val isDefaultUnfiltered = (catFilter == null && catGroup == null && sourceId == null)
        if (isDefaultUnfiltered && lookup != null) {
            lookup.getCachedDefaultBrands(effectiveIncludeConverted, dedupMirrors)?.let { return it }
        }

        val estimatedEntries = if (lookup != null && catFilter != null) lookup.entriesForCategory(catFilter).size else entries.size
        val agg = BrandAggregator(estimatedEntries, dedupMirrors)

        if (lookup != null && catFilter != null) {
            val arr = lookup.entriesForCategory(catFilter)
            for (k in arr.indices) {
                val e = entries[arr[k]]
                if (sourceId != null && e.sourceId != sourceId) continue
                if (effectiveIncludeConverted || !e.isConverted) agg.add(e)
            }
        } else if (lookup != null && catGroup != null) {
            for (c in catGroup) {
                val arr = lookup.entriesForCategory(c)
                for (k in arr.indices) {
                    val e = entries[arr[k]]
                    if (sourceId != null && e.sourceId != sourceId) continue
                    if (effectiveIncludeConverted || !e.isConverted) agg.add(e)
                }
            }
        } else {
            for (i in entries.indices) {
                val e = entries[i]
                if (sourceId != null && e.sourceId != sourceId) continue
                if (!effectiveIncludeConverted && e.isConverted) continue
                if (catFilter != null && e.category != catFilter) continue
                if (catGroup != null && e.category !in catGroup) continue
                agg.add(e)
            }
        }

        val out = agg.finish()
        if (isDefaultUnfiltered && lookup != null) {
            lookup.putCachedDefaultBrands(effectiveIncludeConverted, dedupMirrors, out)
        }
        return out
    }

    fun findSiblings(
        entries: List<IrdbRemoteEntry>,
        fingerprints: Set<String>,
        excludePath: String?,
        limit: Int,
    ): List<IrdbRemoteEntry> {
        if (limit <= 0 || fingerprints.isEmpty()) return emptyList()
        val paTargets = HashSet<String>(fingerprints.size * 2)
        val fanPwm12Prefixes = HashSet<Int>(4)
        for (fp in fingerprints) {
            val norm = IrdbIndexEngine.normalizeFingerprint(fp)
            if (norm.isEmpty()) continue
            if (norm.startsWith("FANPWM12:")) {
                val hex = norm.removePrefix("FANPWM12:").trim()
                hex.toIntOrNull(16)?.let { fanPwm12Prefixes.add(it and 0x3F) }
            } else {
                paTargets.add(norm)
            }
        }
        if (paTargets.isEmpty() && fanPwm12Prefixes.isEmpty()) return emptyList()

        val kCap = minOf(limit, entries.size)
        val topIdx = IntArray(kCap)
        val topOverlap = IntArray(kCap)
        var topSize = 0

        val lookup = CatalogLookupIndex.forEntries(entries)
        if (fanPwm12Prefixes.isEmpty() && lookup != null) {
            if (paTargets.size == 1) {
                val single = paTargets.first()
                val posting = lookup.entriesForPa(single)
                for (k in posting.indices) {
                    val idx = posting[k]
                    val entry = entries[idx]
                    if (excludePath != null && entry.path == excludePath) continue
                    val overlap = countFpOverlap(entry, single, paTargets)
                    if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, overlap)
                }
            } else if (paTargets.size == 2) {
                val it = paTargets.iterator()
                val a = lookup.entriesForPa(it.next())
                val b = lookup.entriesForPa(it.next())
                var ia = 0
                var ib = 0
                while (ia < a.size || ib < b.size) {
                    val idx: Int
                    val hits: Int
                    if (ib >= b.size || (ia < a.size && a[ia] < b[ib])) {
                        idx = a[ia++]; hits = 1
                    } else if (ia >= a.size || b[ib] < a[ia]) {
                        idx = b[ib++]; hits = 1
                    } else {
                        idx = a[ia++]; ib++; hits = 2
                    }
                    val entry = entries[idx]
                    if (excludePath != null && entry.path == excludePath) continue
                    val overlap = hits
                    if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, overlap)
                }
            } else {
                val seen = BooleanArray(entries.size)
                for (target in paTargets) {
                    val posting = lookup.entriesForPa(target)
                    for (k in posting.indices) {
                        val idx = posting[k]
                        if (seen[idx]) continue
                        seen[idx] = true
                        val entry = entries[idx]
                        if (excludePath != null && entry.path == excludePath) continue
                        val overlap = countFpOverlap(entry, null, paTargets)
                        if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, overlap)
                    }
                }
            }
        } else if (lookup != null) {
            val seen = BooleanArray(entries.size)
            for (target in paTargets) {
                val posting = lookup.entriesForPa(target)
                for (k in posting.indices) {
                    val idx = posting[k]
                    if (seen[idx]) continue
                    seen[idx] = true
                    val entry = entries[idx]
                    if (excludePath != null && entry.path == excludePath) continue
                    val overlap = countFpOverlap(entry, null, paTargets) + countFanPwm12Overlap(entry, fanPwm12Prefixes)
                    if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, overlap)
                }
            }
            val rawB = lookup.rawEntriesForEnc('B')
            for (k in rawB.indices) {
                val idx = rawB[k]
                if (seen[idx]) continue
                seen[idx] = true
                val entry = entries[idx]
                if (excludePath != null && entry.path == excludePath) continue
                val overlap = countFpOverlap(entry, null, paTargets) + countFanPwm12Overlap(entry, fanPwm12Prefixes)
                if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, overlap)
            }
        } else {
            for (i in entries.indices) {
                val entry = entries[i]
                if (excludePath != null && entry.path == excludePath) continue
                val overlap = (if (paTargets.isNotEmpty() && entry.fingerprints.isNotEmpty()) countFpOverlap(entry, null, paTargets) else 0) +
                    (if (fanPwm12Prefixes.isNotEmpty() && entry.rawSigTokens.isNotEmpty()) countFanPwm12Overlap(entry, fanPwm12Prefixes) else 0)
                if (overlap > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, i, entry, overlap)
            }
        }

        val out = ArrayList<IrdbRemoteEntry>(topSize)
        for (i in 0 until topSize) out.add(entries[topIdx[i]])
        return out
    }

    private fun countFanPwm12Overlap(entry: IrdbRemoteEntry, fanPwm12Prefixes: Set<Int>): Int {
        if (fanPwm12Prefixes.isEmpty() || entry.rawSigTokens.isEmpty()) return 0
        var matchedMask = 0L
        var hits = 0
        for (tok in entry.rawSigTokens) {
            if (!tok.startsWith("B:12:")) continue
            // Format: B:12:<hdrM>:<hdrS>:<s0>:<s1>:<bitsHex>[@btnIndices]
            val lastColon = tok.lastIndexOf(':')
            if (lastColon < 5 || lastColon + 1 >= tok.length) continue
            val atIdx = tok.indexOf('@', lastColon + 1)
            val hex = if (atIdx > lastColon) tok.substring(lastColon + 1, atIdx) else tok.substring(lastColon + 1)
            val word12 = hex.toIntOrNull(16) ?: continue
            val prefix6 = (word12 ushr 6) and 0x3F
            if (prefix6 in fanPwm12Prefixes) {
                val bit = 1L shl prefix6
                if ((matchedMask and bit) == 0L) {
                    matchedMask = matchedMask or bit
                    hits++
                    if (hits == fanPwm12Prefixes.size) break
                }
            }
        }
        return hits
    }

    fun findByMiRemoteMatchId(
        entries: List<IrdbRemoteEntry>,
        matchId: String,
        brandHint: String?,
    ): IrdbRemoteEntry? {
        val clean = matchId.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        val cleanSlash = "_$clean/"
        val cleanDot = "_$clean."
        for (entry in entries) {
            if (entry.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE &&
                (entry.path.contains(cleanSlash, ignoreCase = true) || entry.path.contains(cleanDot, ignoreCase = true))
            ) {
                return entry
            }
        }

        val parts = clean.split('_')
        val codeId = parts.lastOrNull()?.takeIf { it.all(Char::isDigit) && it.length >= 3 } ?: return null
        val typeHint = if (parts.size >= 2 && (parts[0] == "kk" || parts[0] == "xm" || parts[0] == "mx")) parts[1] else null
        val expectedCategory = when (typeHint) {
            "1" -> "TVs"
            "4" -> "DVD Players"
            "6" -> "Fans"
            "8" -> "Audio and Video Receivers"
            "10" -> "Projectors"
            "12" -> "Streaming Devices"
            "13" -> "Cameras"
            else -> null
        }
        val brandLower = brandHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val suffixSlash = "_$codeId/"
        val suffixDot = "_$codeId."
        var firstFallback: IrdbRemoteEntry? = null
        for (entry in entries) {
            if (entry.sourceId != IrdbRemoteEntry.SOURCE_MI_REMOTE) continue
            if (expectedCategory != null && entry.category != expectedCategory) continue
            if (entry.path.contains(suffixSlash, ignoreCase = true) || entry.path.contains(suffixDot, ignoreCase = true)) {
                if (brandLower.isNotEmpty() && entry.brandLower.contains(brandLower)) return entry
                if (firstFallback == null) firstFallback = entry
            }
        }
        return firstFallback
    }

    private fun countFpOverlap(entry: IrdbRemoteEntry, singleTarget: String?, targets: Set<String>): Int {
        val fps = entry.fingerprints
        if (fps.isEmpty()) return 0
        if (singleTarget != null) {
            for (j in fps.indices) {
                val fp = fps[j]
                if (fp == singleTarget || IrdbIndexEngine.normalizeFingerprint(fp) == singleTarget) return 1
            }
            return 0
        }
        var firstMatch: String? = null
        var seen: HashSet<String>? = null
        var overlap = 0
        for (j in fps.indices) {
            val fp = fps[j]
            val matched = when {
                fp in targets -> fp
                else -> {
                    val norm = IrdbIndexEngine.normalizeFingerprint(fp)
                    if (norm.isNotEmpty() && norm in targets) norm else null
                }
            } ?: continue
            if (firstMatch == null) {
                firstMatch = matched
                overlap = 1
            } else if (seen == null) {
                if (matched != firstMatch) {
                    seen = HashSet<String>(minOf(fps.size, targets.size) * 2).apply {
                        add(firstMatch)
                        add(matched)
                    }
                    overlap = 2
                }
            } else if (seen.add(matched)) {
                overlap++
            }
        }
        return overlap
    }

    private fun offerSibling(
        entries: List<IrdbRemoteEntry>,
        topIdx: IntArray,
        topOverlap: IntArray,
        topSize: Int,
        kCap: Int,
        entryIdx: Int,
        entry: IrdbRemoteEntry,
        overlap: Int,
    ): Int {
        if (topSize == kCap) {
            val worst = topSize - 1
            if (compareSibling(entry, overlap, entries[topIdx[worst]], topOverlap[worst]) >= 0) return topSize
        }
        var lo = 0
        var hi = topSize
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareSibling(entry, overlap, entries[topIdx[mid]], topOverlap[mid]) < 0) hi = mid else lo = mid + 1
        }
        if (lo < kCap) {
            val newSize = if (topSize < kCap) topSize + 1 else kCap
            if (lo < newSize - 1) {
                System.arraycopy(topIdx, lo, topIdx, lo + 1, newSize - 1 - lo)
                System.arraycopy(topOverlap, lo, topOverlap, lo + 1, newSize - 1 - lo)
            }
            topIdx[lo] = entryIdx
            topOverlap[lo] = overlap
            return newSize
        }
        return topSize
    }

    private fun compareSibling(a: IrdbRemoteEntry, overlapA: Int, b: IrdbRemoteEntry, overlapB: Int): Int {
        if (overlapA != overlapB) return overlapB.compareTo(overlapA)
        if (a.isConverted != b.isConverted) return if (a.isConverted) 1 else -1
        if (a.sourceId != b.sourceId) return a.sourceId.compareTo(b.sourceId)
        if (a.totalButtonCount != b.totalButtonCount) return b.totalButtonCount.compareTo(a.totalButtonCount)
        return a.brandLower.compareTo(b.brandLower)
    }

    private fun nextPow2(v: Int): Int {
        var n = 16
        while (n < v) n = n shl 1
        return n
    }
}
