package com.ez.flipperremote.catalog

import java.util.concurrent.ConcurrentHashMap

/**
 * Zero-allocation 128-bit commutative multiset digest for exact-mirror deduplication.
 *
 * Uses lock-free idempotent publication (with `@Volatile` digest lanes and state), caches
 * category hash prefixes per unique category, supports parse-time precomputed digests for
 * entries carrying `exactSignalHash`, and computes both 64-bit lanes in pure local `Long`
 * registers with zero boxing so swapped button mappings never collapse while reordered
 * identical remotes produce bit-identical digests.
 */
internal object IrdbMirrorDigest {
    private const val MAX_INDEXED_BUTTONS_V3 = 24
    private const val MAX_RAW_SIGNATURES_V3 = 12
    private const val HASH_SEED_LO = 0x6A09E667F3BCC908L
    private const val HASH_SEED_HI = -0x4498517A7B3558C5L

    private val HEX_LOWER = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )

    private class CatHash(
        val exactLo: Long,
        val exactHi: Long,
        val fullLo: Long,
        val fullHi: Long,
    )

    private val catHashCache = ConcurrentHashMap<String, CatHash>(64)

    private class MirrorScratch {
        val btnLo = LongArray(MAX_INDEXED_BUTTONS_V3)
        val btnHi = LongArray(MAX_INDEXED_BUTTONS_V3)
        var outLo: Long = 0L
        var outHi: Long = 0L
    }

    private val threadScratch = ThreadLocal.withInitial { MirrorScratch() }

    private fun categoryHash(catLower: String): CatHash {
        catHashCache[catLower]?.let { return it }
        val len = catLower.length.toLong()
        var eLo = (HASH_SEED_LO xor 0x683a_0001L) xor len
        var eHi = (HASH_SEED_HI xor 0x683a_0002L) xor (len shl 17)
        var fLo = HASH_SEED_LO xor len
        var fHi = HASH_SEED_HI xor (len shl 17)
        for (i in catLower.indices) {
            val c = catLower[i].code.toLong()
            eLo = (eLo xor c) * 0x100000001B3L
            eHi = (eHi * 0x517CC1B727220A95L) xor c
            fLo = (fLo xor c) * 0x100000001B3L
            fHi = (fHi * 0x517CC1B727220A95L) xor c
        }
        val created = CatHash(
            exactLo = mix64(mix64(eLo) xor 0x7CL),
            exactHi = mix64(mix64(eHi) xor 0x7CL),
            fullLo = mix64(fLo),
            fullHi = mix64(fHi),
        )
        if (catHashCache.size < 512) {
            catHashCache.putIfAbsent(catLower, created)
        }
        return created
    }

    internal fun categoryExactSeedLo(catLower: String): Long = categoryHash(catLower).exactLo

    internal fun categoryExactSeedHi(catLower: String): Long = categoryHash(catLower).exactHi

    internal fun initPrecomputedDigest(
        entry: IrdbRemoteEntry,
        catExactSeedLo: Long,
        catExactSeedHi: Long,
        exactHash: String,
    ) {
        val pLen = exactHash.length
        var hLo = catExactSeedLo xor pLen.toLong()
        var hHi = catExactSeedHi xor (pLen.toLong() shl 17)
        for (i in 0 until pLen) {
            val c = exactHash[i].code.toLong()
            hLo = (hLo xor c) * 0x100000001B3L
            hHi = (hHi * 0x517CC1B727220A95L) xor c
        }
        entry.initMirrorDigest(mix64(mix64(hLo)), mix64(mix64(hHi)))
    }

    internal fun isComputedDigestEligible(entry: IrdbRemoteEntry): Boolean {
        if (entry.isStatefulAcPreset) return false
        val totalButtons = entry.totalButtonCount
        return totalButtons in 1..MAX_INDEXED_BUTTONS_V3 &&
            entry.buttons.size == totalButtons &&
            (entry.commandGroups.isNotEmpty() || entry.hasRawSignatures) &&
            entry.rawSigTokens.size < MAX_RAW_SIGNATURES_V3
    }

    fun exactMirrorKey(entry: IrdbRemoteEntry): String? {
        if (entry.isStatefulAcPreset) return null
        val precomputed = entry.exactSignalHash
        if (!precomputed.isNullOrEmpty()) {
            return "h:${entry.categoryLower}|$precomputed"
        }
        if (!ensureMirrorDigest(entry)) return null
        return formatDigestHex(entry.mirrorDigestLo, entry.mirrorDigestHi)
    }

    fun ensureMirrorDigest(entry: IrdbRemoteEntry): Boolean {
        val state = entry.mirrorDigestState
        if (state != 0.toByte()) return state == 2.toByte()
        return computeAndStoreDigest(entry)
    }

    private fun computeAndStoreDigest(entry: IrdbRemoteEntry): Boolean {
        if (entry.isStatefulAcPreset) {
            entry.mirrorDigestState = 1
            return false
        }
        val precomputed = entry.exactSignalHash
        if (!precomputed.isNullOrEmpty()) {
            val ch = categoryHash(entry.categoryLower)
            initPrecomputedDigest(entry, ch.exactLo, ch.exactHi, precomputed)
            return true
        }
        val buttons = entry.buttons
        val totalButtons = entry.totalButtonCount
        if (totalButtons <= 0 || totalButtons > MAX_INDEXED_BUTTONS_V3 ||
            buttons.size != totalButtons ||
            (entry.commandGroups.isEmpty() && !entry.hasRawSignatures) ||
            entry.rawSigTokens.size >= MAX_RAW_SIGNATURES_V3
        ) {
            entry.mirrorDigestState = 1
            return false
        }

        val s = threadScratch.get()!!
        val btnLo = s.btnLo
        val btnHi = s.btnHi

        val ch = categoryHash(entry.categoryLower)
        var accLo = mix64(ch.fullLo xor totalButtons.toLong())
        var accHi = mix64(ch.fullHi xor (totalButtons.toLong() * 0x9E3779B97F4A7C15UL.toLong()))

        var btnSumLo = 0L
        var btnSumHi = 0L
        for (i in buttons.indices) {
            hashNormalizedKeyDual(buttons[i], s)
            val bLo = s.outLo
            val bHi = s.outHi
            btnLo[i] = bLo
            btnHi[i] = bHi
            btnSumLo += bLo
            btnSumHi += bHi
        }
        accLo = mix64(accLo xor btnSumLo xor (totalButtons.toLong() shl 32))
        accHi = mix64(accHi xor btnSumHi xor totalButtons.toLong())

        val groups = entry.commandGroups
        if (groups.isNotEmpty()) {
            hashCommandGroups(groups, buttons, btnLo, btnHi, s)
            accLo = mix64(accLo xor s.outLo xor (groups.size.toLong() shl 16))
            accHi = mix64(accHi xor s.outHi xor groups.size.toLong())
        } else {
            accLo = mix64(accLo)
            accHi = mix64(accHi)
        }

        val rawTokens = entry.rawSigTokens
        if (rawTokens.isNotEmpty()) {
            hashRawSignatures(rawTokens, entry.explicitRawSignatureButtons, buttons, btnLo, btnHi, s)
            accLo = mix64(accLo xor s.outLo xor (rawTokens.size.toLong() shl 24))
            accHi = mix64(accHi xor s.outHi xor rawTokens.size.toLong())
        } else {
            accLo = mix64(accLo)
            accHi = mix64(accHi)
        }

        entry.initMirrorDigest(accLo, accHi)
        return true
    }

    private fun hashCommandGroups(
        groups: List<ParsedCommandGroup>,
        entryButtons: List<String>,
        btnLo: LongArray,
        btnHi: LongArray,
        s: MirrorScratch,
    ) {
        var grpSumLo = 0L
        var grpSumHi = 0L
        val btnCount = entryButtons.size
        for (gIdx in groups.indices) {
            val g = groups[gIdx]
            val pa = g.protocolAddress
            val paLen = pa.length.toLong()
            var paLo = 0x243F6A8885A308D3L xor paLen
            var paHi = 0x13198A2E03707344L xor (paLen shl 17)
            for (i in pa.indices) {
                val c = pa[i].code.toLong()
                paLo = (paLo xor c) * 0x100000001B3L
                paHi = (paHi * 0x517CC1B727220A95L) xor c
            }
            paLo = mix64(paLo)
            paHi = mix64(paHi)

            var cmdSumLo = 0L
            var cmdSumHi = 0L
            var cmdCount = 0
            val csv = g.rawCmdsCsv
            if (csv != null) {
                val ownerBtns = g.ownerButtons
                val sameBtns = (ownerBtns === entryButtons)
                val csvLen = csv.length
                var start = 0
                while (start < csvLen) {
                    var comma = csv.indexOf(',', start)
                    if (comma < 0) comma = csvLen
                    if (comma > start) {
                        var at = -1
                        for (k in start until comma) {
                            if (csv[k] == '@') {
                                at = k
                                break
                            }
                        }
                        val cmdEnd = if (at > start) at else comma
                        val cLen = (cmdEnd - start).toLong()
                        var cLo = paLo xor cLen
                        var cHi = paHi xor (cLen shl 17)
                        for (i in start until cmdEnd) {
                            val ch = csv[i].code.toLong()
                            cLo = (cLo xor ch) * 0x100000001B3L
                            cHi = (cHi * 0x517CC1B727220A95L) xor ch
                        }
                        cLo = mix64(cLo)
                        cHi = mix64(cHi)

                        var mapLo = 0L
                        var mapHi = 0L
                        var mappedCnt = 0
                        if (at > start && !ownerBtns.isNullOrEmpty()) {
                            var seenMask = 0
                            var pos = at + 1
                            while (pos < comma) {
                                var nextSep = pos
                                while (nextSep < comma && csv[nextSep] != ',') nextSep++
                                val bIdx = parsePositiveIntSlice(csv, pos, nextSep)
                                if (bIdx in ownerBtns.indices) {
                                    val bit = if (bIdx < 32) (1 shl bIdx) else 0
                                    if (bit == 0 || (seenMask and bit) == 0) {
                                        seenMask = seenMask or bit
                                        if (sameBtns && bIdx < btnCount) {
                                            mapLo += btnLo[bIdx]
                                            mapHi += btnHi[bIdx]
                                        } else {
                                            hashNormalizedKeyDual(ownerBtns[bIdx], s)
                                            mapLo += s.outLo
                                            mapHi += s.outHi
                                        }
                                        mappedCnt++
                                    }
                                }
                                pos = nextSep + 1
                            }
                        }
                        cmdSumLo += mix64(cLo xor mapLo xor (mappedCnt.toLong() shl 48))
                        cmdSumHi += mix64(cHi xor mapHi xor mappedCnt.toLong())
                        cmdCount++
                    }
                    start = comma + 1
                }
            } else {
                val cmdBtns = g.commandButtons
                for (cmd in g.commands) {
                    val cLen = cmd.length.toLong()
                    var cLo = paLo xor cLen
                    var cHi = paHi xor (cLen shl 17)
                    for (i in cmd.indices) {
                        val ch = cmd[i].code.toLong()
                        cLo = (cLo xor ch) * 0x100000001B3L
                        cHi = (cHi * 0x517CC1B727220A95L) xor ch
                    }
                    cLo = mix64(cLo)
                    cHi = mix64(cHi)
                    val mapped = cmdBtns[cmd]
                    var mapLo = 0L
                    var mapHi = 0L
                    var mappedCnt = 0
                    if (!mapped.isNullOrEmpty()) {
                        for (mIdx in mapped.indices) {
                            hashNormalizedKeyDual(mapped[mIdx], s)
                            mapLo += s.outLo
                            mapHi += s.outHi
                            mappedCnt++
                        }
                    }
                    cmdSumLo += mix64(cLo xor mapLo xor (mappedCnt.toLong() shl 48))
                    cmdSumHi += mix64(cHi xor mapHi xor mappedCnt.toLong())
                    cmdCount++
                }
            }
            grpSumLo += mix64(paLo xor cmdSumLo xor (cmdCount.toLong() shl 32))
            grpSumHi += mix64(paHi xor cmdSumHi xor cmdCount.toLong())
        }
        s.outLo = grpSumLo
        s.outHi = grpSumHi
    }

    private fun hashRawSignatures(
        rawTokens: List<String>,
        explicitRawBtns: Map<String, List<String>>?,
        buttons: List<String>,
        btnLo: LongArray,
        btnHi: LongArray,
        s: MirrorScratch,
    ) {
        var rawSumLo = 0L
        var rawSumHi = 0L
        val btnCount = buttons.size
        for (rIdx in rawTokens.indices) {
            val tok = rawTokens[rIdx]
            val at = tok.indexOf('@')
            val sigEnd = if (at > 0) at else tok.length
            val sLen = sigEnd.toLong()
            var rLo = 0xA4093822299F31D0UL.toLong() xor sLen
            var rHi = 0x082EFA98EC4E6C89L xor (sLen shl 17)
            for (i in 0 until sigEnd) {
                val c = tok[i].code.toLong()
                rLo = (rLo xor c) * 0x100000001B3L
                rHi = (rHi * 0x517CC1B727220A95L) xor c
            }
            rLo = mix64(rLo)
            rHi = mix64(rHi)

            var mapLo = 0L
            var mapHi = 0L
            var mappedCnt = 0
            if (explicitRawBtns != null) {
                val sigKey = if (at > 0) tok.substring(0, at) else tok
                val mapped = explicitRawBtns[sigKey]
                if (!mapped.isNullOrEmpty()) {
                    for (mIdx in mapped.indices) {
                        hashNormalizedKeyDual(mapped[mIdx], s)
                        mapLo += s.outLo
                        mapHi += s.outHi
                        mappedCnt++
                    }
                }
            } else if (at > 0 && btnCount > 0) {
                var seenMask = 0
                var pos = at + 1
                val tLen = tok.length
                while (pos < tLen) {
                    var nextSep = pos
                    while (nextSep < tLen && tok[nextSep] != ',') nextSep++
                    val bIdx = parsePositiveIntSlice(tok, pos, nextSep)
                    if (bIdx in 0 until btnCount) {
                        val bit = if (bIdx < 32) (1 shl bIdx) else 0
                        if (bit == 0 || (seenMask and bit) == 0) {
                            seenMask = seenMask or bit
                            mapLo += btnLo[bIdx]
                            mapHi += btnHi[bIdx]
                            mappedCnt++
                        }
                    }
                    pos = nextSep + 1
                }
            }
            rawSumLo += mix64(rLo xor mapLo xor (mappedCnt.toLong() shl 48))
            rawSumHi += mix64(rHi xor mapHi xor mappedCnt.toLong())
        }
        s.outLo = rawSumLo
        s.outHi = rawSumHi
    }

    private fun parsePositiveIntSlice(s: String, start: Int, end: Int): Int {
        if (start >= end) return -1
        var v = 0
        for (i in start until end) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            v = v * 10 + d
        }
        return v
    }

    private fun mix64(z0: Long): Long {
        var z = z0 + -0x61C8864680B583EBL
        z = (z xor (z ushr 30)) * -0x40A7B892E31B1A47L
        z = (z xor (z ushr 27)) * -0x6B2FB644ECFEEDFEL
        return z xor (z ushr 31)
    }

    private fun hashNormalizedKeyDual(raw: String, out: MirrorScratch) {
        var hLo = -0x340D631B7BDDDCDCL
        var hHi = 0x9E3779B97F4A7C15UL.toLong()
        var cnt = 0L
        for (i in raw.indices) {
            val c = raw[i]
            val lc: Long = when {
                c in 'a'..'z' || c in '0'..'9' -> c.code.toLong()
                c in 'A'..'Z' -> (c.code + 32).toLong()
                c == '+' -> '+'.code.toLong()
                c == '-' || c == '−' -> '-'.code.toLong()
                c.code >= 128 && c.isLetterOrDigit() -> c.lowercaseChar().code.toLong()
                else -> continue
            }
            hLo = (hLo xor lc) * 0x100000001B3L
            hHi = (hHi * 0x517CC1B727220A95L) xor lc
            cnt++
        }
        out.outLo = mix64(hLo xor cnt)
        out.outHi = mix64(hHi xor (cnt shl 24))
    }

    private fun formatDigestHex(lo: Long, hi: Long): String {
        val out = CharArray(32)
        for (i in 0 until 16) {
            out[i] = HEX_LOWER[((hi ushr ((15 - i) shl 2)) and 0xFL).toInt()]
            out[16 + i] = HEX_LOWER[((lo ushr ((15 - i) shl 2)) and 0xFL).toInt()]
        }
        return String(out)
    }
}
