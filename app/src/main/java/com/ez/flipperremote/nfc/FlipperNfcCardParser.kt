package com.ez.flipperremote.nfc

import java.util.Locale

private const val BYTE_MASK = 0xFF
private const val BYTE_SHIFT = 8
private const val TLV_NULL = 0x00
private const val TLV_LOCK = 0x01
private const val TLV_MEM = 0x02
private const val TLV_NDEF = 0x03
private const val TLV_TERMINATOR = 0xFE
private const val TLV_EXTENDED_LEN = 0xFF
private const val TLV_EXTENDED_HEADER = 3
private const val FIRST_NTAG_USER_PAGE = 4
private const val MIFARE_TRAILER_MOD = 4
private const val MIFARE_TRAILER_REM = 3
private const val MIFARE_4K_LARGE_SECTOR_START = 128
private const val MIFARE_4K_LARGE_SECTOR_SIZE = 16
private const val MIFARE_4K_LARGE_SECTOR_TRAILER = 15
private const val FIRST_MIFARE_USER_BLOCK = 4
private const val MIN_UID_LEN = 4
/** Flipper stores ATQA LSB-first up to this file version and MSB-first after it. */
private const val LAST_LSB_ATQA_VERSION = 2

object FlipperNfcCardParser {
    private val HEX_UPPER = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    fun parse(
        id: String,
        title: String,
        content: String,
    ): NfcCardProfile? {
        val len = content.length
        if (len == 0) return null
        var rawUid: String? = null
        var rawDeviceType: String? = null
        var rawAtqa: String? = null
        var rawSak: String? = null
        var fileVersion: Int? = null
        var pages: ArrayList<Pair<Int, ByteArray>>? = null
        var blocks: ArrayList<Pair<Int, ByteArray>>? = null

        var pos = 0
        while (pos < len) {
            var lineEnd = content.indexOf('\n', pos)
            if (lineEnd < 0) lineEnd = len
            var s = pos
            var e = lineEnd
            pos = lineEnd + 1
            while (s < e && content[s] <= ' ') s++
            while (e > s && content[e - 1] <= ' ') e--
            if (s >= e || content[s] == '#') continue

            var colon = -1
            for (ci in s until e) {
                if (content[ci] == ':') {
                    colon = ci
                    break
                }
            }
            if (colon <= s) continue
            var ke = colon
            while (ke > s && content[ke - 1] <= ' ') ke--
            val kLen = ke - s
            var vs = colon + 1
            while (vs < e && content[vs] <= ' ') vs++

            when {
                kLen == 3 && content.regionMatches(s, "UID", 0, 3) -> rawUid = content.substring(vs, e)
                kLen == 3 && content.regionMatches(s, "SAK", 0, 3) -> rawSak = content.substring(vs, e)
                kLen == 4 && content.regionMatches(s, "ATQA", 0, 4) -> rawAtqa = content.substring(vs, e)
                kLen == 7 && content.regionMatches(s, "Version", 0, 7) -> {
                    val v = parseIntSlice(content, vs, e)
                    if (v > 0) fileVersion = v
                }
                kLen == 11 && content.regionMatches(s, "Device type", 0, 11) -> rawDeviceType = content.substring(vs, e)
                kLen > 5 && content.regionMatches(s, "Page ", 0, 5) -> {
                    val num = parseIntSlice(content, s + 5, ke)
                    if (num >= FIRST_NTAG_USER_PAGE) {
                        val list = pages ?: ArrayList<Pair<Int, ByteArray>>(16).also { pages = it }
                        list.add(num to parseHexBytes(content, vs, e, preserveUnknownAsZero = true))
                    }
                }
                kLen > 6 && content.regionMatches(s, "Block ", 0, 6) -> {
                    val num = parseIntSlice(content, s + 6, ke)
                    if (num >= FIRST_MIFARE_USER_BLOCK && !isMifareClassicTrailerBlock(num)) {
                        val list = blocks ?: ArrayList<Pair<Int, ByteArray>>(16).also { blocks = it }
                        list.add(num to parseHexBytes(content, vs, e, preserveUnknownAsZero = true))
                    }
                }
            }
        }

        val uidBytes = if (rawUid != null) parseHexBytes(rawUid, 0, rawUid.length, preserveUnknownAsZero = false) else ByteArray(0)
        if (uidBytes.size < MIN_UID_LEN) return null
        val uidHex = bytesToSpacedHex(uidBytes)
        val deviceType = rawDeviceType?.ifEmpty { null } ?: "ISO14443-3A"
        val atqaHex = rawAtqa?.let { raw ->
            val parsed = parseHexBytes(raw, 0, raw.length, false)
            val normalized = if (parsed.size == 2 && fileVersion != null && fileVersion <= LAST_LSB_ATQA_VERSION) {
                byteArrayOf(parsed[1], parsed[0])
            } else {
                parsed
            }
            bytesToSpacedHex(normalized)
        }?.takeIf { it.isNotEmpty() }
        val sakHex = rawSak?.let { bytesToSpacedHex(parseHexBytes(it, 0, it.length, false)) }?.takeIf { it.isNotEmpty() }
        val embeddedNdef = extractNdefFromCollected(pages, blocks)
        val ndefHex = embeddedNdef?.let(::bytesToCompactHex)
        val needsStaticUid = requiresStaticUid(deviceType, embeddedNdef != null)
        return NfcCardProfile(
            id = id,
            title = title,
            deviceType = deviceType,
            uidHex = uidHex,
            atqaHex = atqaHex,
            sakHex = sakHex,
            ndefHex = ndefHex,
            hasEmbeddedNdef = embeddedNdef != null,
            needsStaticUidWarning = needsStaticUid,
        )
    }

