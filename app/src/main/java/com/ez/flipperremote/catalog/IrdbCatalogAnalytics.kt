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

    private val CATEGORY_SUMMARY_COMPARATOR = Comparator<IrdbCategorySummary> { a, b ->
        if (a.isConverted != b.isConverted) return@Comparator if (a.isConverted) 1 else -1
        val oa = curatedCategoryOrderMap[a.name] ?: Int.MAX_VALUE
        val ob = curatedCategoryOrderMap[b.name] ?: Int.MAX_VALUE
        if (oa != ob) return@Comparator oa.compareTo(ob)
        if (a.remoteCount != b.remoteCount) return@Comparator b.remoteCount.compareTo(a.remoteCount)
        a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
    }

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
            val catCount = names.size
            if (!dedupMirrors && sourceId == null) {
                val cachedCounts = IntArray(catCount)
                val entryCatIdx = table.entryCatIndex
                val n = entries.size
                for (i in 0 until n) {
                    if (isCached(entries[i])) cachedCounts[entryCatIdx[i].toInt()]++
                }
                val out = ArrayList<IrdbCategorySummary>(catCount)
                for (c in 0 until catCount) {
                    out.add(IrdbCategorySummary(names[c], postings[c].size, cachedCounts[c], converted[c]))
                }
                return out
            }
            if (!dedupMirrors && sourceId != null) {
                val srcArr = lookup.entriesForSource(sourceId)
                val totalCounts = IntArray(catCount)
                val cachedCounts = IntArray(catCount)
                val entryCatIdx = table.entryCatIndex
                for (k in srcArr.indices) {
                    val idx = srcArr[k]
                    val cIdx = entryCatIdx[idx].toInt()
                    totalCounts[cIdx]++
                    if (isCached(entries[idx])) cachedCounts[cIdx]++
                }
                val out = ArrayList<IrdbCategorySummary>(catCount)
                for (c in 0 until catCount) {
                    val cnt = totalCounts[c]
                    if (cnt > 0) out.add(IrdbCategorySummary(names[c], cnt, cachedCounts[c], converted[c]))
                }
                out.sortWith(CATEGORY_SUMMARY_COMPARATOR)
                return out
            }
            // dedupMirrors == true: O(1) stamped IntArray dedup over dense mirrorGroupIds
            val mgTable = lookup.mirrorGroupTable(includeConverted = true)
            val groupIds = mgTable.groupIds
            val seenStamp = IntArray(mgTable.groupCount)
            var stamp = 0
            val out = ArrayList<IrdbCategorySummary>(catCount)
            for (c in 0 until catCount) {
                val arr = postings[c]
                var cached = 0
                val uniqueCount: Int
                if (arr.size > 1) {
                    stamp++
                    var unique = 0
                    for (k in arr.indices) {
                        val idx = arr[k]
                        val e = entries[idx]
                        if (sourceId != null && e.sourceId != sourceId) continue
                        if (isCached(e)) cached++
                        val mg = groupIds[idx]
                        if (mg < 0) {
                            unique++
                        } else if (seenStamp[mg] != stamp) {
                            seenStamp[mg] = stamp
                            unique++
                        }
                    }
                    uniqueCount = unique
                } else if (arr.size == 1) {
                    val e = entries[arr[0]]
                    if (sourceId != null && e.sourceId != sourceId) {
                        uniqueCount = 0
                    } else {
                        if (isCached(e)) cached = 1
                        uniqueCount = 1
                    }
                } else {
                    uniqueCount = 0
                }
                if (sourceId != null && uniqueCount == 0) continue
                out.add(IrdbCategorySummary(names[c], uniqueCount, cached, converted[c]))
            }
            out.sortWith(CATEGORY_SUMMARY_COMPARATOR)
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
        list.sortWith(CATEGORY_SUMMARY_COMPARATOR)
        return list
    }

    /**
     * Flat open-addressed brand aggregator with O(1) dense `mirrorGroupIds` dedup when available
     * (with an exact packed-Long fallback set for rare cross-brand mirror clones so `(brand, digest)`
     * deduplication semantics remain 100% bit-identical).
     */
    private class BrandAggregator(
        estimatedEntries: Int,
        private val dedupMirrors: Boolean,
        mgTable: CatalogLookupIndex.MirrorGroupTable?,
    ) {
        private val initBrands = if (estimatedEntries > 2048) 2048 else 256
        private var mapCap = nextPow2(initBrands * 2)
        private var mapMask = mapCap - 1
        private var mapKeys = arrayOfNulls<String>(mapCap)
        private var mapHashes = IntArray(mapCap)
        private var mapIds = IntArray(mapCap)

        private var brandNames = arrayOfNulls<String>(initBrands)
        private var brandLowers = arrayOfNulls<String>(initBrands)
        private var rawCounts = IntArray(initBrands)
        private var uniqueCounts = IntArray(initBrands)
        private var brandCount = 0

        // Fast dense mirrorGroupId owner tracking:
        // 0 = unseen, >0 = seen by single brand (bId + 1), -1 = seen by multiple brands (use multiBrandSet)
        private val groupIds: IntArray? = if (dedupMirrors) mgTable?.groupIds else null
        private val groupOwner: IntArray = if (dedupMirrors && mgTable != null) IntArray(mgTable.groupCount) else EMPTY_INT_ARRAY
        private var multiCap = 0
        private var multiMask = 0
        private var multiSize = 0
        private var multiKeys = EMPTY_LONG_ARRAY

        // Fallback 128-bit digest table when mgTable == null (entry lists < 64)
        private val useFallbackDigest = dedupMirrors && mgTable == null
        private var setCap = if (useFallbackDigest) nextPow2(estimatedEntries * 2).coerceAtMost(32_768) else 0
        private var setMask = setCap - 1
        private var setSize = 0
        private var setBrandPlusOne = if (useFallbackDigest) IntArray(setCap) else EMPTY_INT_ARRAY
        private var setLo = if (useFallbackDigest) LongArray(setCap) else EMPTY_LONG_ARRAY
        private var setHi = if (useFallbackDigest) LongArray(setCap) else EMPTY_LONG_ARRAY

        fun add(e: IrdbRemoteEntry, entryIdx: Int) {
            if (e.isStatefulAcPreset) return
            val brand = e.brand
            val h = brand.hashCode()
            var slot = (h xor (h ushr 16)) and mapMask
            var bId = -1
            while (true) {
                val existing = mapKeys[slot]
                if (existing == null) break
                if (existing === brand || (mapHashes[slot] == h && existing == brand)) {
                    bId = mapIds[slot]
                    break
                }
                slot = (slot + 1) and mapMask
            }
            if (bId < 0) {
                bId = brandCount++
                if (brandCount * 2 >= mapCap) {
                    growBrandMap()
                    slot = (h xor (h ushr 16)) and mapMask
                    while (mapKeys[slot] != null) slot = (slot + 1) and mapMask
                }
                mapKeys[slot] = brand
                mapHashes[slot] = h
                mapIds[slot] = bId
                if (bId >= rawCounts.size) {
                    val newLen = rawCounts.size shl 1
                    brandNames = brandNames.copyOf(newLen)
                    brandLowers = brandLowers.copyOf(newLen)
                    rawCounts = rawCounts.copyOf(newLen)
                    uniqueCounts = uniqueCounts.copyOf(newLen)
                }
                brandNames[bId] = brand
                brandLowers[bId] = e.brandLower
            }
            rawCounts[bId]++
            if (!dedupMirrors) {
                uniqueCounts[bId]++
                return
            }
            val gIds = groupIds
            if (gIds != null) {
                val mg = gIds[entryIdx]
                if (mg < 0) {
                    uniqueCounts[bId]++
                } else {
                    val bIdPlusOne = bId + 1
                    val prev = groupOwner[mg]
                    if (prev == 0) {
                        groupOwner[mg] = bIdPlusOne
                        uniqueCounts[bId]++
                    } else if (prev != bIdPlusOne) {
                        if (prev > 0) {
                            insertMultiBrandGroup(prev, mg)
                            groupOwner[mg] = -1
                        }
                        if (insertMultiBrandGroup(bIdPlusOne, mg)) {
                            uniqueCounts[bId]++
                        }
                    }
                }
            } else if (!IrdbMirrorDigest.ensureMirrorDigest(e) ||
                insertBrandDigest(bId + 1, e.mirrorDigestLo, e.mirrorDigestHi)
            ) {
                uniqueCounts[bId]++
            }
        }

        private fun insertMultiBrandGroup(bIdPlusOne: Int, mg: Int): Boolean {
            val key = (bIdPlusOne.toLong() shl 32) or (mg.toLong() and 0xFFFFFFFFL)
            if (multiCap == 0) {
                multiCap = 256
                multiMask = 255
                multiKeys = LongArray(256)
            } else if ((multiSize + 1) * 2 >= multiCap) {
                val newCap = multiCap shl 1
                val newMask = newCap - 1
                val nKeys = LongArray(newCap)
                for (s in 0 until multiCap) {
                    val k = multiKeys[s]
                    if (k != 0L) {
                        var ns = (k xor (k ushr 32)).toInt() * -1640531527 ushr 16 and newMask
                        while (nKeys[ns] != 0L) ns = (ns + 1) and newMask
                        nKeys[ns] = k
                    }
                }
                multiCap = newCap
                multiMask = newMask
                multiKeys = nKeys
            }
            var slot = (key xor (key ushr 32)).toInt() * -1640531527 ushr 16 and multiMask
            while (true) {
                val cur = multiKeys[slot]
                if (cur == 0L) {
                    multiKeys[slot] = key
                    multiSize++
                    return true
                }
                if (cur == key) return false
                slot = (slot + 1) and multiMask
            }
        }

        private fun growBrandMap() {
            val newCap = mapCap shl 1
            val newMask = newCap - 1
            val nKeys = arrayOfNulls<String>(newCap)
            val nHashes = IntArray(newCap)
            val nIds = IntArray(newCap)
            for (s in 0 until mapCap) {
                val k = mapKeys[s] ?: continue
                val h = mapHashes[s]
                var slot = (h xor (h ushr 16)) and newMask
                while (nKeys[slot] != null) slot = (slot + 1) and newMask
                nKeys[slot] = k
                nHashes[slot] = h
                nIds[slot] = mapIds[s]
            }
            mapCap = newCap
            mapMask = newMask
            mapKeys = nKeys
            mapHashes = nHashes
            mapIds = nIds
        }

        private fun insertBrandDigest(bIdPlusOne: Int, lo: Long, hi: Long): Boolean {
            if ((setSize + 1) * 2 >= setCap) {
                val newCap = setCap shl 1
                val newMask = newCap - 1
                val nBrand = IntArray(newCap)
                val nLo = LongArray(newCap)
                val nHi = LongArray(newCap)
                for (s in 0 until setCap) {
                    val oldB = setBrandPlusOne[s]
                    if (oldB != 0) {
                        val oLo = setLo[s]
                        val oHi = setHi[s]
                        var slot = (oLo xor (oLo ushr 32) xor oHi xor (oldB.toLong() * 0x9E3779B9L)).toInt() and newMask
                        while (nBrand[slot] != 0) slot = (slot + 1) and newMask
                        nBrand[slot] = oldB
                        nLo[slot] = oLo
                        nHi[slot] = oHi
                    }
                }
                setCap = newCap
                setMask = newMask
                setBrandPlusOne = nBrand
                setLo = nLo
                setHi = nHi
            }
            var slot = (lo xor (lo ushr 32) xor hi xor (bIdPlusOne.toLong() * 0x9E3779B9L)).toInt() and setMask
            while (true) {
                val curB = setBrandPlusOne[slot]
                if (curB == 0) {
                    setBrandPlusOne[slot] = bIdPlusOne
                    setLo[slot] = lo
                    setHi[slot] = hi
                    setSize++
                    return true
                }
                if (curB == bIdPlusOne && setLo[slot] == lo && setHi[slot] == hi) return false
                slot = (slot + 1) and setMask
            }
        }

        fun finish(): List<CatalogBrandSummary> {
            val n = brandCount
            if (n == 0) return emptyList()
            val order = IntArray(n) { it }
            sortBrandOrder(order, 0, n - 1)
            val out = ArrayList<CatalogBrandSummary>(n)
            for (i in 0 until n) {
                val bId = order[i]
                out.add(CatalogBrandSummary(brandNames[bId]!!, uniqueCounts[bId], rawCounts[bId], false))
            }
            return out
        }

        private fun compareBrandIds(a: Int, b: Int): Int {
            val ucA = uniqueCounts[a]
            val ucB = uniqueCounts[b]
            if (ucA != ucB) return if (ucA > ucB) -1 else 1
            val cmp = brandLowers[a]!!.compareTo(brandLowers[b]!!)
            return if (cmp != 0) cmp else a - b
        }

        private fun sortBrandOrder(order: IntArray, lo0: Int, hi0: Int) {
            var lo = lo0
            var hi = hi0
            while (hi - lo > 16) {
                val mid = (lo + hi) ushr 1
                if (compareBrandIds(order[mid], order[lo]) < 0) swap(order, lo, mid)
                if (compareBrandIds(order[hi], order[lo]) < 0) swap(order, lo, hi)
                if (compareBrandIds(order[hi], order[mid]) < 0) swap(order, mid, hi)
                val pivot = order[mid]
                var i = lo
                var j = hi
                while (i <= j) {
                    while (compareBrandIds(order[i], pivot) < 0) i++
                    while (compareBrandIds(order[j], pivot) > 0) j--
                    if (i <= j) {
                        swap(order, i, j)
                        i++
                        j--
                    }
                }
                if (j - lo < hi - i) {
                    if (lo < j) sortBrandOrder(order, lo, j)
                    lo = i
                } else {
                    if (i < hi) sortBrandOrder(order, i, hi)
                    hi = j
                }
            }
            for (i in lo + 1..hi) {
                val key = order[i]
                var j = i - 1
                while (j >= lo && compareBrandIds(key, order[j]) < 0) {
                    order[j + 1] = order[j]
                    j--
                }
                order[j + 1] = key
            }
        }

        private fun swap(arr: IntArray, i: Int, j: Int) {
            val t = arr[i]
            arr[i] = arr[j]
            arr[j] = t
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

        val mgTable = if (dedupMirrors && lookup != null) lookup.mirrorGroupTable(effectiveIncludeConverted) else null
        val estimatedEntries = when {
            lookup != null && catFilter != null -> lookup.entriesForCategory(catFilter).size
            lookup != null && sourceId != null -> lookup.entriesForSource(sourceId).size
            else -> entries.size
        }
        val agg = BrandAggregator(estimatedEntries, dedupMirrors, mgTable)

        if (lookup != null && catFilter != null) {
            val arr = lookup.entriesForCategory(catFilter)
            for (k in arr.indices) {
                val idx = arr[k]
                val e = entries[idx]
                if (sourceId != null && e.sourceId != sourceId) continue
                if (effectiveIncludeConverted || !e.isConverted) agg.add(e, idx)
            }
        } else if (lookup != null && catGroup != null) {
            for (c in catGroup) {
                val arr = lookup.entriesForCategory(c)
                for (k in arr.indices) {
                    val idx = arr[k]
                    val e = entries[idx]
                    if (sourceId != null && e.sourceId != sourceId) continue
                    if (effectiveIncludeConverted || !e.isConverted) agg.add(e, idx)
                }
            }
        } else if (lookup != null && sourceId != null) {
            val arr = lookup.entriesForSource(sourceId)
            for (k in arr.indices) {
                val idx = arr[k]
                val e = entries[idx]
                if (!effectiveIncludeConverted && e.isConverted) continue
                agg.add(e, idx)
            }
        } else {
            for (i in entries.indices) {
                val e = entries[i]
                if (sourceId != null && e.sourceId != sourceId) continue
                if (!effectiveIncludeConverted && e.isConverted) continue
                if (catFilter != null && e.category != catFilter) continue
                if (catGroup != null && e.category !in catGroup) continue
                agg.add(e, i)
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
                    if (hits > 0) topSize = offerSibling(entries, topIdx, topOverlap, topSize, kCap, idx, entry, hits)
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
