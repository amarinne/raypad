package com.ez.flipperremote.catalog

import java.util.Locale

/**
 * Compact CSR 3-gram + direct-mapped 2-gram inverted index over catalog entries.
 *
 * Uses flat primitive `ShortArray` posting lists (when `entries.size <= 32767`) so total
 * memory stays ~4.8 MB. Single-token queries return a zero-copy `ShortArray` slice directly
 * without allocating or copying candidate arrays on the hot path.
 */
internal class CatalogTrigramIndex private constructor(
    private val entryCount: Int,
    private val g3Keys: IntArray,
    private val g3Offsets: IntArray,
    private val g3Lengths: IntArray,
    private val g3Shift: Int,
    private val g3Mask: Int,
    private val g3Postings: ShortArray,
    private val g2Offsets: IntArray,
    private val g2Lengths: IntArray,
    private val g2Postings: ShortArray,
) {
    internal class ShortSliceResult {
        var postings: ShortArray? = null
        var offset: Int = 0
        var length: Int = 0
    }

    private class Slice(
        val postings: ShortArray,
        val offset: Int,
        val length: Int,
    )

    private class TokenConstraint(
        val slices: Array<Slice>,
        val totalLen: Int,
    )

    /**
     * Zero-copy candidate slice lookup for a single non-aliased token with no preFilter.
     *
     * Returns:
     * - `-1` if [tok] is aliased or unindexed (len < 2, non-ASCII, or contains '\n')
     * - `0` if [tok] is guaranteed to match 0 entries
     * - `> 0` candidate count with [outSlice] populated to point directly into `g2Postings` / `g3Postings`.
     */
    fun findSingleTokenSlice(
        tok: String,
        aliasLookup: (String) -> List<String>?,
        outSlice: ShortSliceResult,
    ): Int {
        if (aliasLookup(tok) != null) return -1
        val len = tok.length
        if (len < 2) return -1
        for (i in 0 until len) {
            val c = tok[i].code
            if (c < 1 || c >= 128 || c == '\n'.code) return -1
        }
        if (len == 2) {
            val k2 = (tok[0].code shl 7) or tok[1].code
            val pLen = g2Lengths[k2]
            if (pLen == 0) return 0
            outSlice.postings = g2Postings
            outSlice.offset = g2Offsets[k2]
            outSlice.length = pLen
            return pLen
        }
        var bestOff = 0
        var bestLen = Int.MAX_VALUE
        val keys = g3Keys
        val shift = g3Shift
        val mask = g3Mask
        for (i in 0..len - 3) {
            val k3 = (tok[i].code shl 16) or (tok[i + 1].code shl 8) or tok[i + 2].code
            var slot = (k3 * FIB_MULT) ushr shift
            var foundLen = 0
            var foundOff = 0
            while (true) {
                val existing = keys[slot]
                if (existing == 0) break
                if (existing == k3) {
                    foundLen = g3Lengths[slot]
                    foundOff = g3Offsets[slot]
                    break
                }
                slot = (slot + 1) and mask
            }
            if (foundLen == 0) return 0
            if (foundLen < bestLen) {
                bestLen = foundLen
                bestOff = foundOff
                if (bestLen <= 8) break
            }
        }
        if (bestLen == Int.MAX_VALUE) return 0
        outSlice.postings = g3Postings
        outSlice.offset = bestOff
        outSlice.length = bestLen
        return bestLen
    }

    fun findCandidates(
        tokens: List<String>,
        aliasLookup: (String) -> List<String>?,
        preFilter: IntArray? = null,
    ): IntArray? {
        if (tokens.isEmpty()) return preFilter
        if (tokens.size == 1) {
            val tok = tokens[0]
            if (aliasLookup(tok) == null) {
                return findSingleTokenCandidates(tok, preFilter)
            }
        }
        val constraints = ArrayList<TokenConstraint>(tokens.size)
        for (tIdx in tokens.indices) {
            val tok = tokens[tIdx]
            val aliases = aliasLookup(tok)
            if (aliases == null) {
                val sl = lookupBestSlice(tok)
                if (sl === EMPTY_SLICE) return CatalogLookupIndex.EMPTY_INTS
                if (sl != null) {
                    constraints.add(TokenConstraint(arrayOf(sl), sl.length))
                }
            } else {
                val first = lookupBestSlice(tok)
                if (first == null) continue // unindexed variant -> cannot restrict by this token
                val list = ArrayList<Slice>(aliases.size + 1)
                var sum = 0
                if (first !== EMPTY_SLICE) {
                    list.add(first)
                    sum += first.length
                }
                var unindexed = false
                for (aIdx in aliases.indices) {
                    val alt = lookupBestSlice(aliases[aIdx])
                    if (alt == null) {
                        unindexed = true
                        break
                    }
                    if (alt !== EMPTY_SLICE) {
                        list.add(alt)
                        sum += alt.length
                    }
                }
                if (unindexed) continue
                if (list.isEmpty()) return CatalogLookupIndex.EMPTY_INTS
                constraints.add(TokenConstraint(list.toTypedArray(), sum))
            }
        }

        if (constraints.isEmpty()) return preFilter

        // Pick smallest driver (either preFilter or smallest token constraint)
        var bestConstraintIdx = -1
        var bestSize = preFilter?.size ?: Int.MAX_VALUE
        for (i in constraints.indices) {
            val sz = constraints[i].totalLen
            if (sz < bestSize) {
                bestSize = sz
                bestConstraintIdx = i
            }
        }

        var current: IntArray
        var curLen: Int
        if (bestConstraintIdx < 0 && preFilter != null) {
            current = preFilter.copyOf()
            curLen = current.size
        } else {
            val driver = constraints[bestConstraintIdx]
            current = materializeConstraint(driver)
            curLen = current.size
            if (preFilter != null && curLen > 0) {
                curLen = intersectWithIntArray(current, curLen, preFilter)
            }
        }

        if (curLen == 0) return CatalogLookupIndex.EMPTY_INTS

        for (i in constraints.indices) {
            if (i == bestConstraintIdx) continue
            curLen = intersectWithConstraint(current, curLen, constraints[i])
            if (curLen == 0) return CatalogLookupIndex.EMPTY_INTS
        }

        return if (curLen == current.size) current else current.copyOf(curLen)
    }

    private fun findSingleTokenCandidates(tok: String, preFilter: IntArray?): IntArray? {
        val len = tok.length
        if (len < 2) return preFilter
        for (i in 0 until len) {
            val c = tok[i].code
            if (c < 1 || c >= 128 || c == '\n'.code) return preFilter
        }
        val arr: ShortArray
        val off1: Int
        val len1: Int
        if (len == 2) {
            val k2 = (tok[0].code shl 7) or tok[1].code
            len1 = g2Lengths[k2]
            if (len1 == 0) return CatalogLookupIndex.EMPTY_INTS
            off1 = g2Offsets[k2]
            arr = g2Postings
        } else {
            var b1Off = 0
            var b1Len = Int.MAX_VALUE
            val keys = g3Keys
            val shift = g3Shift
            val mask = g3Mask
            for (i in 0..len - 3) {
                val k3 = (tok[i].code shl 16) or (tok[i + 1].code shl 8) or tok[i + 2].code
                var slot = (k3 * FIB_MULT) ushr shift
                var foundLen = 0
                var foundOff = 0
                while (true) {
                    val existing = keys[slot]
                    if (existing == 0) break
                    if (existing == k3) {
                        foundLen = g3Lengths[slot]
                        foundOff = g3Offsets[slot]
                        break
                    }
                    slot = (slot + 1) and mask
                }
                if (foundLen == 0) return CatalogLookupIndex.EMPTY_INTS
                if (foundLen < b1Len) {
                    b1Len = foundLen
                    b1Off = foundOff
                    if (b1Len <= 8) break
                }
            }
            if (b1Len == Int.MAX_VALUE) return CatalogLookupIndex.EMPTY_INTS
            arr = g3Postings
            off1 = b1Off
            len1 = b1Len
        }

        if (preFilter == null) {
            val out = IntArray(len1)
            for (i in 0 until len1) out[i] = arr[off1 + i].toInt()
            return out
        }

        val current: IntArray
        val curLen: Int
        if (preFilter.size <= len1) {
            current = preFilter.copyOf()
            curLen = intersectWithSlice(current, current.size, arr, off1, off1 + len1)
        } else {
            current = IntArray(len1)
            for (i in 0 until len1) current[i] = arr[off1 + i].toInt()
            curLen = intersectWithIntArray(current, len1, preFilter)
        }
        if (curLen == 0) return CatalogLookupIndex.EMPTY_INTS
        return if (curLen == current.size) current else current.copyOf(curLen)
    }

    /**
     * Returns:
     * - `null` if [tok] cannot be indexed (len < 2, contains '\n', or non-ASCII char)
     * - `EMPTY_SLICE` if [tok] is guaranteed to match 0 entries
     * - smallest `Slice` otherwise.
     */
    private fun lookupBestSlice(tok: String): Slice? {
        val len = tok.length
        if (len < 2) return null
        for (i in 0 until len) {
            val c = tok[i].code
            if (c < 1 || c >= 128 || c == '\n'.code) return null
        }
        if (len == 2) {
            val k2 = (tok[0].code shl 7) or tok[1].code
            val pLen = g2Lengths[k2]
            if (pLen == 0) return EMPTY_SLICE
            return Slice(g2Postings, g2Offsets[k2], pLen)
        }
        var bestOff = 0
        var bestLen = Int.MAX_VALUE
        val keys = g3Keys
        val shift = g3Shift
        val mask = g3Mask
        for (i in 0..len - 3) {
            val k3 = (tok[i].code shl 16) or (tok[i + 1].code shl 8) or tok[i + 2].code
            var slot = (k3 * FIB_MULT) ushr shift
            var foundLen = 0
            var foundOff = 0
            while (true) {
                val existing = keys[slot]
                if (existing == 0) break
                if (existing == k3) {
                    foundLen = g3Lengths[slot]
                    foundOff = g3Offsets[slot]
                    break
                }
                slot = (slot + 1) and mask
            }
            if (foundLen == 0) return EMPTY_SLICE
            if (foundLen < bestLen) {
                bestLen = foundLen
                bestOff = foundOff
                if (bestLen <= 8) break
            }
        }
        if (bestLen == Int.MAX_VALUE) return EMPTY_SLICE
        return Slice(g3Postings, bestOff, bestLen)
    }

    private fun materializeConstraint(c: TokenConstraint): IntArray {
        val slices = c.slices
        if (slices.size == 1) {
            val sl = slices[0]
            val arr = sl.postings
            val off = sl.offset
            val len = sl.length
            val out = IntArray(len)
            for (i in 0 until len) out[i] = arr[off + i].toInt()
            return out
        }
        if (slices.size == 2) {
            val s0 = slices[0]
            val s1 = slices[1]
            val a0 = s0.postings
            val a1 = s1.postings
            var p0 = s0.offset
            val e0 = p0 + s0.length
            var p1 = s1.offset
            val e1 = p1 + s1.length
            val out = IntArray(s0.length + s1.length)
            var outLen = 0
            while (p0 < e0 && p1 < e1) {
                val v0 = a0[p0].toInt()
                val v1 = a1[p1].toInt()
                if (v0 < v1) {
                    out[outLen++] = v0; p0++
                } else if (v1 < v0) {
                    out[outLen++] = v1; p1++
                } else {
                    out[outLen++] = v0; p0++; p1++
                }
            }
            while (p0 < e0) out[outLen++] = a0[p0++].toInt()
            while (p1 < e1) out[outLen++] = a1[p1++].toInt()
            return if (outLen == out.size) out else out.copyOf(outLen)
        }
        // Merge k sorted ShortArray slices into a deduplicated sorted IntArray
        val k = slices.size
        val cursors = IntArray(k) { slices[it].offset }
        val ends = IntArray(k) { slices[it].offset + slices[it].length }
        val out = IntArray(c.totalLen)
        var outLen = 0
        var lastAdded = -1
        while (true) {
            var minVal = Int.MAX_VALUE
            var minIdx = -1
            for (i in 0 until k) {
                val p = cursors[i]
                if (p < ends[i]) {
                    val v = slices[i].postings[p].toInt()
                    if (v < minVal) {
                        minVal = v
                        minIdx = i
                    }
                }
            }
            if (minIdx < 0) break
            cursors[minIdx]++
            if (minVal != lastAdded) {
                out[outLen++] = minVal
                lastAdded = minVal
            }
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }

    private fun intersectWithConstraint(current: IntArray, curLen: Int, c: TokenConstraint): Int {
        val slices = c.slices
        if (slices.size == 1) {
            val sl = slices[0]
            return intersectWithSlice(current, curLen, sl.postings, sl.offset, sl.offset + sl.length)
        }
        val k = slices.size
        val lows = IntArray(k) { slices[it].offset }
        val ends = IntArray(k) { slices[it].offset + slices[it].length }
        var out = 0
        for (i in 0 until curLen) {
            val target = current[i]
            var matched = false
            for (s in 0 until k) {
                val end = ends[s]
                val lo = lows[s]
                if (lo >= end) continue
                val arr = slices[s].postings
                val pos = gallopLowerBoundShort(arr, lo, end, target)
                lows[s] = pos
                if (pos < end && arr[pos].toInt() == target) {
                    matched = true
                    break
                }
            }
            if (matched) current[out++] = target
        }
        return out
    }

    private fun intersectWithSlice(
        current: IntArray,
        curLen: Int,
        arr: ShortArray,
        start: Int,
        end: Int,
    ): Int {
        var out = 0
        var lo = start
        for (i in 0 until curLen) {
            val target = current[i]
            if (lo >= end) break
            val pos = gallopLowerBoundShort(arr, lo, end, target)
            lo = pos
            if (pos < end && arr[pos].toInt() == target) {
                current[out++] = target
                lo = pos + 1
            }
        }
        return out
    }

    private fun intersectWithIntArray(current: IntArray, curLen: Int, sorted: IntArray): Int {
        var out = 0
        var lo = 0
        val end = sorted.size
        for (i in 0 until curLen) {
            val target = current[i]
            if (lo >= end) break
            val pos = gallopLowerBoundInt(sorted, lo, end, target)
            lo = pos
            if (pos < end && sorted[pos] == target) {
                current[out++] = target
                lo = pos + 1
            }
        }
        return out
    }

    companion object {
        private const val FIB_MULT = -1640531527 // 0x9E3779B9
        private const val G2_TABLE_SIZE = 128 * 128 // 16384
        private val EMPTY_SLICE = Slice(ShortArray(0), 0, 0)

        private fun gallopLowerBoundShort(arr: ShortArray, from: Int, to: Int, target: Int): Int {
            if (from >= to) return to
            if (arr[from].toInt() >= target) return from
            var step = 1
            var lo = from
            var hi = from + 1
            while (hi < to && arr[hi].toInt() < target) {
                lo = hi
                step = step shl 1
                hi = lo + step
            }
            if (hi > to) hi = to
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (arr[mid].toInt() < target) lo = mid + 1 else hi = mid
            }
            return lo
        }

        private fun gallopLowerBoundInt(arr: IntArray, from: Int, to: Int, target: Int): Int {
            if (from >= to) return to
            if (arr[from] >= target) return from
            var step = 1
            var lo = from
            var hi = from + 1
            while (hi < to && arr[hi] < target) {
                lo = hi
                step = step shl 1
                hi = lo + step
            }
            if (hi > to) hi = to
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (arr[mid] < target) lo = mid + 1 else hi = mid
            }
            return lo
        }

        fun build(entries: List<IrdbRemoteEntry>): CatalogTrigramIndex? {
            val n = entries.size
            if (n == 0 || n > Short.MAX_VALUE.toInt()) return null
            return TrigramBuilder(entries).build()
        }

        private class TrigramBuilder(private val entries: List<IrdbRemoteEntry>) {
            private var g3Bits = 16
            private var g3Cap = 1 shl g3Bits
            private var g3Mask = g3Cap - 1
            private var g3Shift = 32 - g3Bits
            private var g3Keys = IntArray(g3Cap)
            private var g3Lengths = IntArray(g3Cap)
            private var g3Last = IntArray(g3Cap) { -1 }
            private var g3Distinct = 0
            private var g3GrowThreshold = (g3Cap * 7) / 10

            private val g2Lengths = IntArray(G2_TABLE_SIZE)
            private val g2Last = IntArray(G2_TABLE_SIZE) { -1 }

            private fun growG3() {
                val newBits = g3Bits + 1
                val newCap = 1 shl newBits
                val newMask = newCap - 1
                val newShift = 32 - newBits
                val nKeys = IntArray(newCap)
                val nLens = IntArray(newCap)
                val nLast = IntArray(newCap) { -1 }
                for (s in 0 until g3Cap) {
                    val k = g3Keys[s]
                    if (k != 0) {
                        var slot = (k * FIB_MULT) ushr newShift
                        while (nKeys[slot] != 0) slot = (slot + 1) and newMask
                        nKeys[slot] = k
                        nLens[slot] = g3Lengths[s]
                        nLast[slot] = g3Last[s]
                    }
                }
                g3Bits = newBits
                g3Cap = newCap
                g3Mask = newMask
                g3Shift = newShift
                g3Keys = nKeys
                g3Lengths = nLens
                g3Last = nLast
                g3GrowThreshold = (newCap * 7) / 10
            }

            private fun countString(raw: String, idx: Int) {
                val s = normalizeForIndex(raw)
                val len = s.length
                if (len < 2) return
                var c0 = -1
                var c1 = -1
                for (i in 0 until len) {
                    val ch = s[i]
                    val code = when {
                        ch in 'A'..'Z' -> ch.code + 32
                        ch.code in 1..127 && ch != '\n' -> ch.code
                        else -> -1
                    }
                    if (code < 0) {
                        c0 = -1
                        c1 = -1
                        continue
                    }
                    if (c1 >= 0) {
                        val k2 = (c1 shl 7) or code
                        if (g2Last[k2] != idx) {
                            g2Last[k2] = idx
                            g2Lengths[k2]++
                        }
                        if (c0 >= 0) {
                            val k3 = (c0 shl 16) or (c1 shl 8) or code
                            var slot = (k3 * FIB_MULT) ushr g3Shift
                            while (true) {
                                val existing = g3Keys[slot]
                                if (existing == 0) {
                                    g3Keys[slot] = k3
                                    g3Lengths[slot] = 1
                                    g3Last[slot] = idx
                                    g3Distinct++
                                    if (g3Distinct >= g3GrowThreshold) growG3()
                                    break
                                }
                                if (existing == k3) {
                                    if (g3Last[slot] != idx) {
                                        g3Last[slot] = idx
                                        g3Lengths[slot]++
                                    }
                                    break
                                }
                                slot = (slot + 1) and g3Mask
                            }
                        }
                    }
                    c0 = c1
                    c1 = code
                }
            }

            private fun fillString(
                raw: String,
                idx: Int,
                idxShort: Short,
                g2Offsets: IntArray,
                g2Postings: ShortArray,
                g3Offsets: IntArray,
                g3Postings: ShortArray,
            ) {
                val s = normalizeForIndex(raw)
                val len = s.length
                if (len < 2) return
                var c0 = -1
                var c1 = -1
                for (i in 0 until len) {
                    val ch = s[i]
                    val code = when {
                        ch in 'A'..'Z' -> ch.code + 32
                        ch.code in 1..127 && ch != '\n' -> ch.code
                        else -> -1
                    }
                    if (code < 0) {
                        c0 = -1
                        c1 = -1
                        continue
                    }
                    if (c1 >= 0) {
                        val k2 = (c1 shl 7) or code
                        if (g2Last[k2] != idx) {
                            g2Last[k2] = idx
                            val cur = g2Lengths[k2]
                            g2Postings[g2Offsets[k2] + cur] = idxShort
                            g2Lengths[k2] = cur + 1
                        }
                        if (c0 >= 0) {
                            val k3 = (c0 shl 16) or (c1 shl 8) or code
                            var slot = (k3 * FIB_MULT) ushr g3Shift
                            while (g3Keys[slot] != k3) slot = (slot + 1) and g3Mask
                            if (g3Last[slot] != idx) {
                                g3Last[slot] = idx
                                val cur = g3Lengths[slot]
                                g3Postings[g3Offsets[slot] + cur] = idxShort
                                g3Lengths[slot] = cur + 1
                            }
                        }
                    }
                    c0 = c1
                    c1 = code
                }
            }

            fun build(): CatalogTrigramIndex {
                val n = entries.size
                for (idx in 0 until n) {
                    val e = entries[idx]
                    countString(e.brand, idx)
                    countString(e.model, idx)
                    countString(e.category, idx)
                    countString(e.sourceName, idx)
                    val fps = e.fingerprints
                    for (j in fps.indices) countString(fps[j], idx)
                    val btns = e.buttons
                    for (j in btns.indices) countString(btns[j], idx)
                }

                val g2Offsets = IntArray(G2_TABLE_SIZE)
                var total2 = 0
                for (i in 0 until G2_TABLE_SIZE) {
                    g2Offsets[i] = total2
                    total2 += g2Lengths[i]
                    g2Lengths[i] = 0
                    g2Last[i] = -1
                }

                val g3Offsets = IntArray(g3Cap)
                var total3 = 0
                for (i in 0 until g3Cap) {
                    if (g3Keys[i] != 0) {
                        g3Offsets[i] = total3
                        total3 += g3Lengths[i]
                        g3Lengths[i] = 0
                        g3Last[i] = -1
                    }
                }

                val g2Postings = ShortArray(total2)
                val g3Postings = ShortArray(total3)

                for (idx in 0 until n) {
                    val idxShort = idx.toShort()
                    val e = entries[idx]
                    fillString(e.brand, idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                    fillString(e.model, idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                    fillString(e.category, idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                    fillString(e.sourceName, idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                    val fps = e.fingerprints
                    for (j in fps.indices) fillString(fps[j], idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                    val btns = e.buttons
                    for (j in btns.indices) fillString(btns[j], idx, idxShort, g2Offsets, g2Postings, g3Offsets, g3Postings)
                }

                return CatalogTrigramIndex(
                    entryCount = n,
                    g3Keys = g3Keys,
                    g3Offsets = g3Offsets,
                    g3Lengths = g3Lengths,
                    g3Shift = g3Shift,
                    g3Mask = g3Mask,
                    g3Postings = g3Postings,
                    g2Offsets = g2Offsets,
                    g2Lengths = g2Lengths,
                    g2Postings = g2Postings,
                )
            }
        }

        private fun normalizeForIndex(s: String): String {
            for (i in s.indices) {
                if (s[i].code >= 128) return s.lowercase(Locale.ROOT)
            }
            return s
        }
    }
}