    fun buildFlipperNfcFile(
        deviceType: String,
        uidBytes: ByteArray,
        atqaBytes: ByteArray?,
        sakByte: Byte?,
        pages: List<ByteArray> = emptyList(),
        mifareClassicType: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Filetype: Flipper NFC device")
        sb.appendLine("Version: 4")
        sb.appendLine("# Scanned by RayPad Phone NFC")
        sb.appendLine("Device type: $deviceType")
        sb.appendLine("UID: ${bytesToSpacedHex(uidBytes)}")
        if (atqaBytes != null && atqaBytes.isNotEmpty()) {
            sb.appendLine("ATQA: ${bytesToSpacedHex(atqaBytes)}")
        }
        if (sakByte != null) {
            sb.appendLine("SAK: ${bytesToSpacedHex(byteArrayOf(sakByte))}")
        }
        if (!mifareClassicType.isNullOrBlank()) {
            sb.appendLine("Mifare Classic type: $mifareClassicType")
        }
        if (pages.isNotEmpty()) {
            sb.appendLine("Pages total: ${pages.size}")
            sb.appendLine("Pages read: ${pages.size}")
            pages.forEachIndexed { idx, page ->
                sb.appendLine("Page $idx: ${bytesToSpacedHex(page)}")
            }
        }
        return sb.toString()
    }

    fun normalizeSpacedHex(raw: String): String = bytesToSpacedHex(hexToBytes(raw))

    fun hexToBytes(raw: String): ByteArray = parseHexBytes(raw, 0, raw.length, preserveUnknownAsZero = false)

    internal fun parseHexBytes(raw: String, start: Int, end: Int, preserveUnknownAsZero: Boolean): ByteArray {
        if (start >= end) return ByteArray(0)
        var buf = ByteArray(((end - start) / 2).coerceAtLeast(4))
        var outCount = 0

        fun emit(b: Byte) {
            if (outCount == buf.size) buf = buf.copyOf(buf.size shl 1)
            buf[outCount++] = b
        }

        var i = start
        while (i < end) {
            // Skip delimiters: whitespace, ',', ':', '-'
            while (i < end && isHexSep(raw[i])) i++
            if (i >= end) break
            var tokEnd = i
            while (tokEnd < end && !isHexSep(raw[tokEnd])) tokEnd++

            var ts = i
            if (tokEnd - ts >= 2 && raw[ts] == '0' && (raw[ts + 1] == 'x' || raw[ts + 1] == 'X')) {
                ts += 2
            }
            val tLen = tokEnd - ts
            if (tLen == 1) {
                val c0 = raw[ts]
                if (preserveUnknownAsZero && c0 == '?') {
                    emit(0)
                } else {
                    val d0 = hexVal(c0)
                    if (d0 >= 0) emit(d0.toByte())
                }
            } else if (tLen == 2) {
                val c0 = raw[ts]
                val c1 = raw[ts + 1]
                if (preserveUnknownAsZero && c0 == '?' && c1 == '?') {
                    emit(0)
                } else {
                    val d0 = hexVal(c0)
                    val d1 = hexVal(c1)
                    if (d0 >= 0 && d1 >= 0) emit(((d0 shl 4) or d1).toByte())
                }
            } else if (tLen > 2) {
                var k = ts
                while (k < tokEnd) {
                    val c0 = raw[k]
                    if (k + 1 < tokEnd) {
                        val c1 = raw[k + 1]
                        if (preserveUnknownAsZero && c0 == '?' && c1 == '?') {
                            emit(0)
                        } else {
                            val d0 = hexVal(c0)
                            val d1 = hexVal(c1)
                            if (d0 >= 0 && d1 >= 0) emit(((d0 shl 4) or d1).toByte())
                        }
                        k += 2
                    } else {
                        if (preserveUnknownAsZero && c0 == '?') {
                            emit(0)
                        } else {
                            val d0 = hexVal(c0)
                            if (d0 >= 0) emit(d0.toByte())
                        }
                        k++
                    }
                }
            }
            i = tokEnd
        }
        return if (outCount == buf.size) buf else buf.copyOf(outCount)
    }

