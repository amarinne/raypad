package com.ez.flipperremote.catalog

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Raw IR waveform signature extraction, NEC/Samsung/SIRC demodulation,
 * and hex bitstream comparison helpers used by [IrSignalMatcher].
 */
internal object IrRawWaveformCodec {
    private val HEX_UPPER = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    fun compareRawSignatures(
        a: RawWaveformSignature,
        b: RawWaveformSignature,
        allowHeaderPrefixMatch: Boolean = true,
    ): Int {
        if (a.enc != b.enc) return 0

        val maxBitDiff = max(2, (max(a.bitCount, b.bitCount) * 0.12).roundToInt())
        if (abs(a.bitCount - b.bitCount) > maxBitDiff) return 0

        if ((a.hdrMark100 == 0) != (b.hdrMark100 == 0)) return 0
        if ((a.hdrSpace100 == 0) != (b.hdrSpace100 == 0)) return 0
        if (a.hdrMark100 > 0 && !withinTolerance(a.hdrMark100, b.hdrMark100, 0.25, 3)) return 0
        if (a.hdrSpace100 > 0 && !withinTolerance(a.hdrSpace100, b.hdrSpace100, 0.28, 3)) return 0

        if (!withinTolerance(a.short100, b.short100, 0.35, 2)) return 0
        if (!withinTolerance(a.long100, b.long100, 0.35, 3)) return 0

        val totalBits = min(a.bitCount, min(b.bitCount, min(a.bitsHex.length, b.bitsHex.length) * 4))
        if (totalBits < 8) return 30

        val fullSim = hexBitSimilarity(a.bitsHex, b.bitsHex, totalBits)
        if (fullSim >= 0.92f) return 96
        if (fullSim >= 0.85f) return 84

        if (allowHeaderPrefixMatch) {
            val prefixBits = if (totalBits <= 16) min(totalBits, 6) else min(totalBits, 24)
            val prefixSim = hexBitSimilarity(a.bitsHex, b.bitsHex, prefixBits)
            if (prefixSim >= 0.88f) return 68
            if (prefixSim >= 0.78f && a.hdrMark100 > 0) return 52
        }

        return if (min(a.bitCount, b.bitCount) >= 40 && a.hdrMark100 > 0 && abs(a.bitCount - b.bitCount) <= 2) 48 else 0
    }

    fun hexBitSimilarity(hexA: String, hexB: String, bitCount: Int): Float {
        if (bitCount <= 0) return 0f
        var same = 0
        var compared = 0
        val nibbles = min(hexA.length, hexB.length)
        for (i in 0 until nibbles) {
            val a = hexVal(hexA[i])
            if (a < 0) continue
            val b = hexVal(hexB[i])
            if (b < 0) continue
            val xor = a xor b
            val rem = bitCount - compared
            if (rem >= 4) {
                same += 4 - Integer.bitCount(xor)
                compared += 4
                if (compared >= bitCount) break
            } else {
                for (bit in 3 downTo 4 - rem) {
                    if (((xor ushr bit) and 1) == 0) same++
                    compared++
                }
                break
            }
        }
        return if (compared == 0) 0f else same.toFloat() / compared.toFloat()
    }

