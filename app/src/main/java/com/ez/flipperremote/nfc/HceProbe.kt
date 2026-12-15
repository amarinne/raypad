package com.ez.flipperremote.nfc

import java.nio.charset.StandardCharsets

private const val BYTE_MASK = 0xFF
private const val BYTE_SHIFT = 8
private const val SW_LEN = 2
private const val NLEN_SIZE = 2
private const val MAX_READ_CHUNK = 0xF0
private const val TEXT_STATUS_LANG_MASK = 0x3F
private const val TEXT_STATUS_UTF16 = 0x80
private const val NDEF_TNF_MASK = 0x07
private const val NDEF_TNF_WELL_KNOWN = 0x01
private const val NDEF_FLAG_SR = 0x10
private const val NDEF_FLAG_IL = 0x08
private const val TEXT_TYPE = 'T'.code

/** What a reader phone learns from another phone running RayPad emulation. */
data class HceProbeResult(
    val cardUidHex: String,
    val ndefText: String?,
)

/**
 * Reader-side check for RayPad emulation: SELECT the custom HCE AID, then read the
 * Type 4 NDEF file. Returns null when the tag is not a phone emulating through RayPad.
 */
object HceProbe {
    fun run(transceive: (ByteArray) -> ByteArray): HceProbeResult? {
        val uidReply = transceive(selectAid(Type4NdefApduProcessor.AID_FLIPPER_REMOTE))
        if (!isOk(uidReply) || uidReply.size <= SW_LEN) return null
        val uid = uidReply.copyOfRange(0, uidReply.size - SW_LEN)
        return HceProbeResult(
            cardUidHex = FlipperNfcCardParser.bytesToSpacedHex(uid),
            ndefText = runCatching { readNdef(transceive) }.getOrNull()?.let(::parseTextRecord),
        )
    }

    internal fun readNdef(transceive: (ByteArray) -> ByteArray): ByteArray? {
        if (!isOk(transceive(selectAid(Type4NdefApduProcessor.AID_NDEF_TYPE4)))) return null
        if (!isOk(transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)))) return null
        val nlen = readBinary(transceive, 0, NLEN_SIZE) ?: return null
        if (nlen.size < NLEN_SIZE) return null
        val len = ((nlen[0].toInt() and BYTE_MASK) shl BYTE_SHIFT) or (nlen[1].toInt() and BYTE_MASK)
        if (len == 0 || len > Type4NdefApduProcessor.MAX_NDEF_MESSAGE_LEN) return null
        val out = ByteArray(len)
        var pos = 0
        while (pos < len) {
            val remaining = len - pos
            val chunk = readBinary(transceive, NLEN_SIZE + pos, minOf(MAX_READ_CHUNK, remaining)) ?: return null
            if (chunk.isEmpty() || chunk.size > remaining) return null
            chunk.copyInto(out, pos)
            pos += chunk.size
        }
        return out
    }

    private fun readBinary(transceive: (ByteArray) -> ByteArray, offset: Int, le: Int): ByteArray? {
        val reply = transceive(
            byteArrayOf(
                0x00, 0xB0.toByte(),
                ((offset ushr BYTE_SHIFT) and BYTE_MASK).toByte(),
                (offset and BYTE_MASK).toByte(),
                le.toByte(),
            ),
        )
        return if (isOk(reply)) reply.copyOfRange(0, reply.size - SW_LEN) else null
    }

    internal fun parseTextRecord(msg: ByteArray): String? {
        if (msg.size < 5) return null
        val header = msg[0].toInt() and BYTE_MASK
        if ((header and NDEF_TNF_MASK) != NDEF_TNF_WELL_KNOWN) return null
        if ((header and NDEF_FLAG_IL) != 0) return null
        val typeLen = msg[1].toInt() and BYTE_MASK
        if (typeLen != 1) return null

        val isShortRecord = (header and NDEF_FLAG_SR) != 0
        val payloadLen: Int
        val typeOffset: Int
        if (isShortRecord) {
            payloadLen = msg[2].toInt() and BYTE_MASK
            typeOffset = 3
        } else {
            if (msg.size < 8) return null
            val lenLong = ((msg[2].toLong() and 0xFFL) shl 24) or
                ((msg[3].toLong() and 0xFFL) shl 16) or
                ((msg[4].toLong() and 0xFFL) shl 8) or
                (msg[5].toLong() and 0xFFL)
            if (lenLong > (msg.size - 6 - typeLen).toLong()) return null
            payloadLen = lenLong.toInt()
            typeOffset = 6
        }
        val payloadStart = typeOffset + typeLen
        if (msg.size <= typeOffset || (msg[typeOffset].toInt() and BYTE_MASK) != TEXT_TYPE) return null
        if (payloadLen < 1 || payloadStart + payloadLen > msg.size) return null
        val status = msg[payloadStart].toInt() and BYTE_MASK
        val textStart = payloadStart + 1 + (status and TEXT_STATUS_LANG_MASK)
        val payloadEnd = payloadStart + payloadLen
        if (textStart > payloadEnd) return null
        val charset = if (status and TEXT_STATUS_UTF16 != 0) StandardCharsets.UTF_16 else StandardCharsets.UTF_8
        return String(msg, textStart, payloadEnd - textStart, charset)
    }

    private fun selectAid(aid: ByteArray): ByteArray =
        byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()) + aid + byteArrayOf(0x00)

    private fun isOk(reply: ByteArray): Boolean =
        reply.size >= SW_LEN &&
            reply[reply.size - 2] == 0x90.toByte() &&
            reply[reply.size - 1] == 0x00.toByte()
}

/** Scan result line for a reader phone; equal UIDs mean Root Static UID reached the controller. */
fun hceProbeMessage(probe: HceProbeResult, readerUidHex: String): String =
    if (probe.cardUidHex.equals(readerUidHex, ignoreCase = true)) {
        "HCE works · static UID ${probe.cardUidHex}"
    } else {
        "HCE works · reader UID $readerUidHex (card ${probe.cardUidHex})"
    }
