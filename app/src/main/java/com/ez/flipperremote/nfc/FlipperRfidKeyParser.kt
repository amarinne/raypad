package com.ez.flipperremote.nfc

private const val BYTE_MASK = 0xFFL
private const val EM4100_LEN = 5
private const val H10301_LEN = 3

object FlipperRfidKeyParser {
    fun parse(
        id: String,
        title: String,
        content: String,
    ): RfidKeyProfile? {
        val len = content.length
        if (len == 0) return null
        var rawType: String? = null
        var dataStart = -1
        var dataEnd = -1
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

            if (kLen == 4 && content.regionMatches(s, "Data", 0, 4)) {
                dataStart = vs
                dataEnd = e
            } else if (kLen == 8 && content.regionMatches(s, "Key type", 0, 8)) {
                rawType = content.substring(vs, e)
            }
        }
        if (dataStart < 0) return null
        val dataBytes = FlipperNfcCardParser.parseHexBytes(content, dataStart, dataEnd, preserveUnknownAsZero = false)
        if (dataBytes.isEmpty()) return null
        val keyType = rawType?.ifEmpty { null } ?: "125 kHz"
        return RfidKeyProfile(
            id = id,
            title = title,
            keyType = keyType,
            dataHex = FlipperNfcCardParser.bytesToSpacedHex(dataBytes),
            compactHex = FlipperNfcCardParser.bytesToCompactHex(dataBytes),
            decimalReference = formatDecimalReference(keyType, dataBytes),
        )
    }

    fun buildFlipperRfidFile(
        keyType: String,
        dataBytes: ByteArray,
    ): String = buildString {
        appendLine("Filetype: Flipper RFID key")
        appendLine("Version: 1")
        appendLine("Key type: $keyType")
        appendLine("Data: ${FlipperNfcCardParser.bytesToSpacedHex(dataBytes)}")
    }

    internal fun formatDecimalReference(keyType: String, data: ByteArray): String? {
        if (keyType.length >= 6 && keyType.regionMatches(0, "EM4100", 0, 6, ignoreCase = true) && data.size == EM4100_LEN) {
            val id32 = ((data[1].toLong() and BYTE_MASK) shl 24) or
                ((data[2].toLong() and BYTE_MASK) shl 16) or
                ((data[3].toLong() and BYTE_MASK) shl 8) or
                (data[4].toLong() and BYTE_MASK)
            val fc = data[2].toInt() and 0xFF
            val card = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
            val sb = StringBuilder(28)
            sb.append("ID ")
            appendZeroPadded(sb, id32, 10)
            sb.append(" · FC ")
            appendZeroPadded(sb, fc.toLong(), 3)
            sb.append(',')
            appendZeroPadded(sb, card.toLong(), 5)
            return sb.toString()
        }
        if (keyType.length >= 6 && keyType.regionMatches(0, "H10301", 0, 6, ignoreCase = true) && data.size == H10301_LEN) {
            val fc = data[0].toInt() and 0xFF
            val card = ((data[1].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
            val sb = StringBuilder(24)
            sb.append("FC ")
            appendZeroPadded(sb, fc.toLong(), 3)
            sb.append(" · Card ")
            appendZeroPadded(sb, card.toLong(), 5)
            return sb.toString()
        }
        return null
    }

    private fun appendZeroPadded(sb: StringBuilder, value: Long, width: Int) {
        val s = value.toString()
        for (i in s.length until width) sb.append('0')
        sb.append(s)
    }
}