    fun demodulateRawToParsed(timings: IntArray): ParsedCommandKey? {
        val frame = extractFirstFrame(timings)
        if (frame.size < 24) return null
        val m0 = frame[0]
        val s0 = frame[1]

        // NEC / NECext: ~9000us mark, ~4500us space, 32 bits LSB-first
        if (m0 in 7200..10800 && s0 in 3500..5600 && frame.size in 66..70) {
            var bits = 0L
            for (b in 0 until 32) {
                val mk = frame[2 + b * 2]
                val sp = frame[3 + b * 2]
                if (mk !in 250..950) return null
                when (sp) {
                    in 1100..2300 -> bits = bits or (1L shl b)
                    in 250..1050 -> Unit
                    else -> return null
                }
            }
            val b0 = (bits and 0xFF).toInt()
            val b1 = ((bits ushr 8) and 0xFF).toInt()
            val b2 = ((bits ushr 16) and 0xFF).toInt()
            val b3 = ((bits ushr 24) and 0xFF).toInt()
            return if ((b0 xor b1) == 0xFF && (b2 xor b3) == 0xFF) {
                ParsedCommandKey("NEC", String.format(Locale.ROOT, "%02X000000", b0), String.format(Locale.ROOT, "%02X", b2))
            } else {
                val cmd = if (b3 == 0) String.format(Locale.ROOT, "%02X", b2) else String.format(Locale.ROOT, "%02X%02X", b2, b3)
                ParsedCommandKey("NECEXT", String.format(Locale.ROOT, "%02X%02X0000", b0, b1), cmd)
            }
        }

        // Samsung32: ~4500us mark, ~4500us space, 32 bits LSB-first
        if (m0 in 3600..5600 && s0 in 3600..5600 && frame.size in 66..70) {
            var bits = 0L
            for (b in 0 until 32) {
                val mk = frame[2 + b * 2]
                val sp = frame[3 + b * 2]
                if (mk !in 250..950) return null
                when (sp) {
                    in 1100..2300 -> bits = bits or (1L shl b)
                    in 250..1050 -> Unit
                    else -> return null
                }
            }
            val b0 = (bits and 0xFF).toInt()
            val b1 = ((bits ushr 8) and 0xFF).toInt()
            val b2 = ((bits ushr 16) and 0xFF).toInt()
            val b3 = ((bits ushr 24) and 0xFF).toInt()
            if (b0 == b1 && (b2 xor b3) == 0xFF) {
                return ParsedCommandKey("SAMSUNG32", String.format(Locale.ROOT, "%02X000000", b0), String.format(Locale.ROOT, "%02X", b2))
            }
        }

        // Sony SIRC (12 / 15 / 20-bit)
        if (m0 in 1900..2900 && s0 in 350..900) {
            val nBits = (frame.size - 1) / 2
            if (nBits == 12 || nBits == 15 || nBits == 20) {
                var bits = 0
                for (b in 0 until nBits) {
                    val mk = frame[2 + b * 2]
                    when (mk) {
                        in 900..1650 -> bits = bits or (1 shl b)
                        in 350..899 -> Unit
                        else -> return null
                    }
                    if (b < nBits - 1 && frame[3 + b * 2] !in 350..950) {
                        return null
                    }
                }
                val cmd = bits and 0x7F
                val addr = bits ushr 7
                val proto = when (nBits) {
                    12 -> "SIRC"
                    15 -> "SIRC15"
                    else -> "SIRC20"
                }
                val addrHex = String.format(Locale.ROOT, "%02X%02X0000", addr and 0xFF, (addr ushr 8) and 0xFF)
                return ParsedCommandKey(proto, addrHex, String.format(Locale.ROOT, "%02X", cmd))
            }
        }

        return null
    }

    fun computeRawSignature(timings: IntArray): RawWaveformSignature? {
        val frame = extractFirstFrame(timings)
        if (frame.size < 16) return null

        val hasHeader = frame[0] >= 1800 || frame[1] >= 1800
        val hdrM = if (hasHeader) (frame[0] / 100.0).roundToInt() else 0
        val hdrS = if (hasHeader) (frame[1] / 100.0).roundToInt() else 0
        val bodyStart = if (hasHeader) 2 else 0

        val marks = ArrayList<Int>(frame.size / 2)
        val spaces = ArrayList<Int>(frame.size / 2)
        var i = bodyStart
        while (i + 1 < frame.size) {
            val mk = frame[i]
            val sp = frame[i + 1]
            if (i + 2 >= frame.size && sp >= 4000) {
                marks.add(mk)
                if (!hasHeader) {
                    spaces.add(sp)
                }
                break
            }
            marks.add(mk)
            spaces.add(sp)
            i += 2
        }
        if (i == frame.size - 1) {
            marks.add(frame[i])
        }
        if (marks.size < 8) return null

        val nonGapSpaces = if (spaces.size > 1 && spaces.last() >= 3500) spaces.dropLast(1) else spaces
        if (nonGapSpaces.isEmpty()) return null

        val mMin = marks.min()
        val mMax = marks.max()
        val sMin = nonGapSpaces.min()
        val sMax = nonGapSpaces.max()
        val mRatio = mMax.toDouble() / max(1, mMin)
        val sRatio = sMax.toDouble() / max(1, sMin)

        val bits = ArrayList<Int>(marks.size)
        val enc: Char
        val shortQ: Int
        val longQ: Int

        when {
            mRatio >= 1.8 && sRatio >= 1.8 && !hasHeader -> {
                enc = 'B'
                val mMid = (mMin + mMax) / 2.0
                for (mk in marks) bits.add(if (mk > mMid) 1 else 0)
                shortQ = (min(mMin, sMin) / 100.0).roundToInt()
                longQ = (max(mMax, sMax) / 100.0).roundToInt()
            }
            sRatio >= 1.65 -> {
                enc = 'S'
                val sMid = (sMin + sMax) / 2.0
                for (sp in spaces) {
                    if (sp >= 4500) break
                    bits.add(if (sp > sMid) 1 else 0)
                }
                shortQ = (sMin / 100.0).roundToInt()
                longQ = (sMax / 100.0).roundToInt()
            }
            mRatio >= 1.65 -> {
                enc = 'M'
                val mMid = (mMin + mMax) / 2.0
                for (mk in marks) bits.add(if (mk > mMid) 1 else 0)
                shortQ = (mMin / 100.0).roundToInt()
                longQ = (mMax / 100.0).roundToInt()
            }
            else -> {
                enc = 'S'
                val sMid = (sMin + sMax) / 2.0
                for (sp in spaces) {
                    if (sp >= 4500) break
                    bits.add(if (sp > sMid) 1 else 0)
                }
                shortQ = (sMin / 100.0).roundToInt()
                longQ = (sMax / 100.0).roundToInt()
            }
        }

        if (bits.size < 8) return null
        val prefixLen = min(bits.size, 64)
        val hex = CharArray((prefixLen + 3) / 4)
        var outIdx = 0
        var idx = 0
        while (idx < prefixLen) {
            var nib = 0
            for (j in 0 until 4) {
                if (idx + j < prefixLen && bits[idx + j] == 1) nib = nib or (1 shl (3 - j))
            }
            hex[outIdx++] = HEX_UPPER[nib]
            idx += 4
        }
        return RawWaveformSignature(enc, bits.size, hdrM, hdrS, shortQ, longQ, String(hex, 0, outIdx))
    }

