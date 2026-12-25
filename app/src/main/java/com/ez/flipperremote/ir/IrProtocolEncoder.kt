package com.ez.flipperremote.ir

import java.util.Locale

private const val MIN_IR_FREQUENCY_HZ = 10_000
private const val MAX_IR_FREQUENCY_HZ = 1_000_000
private const val FREQ_36KHZ = 36_000
private const val FREQ_38KHZ = 38_000
private const val FREQ_40KHZ = 40_000
private const val FREQ_56KHZ = 56_000
private const val DEFAULT_TRAILING_SPACE_US = 5_000
private const val MIN_FRAME_SPACE_US = 10_000
private const val MAX_RAW_MARK_US = 100_000
private const val MAX_RAW_TOTAL_US = 2_000_000L
private const val MIN_RAW_FRAME_GAP_US = 10_000

object IrProtocolEncoder {
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun encode(signal: IrSignal, toggle: Boolean = false): IrEncodeResult = when (signal) {
        is IrSignal.Raw -> {
            val freq = signal.frequency.trim().toIntOrNull()
                ?: return IrEncodeResult.InvalidSignal("Invalid frequency: ${signal.frequency}")
            encodeRaw(freq, signal.data)
        }

        is IrSignal.Parsed -> encodeParsed(
            protocol = signal.protocol,
            addressHex = signal.address,
            commandHex = signal.command,
            toggle = toggle,
        )
    }