    private fun isHexSep(c: Char): Boolean =
        c <= ' ' || c == ',' || c == ':' || c == '-' || c.isWhitespace()

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    private fun parseIntSlice(s: String, start: Int, end: Int): Int {
        var a = start
        var b = end
        while (a < b && s[a] <= ' ') a++
        while (b > a && s[b - 1] <= ' ') b--
        if (a >= b) return -1
        var v = 0
        for (i in a until b) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            if (v > (Int.MAX_VALUE - d) / 10) return -1
            v = v * 10 + d
        }
        return v
    }

    internal fun isMifareClassicTrailerBlock(blockNum: Int): Boolean =
        if (blockNum < MIFARE_4K_LARGE_SECTOR_START) {
            blockNum % MIFARE_TRAILER_MOD == MIFARE_TRAILER_REM
        } else {
            (blockNum - MIFARE_4K_LARGE_SECTOR_START) % MIFARE_4K_LARGE_SECTOR_SIZE == MIFARE_4K_LARGE_SECTOR_TRAILER
        }

    fun bytesToSpacedHex(bytes: ByteArray): String {
        val n = bytes.size
        if (n == 0) return ""
        val out = CharArray(n * 3 - 1)
        var p = 0
        for (i in 0 until n) {
            if (i > 0) out[p++] = ' '
            val v = bytes[i].toInt() and BYTE_MASK
            out[p++] = HEX_UPPER[v ushr 4]
            out[p++] = HEX_UPPER[v and 0xF]
        }
        return String(out)
    }

    fun bytesToCompactHex(bytes: ByteArray): String {
        val n = bytes.size
        if (n == 0) return ""
        val out = CharArray(n * 2)
        var p = 0
        for (i in 0 until n) {
            val v = bytes[i].toInt() and BYTE_MASK
            out[p++] = HEX_UPPER[v ushr 4]
            out[p++] = HEX_UPPER[v and 0xF]
        }
        return String(out)
    }

    internal fun extractNdefFromTlv(memory: ByteArray): ByteArray? {
        var idx = 0
        while (idx < memory.size) {
            val tag = memory[idx].toInt() and BYTE_MASK
            when (tag) {
                TLV_NULL -> idx++
                TLV_TERMINATOR -> return null
                TLV_LOCK, TLV_MEM -> idx += skipTlvLength(memory, idx)
                TLV_NDEF -> return readNdefTlvPayload(memory, idx)
                else -> idx += skipTlvLength(memory, idx)
            }
        }
        return null
    }

    private fun skipTlvLength(memory: ByteArray, tagIdx: Int): Int {
        if (tagIdx + 1 >= memory.size) return memory.size - tagIdx
        val lenByte = memory[tagIdx + 1].toInt() and BYTE_MASK
        return if (lenByte == TLV_EXTENDED_LEN && tagIdx + TLV_EXTENDED_HEADER < memory.size) {
            val hi = memory[tagIdx + 2].toInt() and BYTE_MASK
            val lo = memory[tagIdx + TLV_EXTENDED_HEADER].toInt() and BYTE_MASK
            1 + TLV_EXTENDED_HEADER + ((hi shl BYTE_SHIFT) or lo)
        } else {
            2 + lenByte
        }
    }

    private fun readNdefTlvPayload(memory: ByteArray, tagIdx: Int): ByteArray? {
        if (tagIdx + 1 >= memory.size) return null
        val lenByte = memory[tagIdx + 1].toInt() and BYTE_MASK
        val start: Int
        val length: Int
        if (lenByte == TLV_EXTENDED_LEN && tagIdx + TLV_EXTENDED_HEADER < memory.size) {
            val hi = memory[tagIdx + 2].toInt() and BYTE_MASK
            val lo = memory[tagIdx + TLV_EXTENDED_HEADER].toInt() and BYTE_MASK
            start = tagIdx + 1 + TLV_EXTENDED_HEADER
            length = (hi shl BYTE_SHIFT) or lo
        } else {
            start = tagIdx + 2
            length = lenByte
        }
        if (length <= 0 || start + length > memory.size) return null
        return memory.copyOfRange(start, start + length)
    }

    private fun extractNdefFromCollected(
        pages: ArrayList<Pair<Int, ByteArray>>?,
        blocks: ArrayList<Pair<Int, ByteArray>>?,
    ): ByteArray? {
        if (!pages.isNullOrEmpty()) {
            pages.sortBy { it.first }
            extractNdefFromTlv(concatPairBytes(pages))?.let { return it }
        }
        if (!blocks.isNullOrEmpty()) {
            blocks.sortBy { it.first }
            extractNdefFromTlv(concatPairBytes(blocks))?.let { return it }
        }
        return null
    }

    private fun concatPairBytes(chunks: List<Pair<Int, ByteArray>>): ByteArray {
        var total = 0
        for (i in chunks.indices) total += chunks[i].second.size
        val out = ByteArray(total)
        var offset = 0
        for (i in chunks.indices) {
            val c = chunks[i].second
            c.copyInto(out, offset)
            offset += c.size
        }
        return out
    }

    private fun requiresStaticUid(deviceType: String, hasNdef: Boolean): Boolean {
        val lower = deviceType.lowercase(Locale.ROOT)
        if (lower.contains("mifare classic") || lower.contains("14443-3")) return true
        return !hasNdef && !lower.contains("14443-4") && !lower.contains("emv")
    }
}