    fun parseTimings(data: String): IntArray {
        val len = data.length
        var count = 0
        var i = 0
        while (i < len) {
            while (i < len && data[i].isWhitespace()) i++
            if (i >= len) break
            var value = 0
            var digits = 0
            while (i < len && !data[i].isWhitespace()) {
                val d = data[i] - '0'
                if (d in 0..9) {
                    if (value > (Int.MAX_VALUE - d) / 10) return IntArray(0)
                    value = value * 10 + d
                    digits++
                } else {
                    return IntArray(0)
                }
                i++
            }
            if (digits <= 0 || value <= 0) return IntArray(0)
            count++
        }
        if (count == 0) return IntArray(0)
        val out = IntArray(count)
        var outIdx = 0
        i = 0
        while (i < len && outIdx < count) {
            while (i < len && data[i].isWhitespace()) i++
            if (i >= len) break
            var value = 0
            while (i < len && !data[i].isWhitespace()) {
                value = value * 10 + (data[i] - '0')
                i++
            }
            out[outIdx++] = value
        }
        return out
    }

    fun normalizeHex4Bytes(raw: String): String {
        val b = IntArray(4)
        parseHexByteTokens(raw, b)
        val out = CharArray(8)
        for (i in 0 until 4) {
            val v = b[i]
            out[i * 2] = HEX_UPPER[(v ushr 4) and 0xF]
            out[i * 2 + 1] = HEX_UPPER[v and 0xF]
        }
        return String(out)
    }

    fun compactCmdHex(raw: String): String {
        val b = IntArray(2)
        val count = parseHexByteTokens(raw, b)
        if (count == 0) return ""
        val b0 = b[0]
        val b1 = if (count > 1) b[1] else 0
        return if (b1 == 0) {
            String(charArrayOf(HEX_UPPER[(b0 ushr 4) and 0xF], HEX_UPPER[b0 and 0xF]))
        } else {
            String(
                charArrayOf(
                    HEX_UPPER[(b0 ushr 4) and 0xF],
                    HEX_UPPER[b0 and 0xF],
                    HEX_UPPER[(b1 ushr 4) and 0xF],
                    HEX_UPPER[b1 and 0xF],
                )
            )
        }
    }

    private fun extractFirstFrame(timings: IntArray): IntArray {
        if (timings.size < 12) return timings
        val frames = ArrayList<IntArray>(4)
        var start = 0
        var i = 1
        while (i < timings.size) {
            if (i - start >= 3 && timings[i] >= 5200) {
                frames.add(timings.copyOfRange(start, i + 1))
                start = i + 1
                i = start + 1
            } else {
                i += 2
            }
        }
        if (start < timings.size) {
            frames.add(timings.copyOfRange(start, timings.size))
        }
        if (frames.isEmpty()) return timings
        val maxLen = frames.maxOf { it.size }
        return frames.firstOrNull { it.size >= max(16, (maxLen * 0.8).roundToInt()) } ?: frames.maxBy { it.size }
    }

    private fun withinTolerance(a: Int, b: Int, ratio: Double, minAbs: Int): Boolean {
        val diff = abs(a - b)
        val limit = max(minAbs.toDouble(), max(a, b) * ratio)
        return diff <= limit
    }

    private fun parseHexByteTokens(raw: String, dst: IntArray): Int {
        val len = raw.length
        val maxOut = dst.size
        var outCount = 0
        var i = 0
        while (i < len && outCount < maxOut) {
            if (i + 1 < len && raw[i] == '0' && (raw[i + 1] == 'x' || raw[i + 1] == 'X')) {
                i += 2
                continue
            }
            val d1 = hexVal(raw[i])
            if (d1 < 0) {
                i++
                continue
            }
            val d2 = if (i + 1 < len) hexVal(raw[i + 1]) else -1
            if (d2 >= 0) {
                dst[outCount++] = (d1 shl 4) or d2
                i += 2
            } else {
                dst[outCount++] = d1
                i++
            }
        }
        return outCount
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }
}