    fun encodeRaw(frequencyHz: Int, rawData: String): IrEncodeResult {
        if (frequencyHz !in MIN_IR_FREQUENCY_HZ..MAX_IR_FREQUENCY_HZ) {
            return IrEncodeResult.InvalidSignal("Frequency out of range: $frequencyHz")
        }
        val tokens = rawData.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            return IrEncodeResult.InvalidSignal("Raw data is empty")
        }
        val values = ArrayList<Int>(tokens.size + 1)
        var totalUs = 0L
        // Size and duration up to the last gap between frames that still fits Android's limit.
        var fittingSize = 0
        var fittingUs = 0L
        for (token in tokens) {
            val us = token.toIntOrNull()
                ?: return IrEncodeResult.InvalidSignal("Invalid pulse duration: $token")
            if (us <= 0) return IrEncodeResult.InvalidSignal("Non-positive pulse duration: $us")
            // Long spaces are normal gaps between repeated frames; only the total duration bounds them.
            if (values.size % 2 == 0 && us > MAX_RAW_MARK_US) {
                return IrEncodeResult.InvalidSignal("Pulse duration exceeds limit ($us us > $MAX_RAW_MARK_US us)")
            }
            totalUs += us.toLong()
            values.add(us)
            if (values.size % 2 == 0 && us >= MIN_RAW_FRAME_GAP_US && totalUs <= MAX_RAW_TOTAL_US) {
                fittingSize = values.size
                fittingUs = totalUs
            }
        }
        if (values.size % 2 == 1) {
            totalUs += DEFAULT_TRAILING_SPACE_US.toLong()
            values.add(DEFAULT_TRAILING_SPACE_US)
        }
        if (totalUs > MAX_RAW_TOTAL_US) {
            // Long recordings repeat the same frame, so keep the whole frames that fit.
            if (fittingSize == 0) {
                return IrEncodeResult.InvalidSignal("Total raw burst duration exceeds limit (${MAX_RAW_TOTAL_US / 1_000_000L} s)")
            }
            values.subList(fittingSize, values.size).clear()
            totalUs = fittingUs
        }
        val pattern = values.toIntArray()
        val durationMs = (totalUs / 1_000L).coerceAtLeast(40L)
        return IrEncodeResult.Success(
            IrBurst(
                frequencyHz = frequencyHz,
                patternUs = pattern,
                repeatPatternUs = pattern,
                repeatPeriodMs = durationMs,
            )
        )
    }

    fun encodeParsed(
        protocol: String,
        addressHex: String,
        commandHex: String,
        toggle: Boolean = false,
    ): IrEncodeResult {
        val address = parseFlipperHex(addressHex)
            ?: return IrEncodeResult.InvalidSignal("Invalid address hex: $addressHex")
        val command = parseFlipperHex(commandHex)
            ?: return IrEncodeResult.InvalidSignal("Invalid command hex: $commandHex")

        val burst = when (protocol.trim().lowercase(Locale.ROOT)) {
            "nec" -> encodeNec(address, command, NecVariant.NEC)
            "necext" -> encodeNec(address, command, NecVariant.NEC_EXT)
            "nec42" -> encodeNec(address, command, NecVariant.NEC42)
            "nec42ext" -> encodeNec(address, command, NecVariant.NEC42_EXT)
            "samsung32" -> encodeSamsung32(address, command)
            "kaseikyo" -> encodeKaseikyo(address, command)
            "pioneer" -> encodePioneer(address, command)
            "rca" -> encodeRca(address, command)
            "sirc" -> encodeSirc(address, command, 12)
            "sirc15" -> encodeSirc(address, command, 15)
            "sirc20" -> encodeSirc(address, command, 20)
            "rc5" -> encodeRc5(address, command, isRc5x = false, toggle = toggle)
            "rc5x" -> encodeRc5(address, command, isRc5x = true, toggle = toggle)
            "rc6" -> encodeRc6(address, command, toggle = toggle)
            else -> return IrEncodeResult.UnsupportedProtocol(protocol)
        }
        return IrEncodeResult.Success(burst)
    }

    fun parseFlipperHex(hex: String): Long? {
        val parts = hex.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 4) return null
        var result = 0L
        for ((index, part) in parts.withIndex()) {
            val byteVal = part.toIntOrNull(16) ?: return null
            if (byteVal !in 0..0xFF) return null
            result = result or (byteVal.toLong() shl (index * 8))
        }
        return result
    }

    private enum class NecVariant { NEC, NEC_EXT, NEC42, NEC42_EXT }

    private fun encodeNec(address: Long, command: Long, variant: NecVariant): IrBurst {
        val bitCount: Int
        val bits: Long
        when (variant) {
            NecVariant.NEC -> {
                val a = address and 0xFFL
                val invA = a.inv() and 0xFFL
                val c = command and 0xFFL
                val invC = c.inv() and 0xFFL
                bits = a or (invA shl 8) or (c shl 16) or (invC shl 24)
                bitCount = 32
            }

            NecVariant.NEC_EXT -> {
                val a = address and 0xFFFFL
                val c = command and 0xFFFFL
                bits = a or (c shl 16)
                bitCount = 32
            }

            NecVariant.NEC42 -> {
                val a = address and 0x1FFFL
                val invA = a.inv() and 0x1FFFL
                val c = command and 0xFFL
                val invC = c.inv() and 0xFFL
                bits = a or (invA shl 13) or (c shl 26) or (invC shl 34)
                bitCount = 42
            }

            NecVariant.NEC42_EXT -> {
                val a = address and 0x3FFFFFFL
                val c = command and 0xFFFFL
                bits = a or (c shl 26)
                bitCount = 42
            }
        }
        val frame = buildPpmFrame(
            preambleMark = 9_000,
            preambleSpace = 4_500,
            bitMark = 560,
            bit1Space = 1_690,
            bit0Space = 560,
            bitsLsbFirst = bits,
            bitCount = bitCount,
            targetPeriodUs = 110_000,
        )
        return IrBurst(
            frequencyHz = FREQ_38KHZ,
            patternUs = frame,
            repeatPatternUs = intArrayOf(9_000, 2_250, 560, 98_190),
            repeatPeriodMs = 110L,
        )
    }

    private fun encodeSamsung32(address: Long, command: Long): IrBurst {
        val a = address and 0xFFL
        val c = command and 0xFFL
        val invC = c.inv() and 0xFFL
        val bits = a or (a shl 8) or (c shl 16) or (invC shl 24)
        val frame = buildPpmFrame(
            preambleMark = 4_500,
            preambleSpace = 4_500,
            bitMark = 550,
            bit1Space = 1_650,
            bit0Space = 550,
            bitsLsbFirst = bits,
            bitCount = 32,
            fixedTrailingSpaceUs = 46_000,
        )
        return IrBurst(
            frequencyHz = FREQ_38KHZ,
            patternUs = frame,
            repeatPatternUs = frame,
            repeatPeriodMs = 108L,
        )
    }

    private fun encodeKaseikyo(address: Long, command: Long): IrBurst {
        val id = ((address ushr 24) and 0x3L).toInt()
        val vendorId = ((address ushr 8) and 0xFFFFL).toInt()
        val genre1 = ((address ushr 4) and 0xFL).toInt()
        val genre2 = (address and 0xFL).toInt()
        val cmd = (command and 0x3FFL).toInt()

        val b0 = vendorId and 0xFF
        val b1 = (vendorId ushr 8) and 0xFF
        val vpRaw = b0 xor b1
        val vendorParity = (vpRaw and 0xF) xor (vpRaw ushr 4)
        val b2 = (vendorParity and 0xF) or (genre1 shl 4)
        val b3 = genre2 or ((cmd and 0xF) shl 4)
        val b4 = (id shl 6) or ((cmd ushr 4) and 0x3F)
        val b5 = (b2 xor b3 xor b4) and 0xFF

        val bits = (b0.toLong() and 0xFFL) or
            ((b1.toLong() and 0xFFL) shl 8) or
            ((b2.toLong() and 0xFFL) shl 16) or
            ((b3.toLong() and 0xFFL) shl 24) or
            ((b4.toLong() and 0xFFL) shl 32) or
            ((b5.toLong() and 0xFFL) shl 40)

        val unit = 432
        val frame = buildPpmFrame(
            preambleMark = 8 * unit,
            preambleSpace = 4 * unit,
            bitMark = unit,
            bit1Space = 3 * unit,
            bit0Space = unit,
            bitsLsbFirst = bits,
            bitCount = 48,
            targetPeriodUs = 130_000,
        )
        return IrBurst(FREQ_38KHZ, frame, frame, 130L)
    }

    private fun encodePioneer(address: Long, command: Long): IrBurst {
        val a = address and 0xFFL
        val invA = a.inv() and 0xFFL
        val c = command and 0xFFL
        val invC = c.inv() and 0xFFL
        val bits = a or (invA shl 8) or (c shl 16) or (invC shl 24)

        val singleFrame = buildPpmFrame(
            preambleMark = 8_500,
            preambleSpace = 4_225,
            bitMark = 500,
            bit1Space = 1_500,
            bit0Space = 500,
            bitsLsbFirst = bits,
            bitCount = 32,
            fixedTrailingSpaceUs = 26_000,
        )
        return IrBurst(FREQ_40KHZ, singleFrame + singleFrame, singleFrame, 80L)
    }

    private fun encodeRca(address: Long, command: Long): IrBurst {
        val a = address and 0xFL
        val invA = a.inv() and 0xFL
        val c = command and 0xFFL
        val invC = c.inv() and 0xFFL
        // Flipper files store RCA fields in air order, LSB first: TV Power is `54`, sent as the documented 0x2A.
        val bits = a or (c shl 4) or (invA shl 12) or (invC shl 16)

        val frame = buildPpmFrame(
            preambleMark = 4_000,
            preambleSpace = 4_000,
            bitMark = 500,
            bit1Space = 2_000,
            bit0Space = 1_000,
            bitsLsbFirst = bits,
            bitCount = 24,
            fixedTrailingSpaceUs = 8_000,
        )
        return IrBurst(FREQ_56KHZ, frame, frame, 64L)
    }

    private fun encodeSirc(address: Long, command: Long, totalBits: Int): IrBurst {
        val addrBits = totalBits - 7
        val addrMask = (1L shl addrBits) - 1L
        val bits = (command and 0x7FL) or ((address and addrMask) shl 7)

        val frameList = ArrayList<Int>(2 + totalBits * 2)
        frameList.add(2_400)
        frameList.add(600)
        var sumUs = 3_000
        for (i in 0 until totalBits) {
            val isOne = ((bits ushr i) and 1L) == 1L
            val mark = if (isOne) 1_200 else 600
            frameList.add(mark)
            sumUs += mark
            if (i < totalBits - 1) {
                frameList.add(600)
                sumUs += 600
            } else {
                frameList.add((45_000 - sumUs).coerceAtLeast(MIN_FRAME_SPACE_US))
            }
        }
        val singleFrame = frameList.toIntArray()
        val tripleFrame = IntArray(singleFrame.size * 3)
        singleFrame.copyInto(tripleFrame, 0)
        singleFrame.copyInto(tripleFrame, singleFrame.size)
        singleFrame.copyInto(tripleFrame, singleFrame.size * 2)
        return IrBurst(FREQ_40KHZ, tripleFrame, singleFrame, 45L)
    }

    private fun encodeRc5(address: Long, command: Long, isRc5x: Boolean, toggle: Boolean): IrBurst {
        val halfBit = 888
        val levels = ArrayList<Pair<Boolean, Int>>(28)
        val bits = BooleanArray(14)
        bits[0] = true
        bits[1] = !isRc5x
        bits[2] = toggle
        val addr = (address and 0x1FL).toInt()
        for (i in 0 until 5) bits[3 + i] = ((addr ushr (4 - i)) and 1) == 1
        val cmd = (command and 0x3FL).toInt()
        for (i in 0 until 6) bits[8 + i] = ((cmd ushr (5 - i)) and 1) == 1
        for (bit in bits) {
            if (bit) {
                levels.add(false to halfBit)
                levels.add(true to halfBit)
            } else {
                levels.add(true to halfBit)
                levels.add(false to halfBit)
            }
        }
        val frame = coalesceLevelsToPattern(levels, trailingSpaceUs = 27_000)
        return IrBurst(FREQ_36KHZ, frame, frame, 114L)
    }

    private fun encodeRc6(address: Long, command: Long, toggle: Boolean): IrBurst {
        val halfBit = 444
        val levels = ArrayList<Pair<Boolean, Int>>(44)
        levels.add(true to 2_666)
        levels.add(false to 889)

        val bits = BooleanArray(21)
        bits[0] = true
        bits[4] = toggle
        val addr = (address and 0xFFL).toInt()
        for (i in 0 until 8) bits[5 + i] = ((addr ushr (7 - i)) and 1) == 1
        val cmd = (command and 0xFFL).toInt()
        for (i in 0 until 8) bits[13 + i] = ((cmd ushr (7 - i)) and 1) == 1
        for (i in bits.indices) {
            val unit = if (i == 4) halfBit * 2 else halfBit
            if (bits[i]) {
                levels.add(true to unit)
                levels.add(false to unit)
            } else {
                levels.add(false to unit)
                levels.add(true to unit)
            }
        }
        val frame = coalesceLevelsToPattern(levels, trailingSpaceUs = 27_000)
        return IrBurst(FREQ_36KHZ, frame, frame, 108L)
    }

    private fun buildPpmFrame(
        preambleMark: Int,
        preambleSpace: Int,
        bitMark: Int,
        bit1Space: Int,
        bit0Space: Int,
        bitsLsbFirst: Long,
        bitCount: Int,
        targetPeriodUs: Int? = null,
        fixedTrailingSpaceUs: Int? = null,
    ): IntArray {
        val out = IntArray(2 + bitCount * 2 + 2)
        var idx = 0
        out[idx++] = preambleMark
        out[idx++] = preambleSpace
        var sumUs = preambleMark + preambleSpace
        for (i in 0 until bitCount) {
            val isOne = ((bitsLsbFirst ushr i) and 1L) == 1L
            val space = if (isOne) bit1Space else bit0Space
            out[idx++] = bitMark
            out[idx++] = space
            sumUs += bitMark + space
        }
        out[idx++] = bitMark
        sumUs += bitMark
        out[idx] = fixedTrailingSpaceUs
            ?: ((targetPeriodUs ?: 100_000) - sumUs).coerceAtLeast(MIN_FRAME_SPACE_US)
        return out
    }

    private fun coalesceLevelsToPattern(
        levels: List<Pair<Boolean, Int>>,
        trailingSpaceUs: Int,
    ): IntArray {
        val merged = ArrayList<Pair<Boolean, Int>>(levels.size)
        for ((isMark, duration) in levels) {
            if (merged.isEmpty() && !isMark) continue
            if (merged.isNotEmpty() && merged.last().first == isMark) {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(isMark to (prev.second + duration))
            } else {
                merged.add(isMark to duration)
            }
        }
        if (merged.isEmpty()) return IntArray(0)
        if (merged.last().first) {
            merged.add(false to trailingSpaceUs)
        } else {
            val prev = merged.removeAt(merged.lastIndex)
            merged.add(false to (prev.second + trailingSpaceUs))
        }
        return IntArray(merged.size) { merged[it].second }
    }
}
