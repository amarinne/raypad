package com.ez.flipperremote.catalog

import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Compact, lazy, data-oriented inverted index attached to a parsed catalog entry list.
 *
 * Each sub-index is built on first demand using flat primitive arrays so cold startup/parse
 * pays zero overhead and total retained memory stays compact.
 */
internal class CatalogLookupIndex private constructor(
    private val entries: List<IrdbRemoteEntry>,
) {
    internal class SortedCategoryTable(
        val names: Array<String>,
        val postings: Array<IntArray>,
        val isConverted: BooleanArray,
        val entryCatIndex: ShortArray,
    )

    internal class MirrorGroupTable(
        val groupIds: IntArray,
        val groupCount: Int,
    )

    internal class CachedEmptySearch(
        val items: List<CatalogDisplayItem>,
        val totalMatchedCount: Int,
        val excludedConvertedCount: Int,
        val computedLimit: Int,
    )

    @Volatile
    private var _categoryIndex: HashMap<String, IntArray>? = null

    @Volatile
    private var _sortedCategories: SortedCategoryTable? = null

    @Volatile
    private var _sourceIndex: HashMap<Int, IntArray>? = null

    @Volatile
    private var _nonConvertedMirrorGroups: MirrorGroupTable? = null

    @Volatile
    private var _fullMirrorGroups: MirrorGroupTable? = null

    @Volatile
    private var _brandIndex: HashMap<String, IntArray>? = null

    @Volatile
    private var _paIndex: HashMap<String, IntArray>? = null

    @Volatile
    private var _protoIndex: HashMap<String, IntArray>? = null

    @Volatile
    private var _addrIndex: HashMap<String, IntArray>? = null

    @Volatile
    private var _rawEntryIndices: IntArray? = null

    @Volatile
    private var _rawByEncB: IntArray? = null

    @Volatile
    private var _rawByEncS: IntArray? = null

    @Volatile
    private var _rawByEncM: IntArray? = null

    @Volatile
    private var _rawByEncBuilt: Boolean = false

    @Volatile
    private var _rawPrefilterMasks: LongArray? = null

    @Volatile
    private var _cmdBloom64: LongArray? = null

    @Volatile
    private var _trigramIndex: CatalogTrigramIndex? = null

    @Volatile
    private var _trigramAttempted: Boolean = false

    private val freeTextQueries = AtomicInteger(0)

    // Keyed by (if (includeConverted) 2 else 0) + (if (dedupMirrors) 1 else 0)
    private val cachedEmptySearches = AtomicReferenceArray<CachedEmptySearch?>(4)
    private val cachedDefaultBrands = AtomicReferenceArray<List<CatalogBrandSummary>?>(4)
    private val cachedSimpleEmptySearch = AtomicReference<List<IrdbRemoteEntry>?>(null)

    val entryCount: Int get() = entries.size

    val hasTrigramIndex: Boolean get() = _trigramIndex != null

    fun hasMirrorGroupTable(includeConverted: Boolean): Boolean =
        if (includeConverted) _fullMirrorGroups != null else (_nonConvertedMirrorGroups != null || _fullMirrorGroups != null)

    fun entriesForCategory(category: String): IntArray =
        categoryIndex()[category] ?: EMPTY_INTS

    fun entriesForSource(sourceId: Int): IntArray =
        sourceIndex()[sourceId] ?: EMPTY_INTS

    /**
     * Lazily assigns dense mirror group IDs `0 until groupCount` (or `-1` if an entry has no
     * mirror digest) in a single `IntArray(entries.size)` (~50 KB for 12.7k entries).
     *
     * Because converted categories (`"Converted (...)"`) are disjoint from non-converted
     * categories in `mirrorDigest`, the default `includeConverted = false` table skips all
     * converted entries so cold startup/search never hashes unneeded converted mirrors; calling
     * with `includeConverted = true` extends the table lazily on demand.
     */
    fun mirrorGroupTable(includeConverted: Boolean = true): MirrorGroupTable {
        if (!includeConverted) {
            _nonConvertedMirrorGroups?.let { return it }
            _fullMirrorGroups?.let { return it }
        } else {
            _fullMirrorGroups?.let { return it }
        }
        return synchronized(this) {
            if (!includeConverted) {
                _nonConvertedMirrorGroups?.let { return@synchronized it }
                _fullMirrorGroups?.let { return@synchronized it }
                val built = buildMirrorGroupTable(onlyConverted = false, base = null)
                _nonConvertedMirrorGroups = built
                built
            } else {
                _fullMirrorGroups?.let { return@synchronized it }
                val base = _nonConvertedMirrorGroups
                val built = if (base != null) {
                    buildMirrorGroupTable(onlyConverted = true, base = base)
                } else {
                    buildFullMirrorGroupTable()
                }
                _fullMirrorGroups = built
                built
            }
        }
    }

    private fun buildMirrorGroupTable(
        onlyConverted: Boolean,
        base: MirrorGroupTable?,
    ): MirrorGroupTable {
        val list = entries
        val n = list.size
        val groupIds = base?.groupIds?.copyOf() ?: IntArray(n) { -1 }
        var nextId = base?.groupCount ?: 0
        var cap = 16
        val targetCap = minOf(n, 4096) * 2
        while (cap < targetCap) cap = cap shl 1
        var mask = cap - 1
        var tLo = LongArray(cap)
        var tHi = LongArray(cap)
        var tIdPlusOne = IntArray(cap)
        var tableEntries = 0

        for (i in 0 until n) {
            val e = list[i]
            if (e.isConverted != onlyConverted) continue
            if (!IrdbMirrorDigest.ensureMirrorDigest(e)) continue
            val lo = e.mirrorDigestLo
            val hi = e.mirrorDigestHi
            if ((tableEntries + 1) * 2 >= cap) {
                val newCap = cap shl 1
                val newMask = newCap - 1
                val nLo = LongArray(newCap)
                val nHi = LongArray(newCap)
                val nId = IntArray(newCap)
                for (s in 0 until cap) {
                    val idp = tIdPlusOne[s]
                    if (idp != 0) {
                        val oLo = tLo[s]
                        val oHi = tHi[s]
                        var ns = (oLo xor (oLo ushr 32) xor oHi).toInt() and newMask
                        while (nId[ns] != 0) ns = (ns + 1) and newMask
                        nLo[ns] = oLo
                        nHi[ns] = oHi
                        nId[ns] = idp
                    }
                }
                cap = newCap
                mask = newMask
                tLo = nLo
                tHi = nHi
                tIdPlusOne = nId
            }
            var slot = (lo xor (lo ushr 32) xor hi).toInt() and mask
            while (true) {
                val cur = tIdPlusOne[slot]
                if (cur == 0) {
                    val assigned = nextId++
                    tIdPlusOne[slot] = assigned + 1
                    tLo[slot] = lo
                    tHi[slot] = hi
                    tableEntries++
                    groupIds[i] = assigned
                    break
                }
                if (tLo[slot] == lo && tHi[slot] == hi) {
                    groupIds[i] = cur - 1
                    break
                }
                slot = (slot + 1) and mask
            }
        }
        return MirrorGroupTable(groupIds, nextId)
    }

    private fun buildFullMirrorGroupTable(): MirrorGroupTable {
        val list = entries
        val n = list.size
        val groupIds = IntArray(n) { -1 }
        var cap = 16
        val targetCap = minOf(n, 4096) * 2
        while (cap < targetCap) cap = cap shl 1
        var mask = cap - 1
        var tLo = LongArray(cap)
        var tHi = LongArray(cap)
        var tIdPlusOne = IntArray(cap)
        var nextId = 0

        for (i in 0 until n) {
            val e = list[i]
            if (!IrdbMirrorDigest.ensureMirrorDigest(e)) continue
            val lo = e.mirrorDigestLo
            val hi = e.mirrorDigestHi
            if ((nextId + 1) * 2 >= cap) {
                val newCap = cap shl 1
                val newMask = newCap - 1
                val nLo = LongArray(newCap)
                val nHi = LongArray(newCap)
                val nId = IntArray(newCap)
                for (s in 0 until cap) {
                    val idp = tIdPlusOne[s]
                    if (idp != 0) {
                        val oLo = tLo[s]
                        val oHi = tHi[s]
                        var ns = (oLo xor (oLo ushr 32) xor oHi).toInt() and newMask
                        while (nId[ns] != 0) ns = (ns + 1) and newMask
                        nLo[ns] = oLo
                        nHi[ns] = oHi
                        nId[ns] = idp
                    }
                }
                cap = newCap
                mask = newMask
                tLo = nLo
                tHi = nHi
                tIdPlusOne = nId
            }
            var slot = (lo xor (lo ushr 32) xor hi).toInt() and mask
            while (true) {
                val cur = tIdPlusOne[slot]
                if (cur == 0) {
                    val assigned = nextId++
                    tIdPlusOne[slot] = assigned + 1
                    tLo[slot] = lo
                    tHi[slot] = hi
                    groupIds[i] = assigned
                    break
                }
                if (tLo[slot] == lo && tHi[slot] == hi) {
                    groupIds[i] = cur - 1
                    break
                }
                slot = (slot + 1) and mask
            }
        }
        return MirrorGroupTable(groupIds, nextId)
    }

    fun sortedCategories(curatedOrder: Map<String, Int>): SortedCategoryTable {
        _sortedCategories?.let { return it }
        return synchronized(this) {
            _sortedCategories?.let { return@synchronized it }
            val catMap = categoryIndex()
            val count = catMap.size
            val list = ArrayList<Pair<String, IntArray>>(count)
            for ((name, arr) in catMap) list.add(name to arr)
            list.sortWith(
                compareBy<Pair<String, IntArray>> { it.first.startsWith("Converted (") }
                    .thenBy { curatedOrder[it.first] ?: Int.MAX_VALUE }
                    .thenByDescending { it.second.size }
                    .thenBy { it.first.lowercase(Locale.ROOT) }
            )
            val names = Array(count) { list[it].first }
            val postings = Array(count) { list[it].second }
            val converted = BooleanArray(count) { list[it].first.startsWith("Converted (") }
            val entryCatIndex = ShortArray(entries.size)
            for (c in 0 until count) {
                val arr = postings[c]
                val cs = c.toShort()
                for (k in arr.indices) {
                    entryCatIndex[arr[k]] = cs
                }
            }
            val table = SortedCategoryTable(names, postings, converted, entryCatIndex)
            _sortedCategories = table
            table
        }
    }

    fun entriesForBrandLower(brandLower: String): IntArray =
        brandIndex()[brandLower] ?: EMPTY_INTS

    fun entriesForPa(normalizedPa: String): IntArray =
        paIndex()[normalizedPa] ?: EMPTY_INTS

    fun entriesForProto(protoUpper: String): IntArray =
        protoIndex()[protoUpper] ?: EMPTY_INTS

    fun entriesForAddr(addrUpper: String): IntArray =
        addrIndex()[addrUpper] ?: EMPTY_INTS

    /**
     * Lazily builds the 3-gram + 2-gram inverted index starting on the 2nd free-text query
     * so cold 1-shot startup/parse searches pay zero index build time while repeated or
     * interactive searches run in sub-millisecond time.
     */
    fun trigramIndexForFreeText(): CatalogTrigramIndex? {
        _trigramIndex?.let { return it }
        if (_trigramAttempted) return null
        if (freeTextQueries.incrementAndGet() < 2) return null
        return synchronized(this) {
            _trigramIndex?.let { return@synchronized it }
            if (_trigramAttempted) return@synchronized null
            val built = CatalogTrigramIndex.build(entries)
            _trigramIndex = built
            _trigramAttempted = true
            built
        }
    }

    fun getCachedEmptySearch(includeConverted: Boolean, dedupMirrors: Boolean, limit: Int): CachedEmptySearch? {
        val slot = (if (includeConverted) 2 else 0) + (if (dedupMirrors) 1 else 0)
        val hit = cachedEmptySearches.get(slot)
        return if (hit != null && hit.computedLimit >= limit) hit else null
    }

    fun putCachedEmptySearch(
        includeConverted: Boolean,
        dedupMirrors: Boolean,
        result: CachedEmptySearch,
    ) {
        val slot = (if (includeConverted) 2 else 0) + (if (dedupMirrors) 1 else 0)
        while (true) {
            val prev = cachedEmptySearches.get(slot)
            if (prev != null && prev.computedLimit >= result.computedLimit) return
            if (cachedEmptySearches.compareAndSet(slot, prev, result)) return
        }
    }

    fun getCachedDefaultBrands(includeConverted: Boolean, dedupMirrors: Boolean): List<CatalogBrandSummary>? {
        val slot = (if (includeConverted) 2 else 0) + (if (dedupMirrors) 1 else 0)
        return cachedDefaultBrands.get(slot)
    }

    fun putCachedDefaultBrands(
        includeConverted: Boolean,
        dedupMirrors: Boolean,
        brands: List<CatalogBrandSummary>,
    ) {
        val slot = (if (includeConverted) 2 else 0) + (if (dedupMirrors) 1 else 0)
        cachedDefaultBrands.set(slot, brands)
    }

    fun getCachedSimpleEmptySearch(limit: Int): List<IrdbRemoteEntry>? {
        val hit = cachedSimpleEmptySearch.get()
        return if (hit != null && hit.size >= limit) hit else null
    }

    fun putCachedSimpleEmptySearch(list: List<IrdbRemoteEntry>) {
        while (true) {
            val prev = cachedSimpleEmptySearch.get()
            if (prev != null && prev.size >= list.size) return
            if (cachedSimpleEmptySearch.compareAndSet(prev, list)) return
        }
    }

    fun rawEntryIndices(): IntArray {
        _rawEntryIndices?.let { return it }
        return synchronized(this) {
            _rawEntryIndices?.let { return@synchronized it }
            val list = entries
            var count = 0
            for (i in list.indices) {
                if (list[i].hasRawSignatures) count++
            }
            val arr = IntArray(count)
            var out = 0
            for (i in list.indices) {
                if (list[i].hasRawSignatures) arr[out++] = i
            }
            _rawEntryIndices = arr
            arr
        }
    }

    fun rawEntriesForEnc(enc: Char): IntArray {
        if (!_rawByEncBuilt) buildRawByEnc()
        return when (enc) {
            'B' -> _rawByEncB ?: EMPTY_INTS
            'S' -> _rawByEncS ?: EMPTY_INTS
            'M' -> _rawByEncM ?: EMPTY_INTS
            else -> rawEntryIndices()
        }
    }

    /**
     * Lazy 64-bit raw waveform prefilter mask per entry (bits 0..39 = bitCount/4 buckets,
     * bit 40 = hdrMark100==0, bits 41..63 = hdrMark100>0 buckets of width 8).
     * Built directly from compact `rawSigTokens` without allocating `RawWaveformSignature` objects.
     */
    fun rawPrefilterMasks(): LongArray {
        _rawPrefilterMasks?.let { return it }
        return synchronized(this) {
            _rawPrefilterMasks?.let { return@synchronized it }
            val list = entries
            val masks = LongArray(list.size)
            val allRaw = rawEntryIndices()
            for (k in allRaw.indices) {
                val idx = allRaw[k]
                val toks = list[idx].rawSigTokens
                var m = 0L
                for (j in toks.indices) {
                    m = m or rawTokenPrefilterMask(toks[j])
                }
                masks[idx] = m
            }
            _rawPrefilterMasks = masks
            masks
        }
    }

    /**
     * Lazy 64-bit command-byte Bloom mask per entry (~100 KB for 12,737 entries).
     * Allows O(1) rejection of entries that cannot contain a queried 1-byte or 2-byte parsed command.
     */
    fun cmdBloomMasks(): LongArray {
        _cmdBloom64?.let { return it }
        return synchronized(this) {
            _cmdBloom64?.let { return@synchronized it }
            val list = entries
            val masks = LongArray(list.size)
            for (i in list.indices) {
                val groups = list[i].commandGroups
                if (groups.isEmpty()) continue
                var m = 0L
                for (g in groups.indices) {
                    m = m or groups[g].computeCmdBloom64()
                }
                masks[i] = m
            }
            _cmdBloom64 = masks
            masks
        }
    }

    private fun buildRawByEnc() {
        synchronized(this) {
            if (_rawByEncBuilt) return
            val allRaw = rawEntryIndices()
            val list = entries
            val bB = IntArrayBuilder()
            val bS = IntArrayBuilder()
            val bM = IntArrayBuilder()
            for (k in allRaw.indices) {
                val idx = allRaw[k]
                val toks = list[idx].rawSigTokens
                var hasB = false
                var hasS = false
                var hasM = false
                for (j in toks.indices) {
                    val t = toks[j]
                    if (t.isNotEmpty()) {
                        when (t[0]) {
                            'B' -> hasB = true
                            'S' -> hasS = true
                            'M' -> hasM = true
                        }
                    }
                }
                if (hasB) bB.addUniqueSorted(idx)
                if (hasS) bS.addUniqueSorted(idx)
                if (hasM) bM.addUniqueSorted(idx)
            }
            _rawByEncB = bB.toTrimmedArray()
            _rawByEncS = bS.toTrimmedArray()
            _rawByEncM = bM.toTrimmedArray()
            _rawByEncBuilt = true
        }
    }

    /**
     * Returns posting lists for all `protocol:address` keys compatible with [pk] under strict
     * NEC/NECEXT rules (1..3 O(1) map lookups).
     */
    fun postingListsForCompatiblePa(pk: ParsedCommandKey): List<IntArray> {
        val map = paIndex()
        val exact = map[pk.protocolAddress]
        if (!pk.isNecFamily || pk.addressHex.length < 4) {
            return if (exact != null) listOf(exact) else emptyList()
        }
        val b0 = pk.necAddrByte0Value
        if (b0 < 0) return if (exact != null) listOf(exact) else emptyList()
        val b0Hex = pk.addressHex.substring(0, 2)
        val out = ArrayList<IntArray>(3)
        if (exact != null) out.add(exact)
        if (pk.protocol == "NEC") {
            map["NECEXT:${b0Hex}000000"]?.let(out::add)
            val invHex = byteToHexUpper(b0 xor 0xFF)
            if (invHex != "00") {
                map["NECEXT:${b0Hex}${invHex}0000"]?.let(out::add)
            }
        } else {
            val b1 = pk.necAddrByte1Value
            val inv = b0 xor 0xFF
            if (b1 == 0) {
                map["NEC:${b0Hex}000000"]?.let(out::add)
                val invHex = byteToHexUpper(inv)
                if (invHex != "00") {
                    map["NECEXT:${b0Hex}${invHex}0000"]?.let(out::add)
                }
            } else if (b1 == inv) {
                map["NEC:${b0Hex}000000"]?.let(out::add)
                map["NECEXT:${b0Hex}000000"]?.let(out::add)
            }
        }
        return out
    }

    private fun categoryIndex(): HashMap<String, IntArray> {
        _categoryIndex?.let { return it }
        return synchronized(this) {
            _categoryIndex?.let { return@synchronized it }
            val list = entries
            val counts = HashMap<String, IntArray>(64)
            for (i in list.indices) {
                val cat = list[i].category
                val c = counts[cat] ?: IntArray(1).also { counts[cat] = it }
                c[0]++
            }
            val map = HashMap<String, IntArray>(counts.size * 2)
            val offsets = HashMap<String, IntArray>(counts.size * 2)
            for ((cat, c) in counts) {
                map[cat] = IntArray(c[0])
                offsets[cat] = IntArray(1)
            }
            for (i in list.indices) {
                val cat = list[i].category
                val arr = map[cat]!!
                val off = offsets[cat]!!
                arr[off[0]++] = i
            }
            _categoryIndex = map
            map
        }
    }

    private fun sourceIndex(): HashMap<Int, IntArray> {
        _sourceIndex?.let { return it }
        return synchronized(this) {
            _sourceIndex?.let { return@synchronized it }
            val list = entries
            val counts = HashMap<Int, IntArray>(8)
            for (i in list.indices) {
                val sid = list[i].sourceId
                val c = counts[sid] ?: IntArray(1).also { counts[sid] = it }
                c[0]++
            }
            val map = HashMap<Int, IntArray>(counts.size * 2)
            val offsets = HashMap<Int, IntArray>(counts.size * 2)
            for ((sid, c) in counts) {
                map[sid] = IntArray(c[0])
                offsets[sid] = IntArray(1)
            }
            for (i in list.indices) {
                val sid = list[i].sourceId
                val arr = map[sid]!!
                val off = offsets[sid]!!
                arr[off[0]++] = i
            }
            _sourceIndex = map
            map
        }
    }

    private fun brandIndex(): HashMap<String, IntArray> {
        _brandIndex?.let { return it }
        return synchronized(this) {
            _brandIndex?.let { return@synchronized it }
            val list = entries
            val counts = HashMap<String, IntArray>(2048)
            for (i in list.indices) {
                val b = list[i].brandLower
                val c = counts[b] ?: IntArray(1).also { counts[b] = it }
                c[0]++
            }
            val map = HashMap<String, IntArray>(counts.size * 2)
            val offsets = HashMap<String, IntArray>(counts.size * 2)
            for ((b, c) in counts) {
                map[b] = IntArray(c[0])
                offsets[b] = IntArray(1)
            }
            for (i in list.indices) {
                val b = list[i].brandLower
                val arr = map[b]!!
                val off = offsets[b]!!
                arr[off[0]++] = i
            }
            _brandIndex = map
            map
        }
    }

    private fun paIndex(): HashMap<String, IntArray> {
        _paIndex?.let { return it }
        return synchronized(this) {
            _paIndex?.let { return@synchronized it }
            val builders = HashMap<String, IntArrayBuilder>(2048)
            val list = entries
            for (i in list.indices) {
                val fps = list[i].fingerprints
                if (fps.isEmpty()) continue
                for (j in fps.indices) {
                    val norm = IrdbIndexEngine.normalizeFingerprint(fps[j])
                    if (norm.isEmpty()) continue
                    val b = builders[norm] ?: IntArrayBuilder().also { builders[norm] = it }
                    b.addUniqueSorted(i)
                }
            }
            val map = HashMap<String, IntArray>(builders.size * 2)
            for ((k, b) in builders) {
                map[k] = b.toTrimmedArray()
            }
            _paIndex = map
            map
        }
    }

    private fun protoIndex(): HashMap<String, IntArray> {
        _protoIndex?.let { return it }
        return synchronized(this) {
            _protoIndex?.let { return@synchronized it }
            val builders = HashMap<String, IntArrayBuilder>(32)
            val list = entries
            for (i in list.indices) {
                val fps = list[i].fingerprints
                if (fps.isEmpty()) continue
                for (j in fps.indices) {
                    val fp = fps[j]
                    val colon = fp.indexOf(':')
                    if (colon <= 0) continue
                    val p = asciiUpperTrim(fp, 0, colon)
                    if (p.isEmpty()) continue
                    val b = builders[p] ?: IntArrayBuilder().also { builders[p] = it }
                    b.addUniqueSorted(i)
                }
            }
            val map = HashMap<String, IntArray>(builders.size * 2)
            for ((k, b) in builders) {
                map[k] = b.toTrimmedArray()
            }
            _protoIndex = map
            map
        }
    }

    private fun addrIndex(): HashMap<String, IntArray> {
        _addrIndex?.let { return it }
        return synchronized(this) {
            _addrIndex?.let { return@synchronized it }
            val builders = HashMap<String, IntArrayBuilder>(2048)
            val list = entries
            for (i in list.indices) {
                val fps = list[i].fingerprints
                if (fps.isEmpty()) continue
                for (j in fps.indices) {
                    val fp = fps[j]
                    val colon = fp.indexOf(':')
                    if (colon <= 0 || colon >= fp.lastIndex) continue
                    val a = asciiUpperNoSpaces(fp, colon + 1, fp.length)
                    if (a.isEmpty()) continue
                    val b = builders[a] ?: IntArrayBuilder().also { builders[a] = it }
                    b.addUniqueSorted(i)
                }
            }
            val map = HashMap<String, IntArray>(builders.size * 2)
            for ((k, b) in builders) {
                map[k] = b.toTrimmedArray()
            }
            _addrIndex = map
            map
        }
    }

    private class IntArrayBuilder {
        private var data = IntArray(4)
        private var size = 0

        fun addUniqueSorted(v: Int) {
            if (size > 0 && data[size - 1] == v) return
            if (size == data.size) {
                data = data.copyOf(data.size shl 1)
            }
            data[size++] = v
        }

        fun toTrimmedArray(): IntArray = if (size == data.size) data else data.copyOf(size)
    }

    companion object {
        private const val MIN_INDEX_SIZE = 64
        val EMPTY_INTS = IntArray(0)

        private val HEX_DIGITS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
        )

        private fun byteToHexUpper(v: Int): String =
            String(charArrayOf(HEX_DIGITS[(v ushr 4) and 0xF], HEX_DIGITS[v and 0xF]))

        /**
         * Extracts `(bitCountBucketBit | hdrMarkBucketBit)` directly from a compact raw signature
         * token (`<enc>:<bitCount>:<hdrM>:<hdrS>:...`) with zero allocations.
         */
        internal fun rawTokenPrefilterMask(tok: String): Long {
            val len = tok.length
            if (len < 6 || tok[1] != ':') return -1L
            var i = 2
            var bitCount = 0
            while (i < len) {
                val c = tok[i]
                if (c == ':') break
                val d = c - '0'
                if (d !in 0..9) return -1L
                bitCount = bitCount * 10 + d
                i++
            }
            if (i >= len - 1 || tok[i] != ':') return -1L
            i++
            var hdrM = 0
            var hdrDigits = 0
            while (i < len) {
                val c = tok[i]
                if (c == ':') break
                val d = c - '0'
                if (d !in 0..9) return -1L
                hdrM = hdrM * 10 + d
                hdrDigits++
                i++
            }
            if (hdrDigits == 0) return -1L
            val bitBucket = (bitCount ushr 2).coerceIn(0, 39)
            val hdrBit = if (hdrM == 0) 40 else 41 + ((hdrM - 1) ushr 3).coerceIn(0, 22)
            return (1L shl bitBucket) or (1L shl hdrBit)
        }

        internal fun queryRawBitMask(qBits: Int): Long {
            val minC = maxOf(0, qBits - maxOf(2, (qBits * 12 + 50) / 100) - 1)
            val maxC = ((qBits + 3) * 100) / 88 + 2
            val loB = (minC ushr 2).coerceIn(0, 39)
            val hiB = (maxC ushr 2).coerceIn(0, 39)
            var mask = 0L
            for (b in loB..hiB) mask = mask or (1L shl b)
            return mask
        }

        internal fun queryRawHdrMask(qHdrM: Int): Long {
            if (qHdrM == 0) return 1L shl 40
            val minH = maxOf(1, qHdrM - maxOf(3, (qHdrM ushr 2) + 1) - 1)
            val maxH = ((qHdrM + 3) * 4) / 3 + 2
            val loH = ((minH - 1) ushr 3).coerceIn(0, 22)
            val hiH = ((maxH - 1) ushr 3).coerceIn(0, 22)
            var mask = 0L
            for (h in loH..hiH) mask = mask or (1L shl (41 + h))
            return mask
        }

        private class CacheSlot(
            val listRef: WeakReference<List<IrdbRemoteEntry>>,
            val size: Int,
            val seq: Long,
            val index: CatalogLookupIndex,
        )

        private const val CACHE_SLOTS = 4
        private val cacheLock = Any()
        private val slots = AtomicReferenceArray<CacheSlot?>(CACHE_SLOTS)
        private var cacheSeq = 0L

        fun forEntries(entries: List<IrdbRemoteEntry>): CatalogLookupIndex? {
            if (entries.size < MIN_INDEX_SIZE) return null
            for (i in 0 until CACHE_SLOTS) {
                val s = slots.get(i)
                if (s != null && s.listRef.get() === entries && s.size == entries.size) return s.index
            }
            return synchronized(cacheLock) {
                for (i in 0 until CACHE_SLOTS) {
                    val s = slots.get(i)
                    if (s != null && s.listRef.get() === entries && s.size == entries.size) return@synchronized s.index
                }
                val created = CatalogLookupIndex(entries)
                val newSlot = CacheSlot(WeakReference(entries), entries.size, ++cacheSeq, created)
                val s0 = slots.get(0)
                val s0Live = s0 != null && s0.listRef.get() != null
                if (!s0Live || entries.size >= s0.size) {
                    if (s0Live) {
                        val secondaryVictim = pickSecondaryVictim()
                        slots.set(secondaryVictim, s0)
                    }
                    slots.set(0, newSlot)
                } else {
                    val secondaryVictim = pickSecondaryVictim()
                    slots.set(secondaryVictim, newSlot)
                }
                created
            }
        }

        private fun pickSecondaryVictim(): Int {
            var victim = 1
            var oldestSeq = Long.MAX_VALUE
            for (i in 1 until CACHE_SLOTS) {
                val s = slots.get(i)
                if (s == null || s.listRef.get() == null) return i
                if (s.seq < oldestSeq) {
                    oldestSeq = s.seq
                    victim = i
                }
            }
            return victim
        }

        private fun asciiUpperTrim(s: String, start: Int, end: Int): String {
            var a = start
            var b = end
            while (a < b && s[a].isWhitespace()) a++
            while (b > a && s[b - 1].isWhitespace()) b--
            if (a >= b) return ""
            var needsCopy = (a != 0 || b != s.length)
            for (i in a until b) {
                val c = s[i]
                if (c in 'a'..'z' || c.code >= 128) {
                    needsCopy = true
                    break
                }
            }
            if (!needsCopy) return s
            val chars = CharArray(b - a)
            for (i in a until b) {
                val c = s[i]
                if (c.code >= 128) return s.substring(a, b).uppercase(Locale.ROOT)
                chars[i - a] = if (c in 'a'..'z') (c.code - 32).toChar() else c
            }
            return String(chars)
        }

        private fun asciiUpperNoSpaces(s: String, start: Int, end: Int): String {
            var outLen = 0
            var clean = (start == 0 && end == s.length)
            for (i in start until end) {
                val c = s[i]
                if (c == ' ') {
                    clean = false
                } else {
                    if (c in 'a'..'z' || c.code >= 128) clean = false
                    outLen++
                }
            }
            if (outLen == 0) return ""
            if (clean) return s
            val chars = CharArray(outLen)
            var out = 0
            for (i in start until end) {
                val c = s[i]
                if (c == ' ') continue
                if (c.code >= 128) return s.substring(start, end).replace(" ", "").uppercase(Locale.ROOT)
                chars[out++] = if (c in 'a'..'z') (c.code - 32).toChar() else c
            }
            return String(chars)
        }
    }
}
