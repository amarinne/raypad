package com.ez.flipperremote.nfc

import java.nio.charset.StandardCharsets

private const val BYTE_MASK = 0xFF
private const val BYTE_SHIFT = 8
private const val MIN_APDU_LEN = 4
private const val INS_SELECT = 0xA4
private const val INS_READ_BINARY = 0xB0
private const val P1_SELECT_BY_NAME = 0x04
private const val P1_SELECT_BY_FILE_ID = 0x00
private const val FILE_CC = 0xE103
private const val FILE_NDEF = 0xE104
private const val MAX_NDEF_FILE_LEN = 0x0400
private const val MAX_CC_NDEF_FILE_LEN = 0xFFFF
private const val NDEF_HEADER_SR_WELL_KNOWN = 0xD1
private const val NDEF_HEADER_LONG_WELL_KNOWN = 0xC1
private const val SHORT_RECORD_LIMIT = 255
private const val LANG_CODE_EN_LEN = 2
private const val CC_MAX_R_APDU_HI = 0x00
private const val CC_MAX_R_APDU_LO = 0xFF
private const val CC_MAX_C_APDU_HI = 0x00
private const val CC_MAX_C_APDU_LO = 0xFF
private const val MAX_SINGLE_LE = 256
private const val APDU_OFFSET_LC = 4
private const val APDU_DATA_START = 5

class Type4NdefApduProcessor(
    private val cardUidBytes: ByteArray,
    ndefMessageBytes: ByteArray,
) {
    private val ndefFileBytes: ByteArray = buildNdefFile(ndefMessageBytes)
    private val ccFileV2Bytes: ByteArray = buildCapabilityContainer(ndefFileBytes.size, mappingVersion = 0x20)
    private val ccFileV1Bytes: ByteArray = buildCapabilityContainer(ndefFileBytes.size, mappingVersion = 0x10)
    private var selectedFile: SelectedFile = SelectedFile.NONE
    private var useV1Mapping: Boolean = false

    fun processCommandApdu(apdu: ByteArray): ByteArray {
        if (apdu.size < MIN_APDU_LEN) return SW_WRONG_LENGTH
        return when (apdu[1].toInt() and BYTE_MASK) {
            INS_SELECT -> handleSelect(apdu)
            INS_READ_BINARY -> handleReadBinary(apdu)
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    fun resetSession() {
        selectedFile = SelectedFile.NONE
        useV1Mapping = false
    }

    private fun handleSelect(apdu: ByteArray): ByteArray {
        val p1 = apdu[2].toInt() and BYTE_MASK
        val data = extractCommandData(apdu) ?: return SW_WRONG_LENGTH
        return when (p1) {
            P1_SELECT_BY_NAME -> handleSelectByAid(data)
            P1_SELECT_BY_FILE_ID -> handleSelectByFileId(data)
            else -> SW_FILE_NOT_FOUND
        }
    }

    private fun handleSelectByAid(aid: ByteArray): ByteArray {
        selectedFile = SelectedFile.NONE
        if (aid.contentEquals(AID_NDEF_TYPE4)) {
            useV1Mapping = false
            return SW_OK
        }
        if (aid.contentEquals(AID_NDEF_TYPE4_V1)) {
            useV1Mapping = true
            return SW_OK
        }
        if (aid.contentEquals(AID_FLIPPER_REMOTE)) return cardUidBytes + SW_OK
        return SW_FILE_NOT_FOUND
    }

    private fun handleSelectByFileId(fileIdBytes: ByteArray): ByteArray {
        if (fileIdBytes.size != 2) return SW_FILE_NOT_FOUND
        val fileId = ((fileIdBytes[0].toInt() and BYTE_MASK) shl BYTE_SHIFT) or
            (fileIdBytes[1].toInt() and BYTE_MASK)
        return when (fileId) {
            FILE_CC -> {
                selectedFile = SelectedFile.CC
                SW_OK
            }

            FILE_NDEF -> {
                selectedFile = SelectedFile.NDEF
                SW_OK
            }

            else -> {
                selectedFile = SelectedFile.NONE
                SW_FILE_NOT_FOUND
            }
        }
    }

    private fun handleReadBinary(apdu: ByteArray): ByteArray {
        val target = when (selectedFile) {
            SelectedFile.CC -> if (useV1Mapping) ccFileV1Bytes else ccFileV2Bytes
            SelectedFile.NDEF -> ndefFileBytes
            SelectedFile.NONE -> return SW_FILE_NOT_FOUND
        }
        val offset = ((apdu[2].toInt() and BYTE_MASK) shl BYTE_SHIFT) or
            (apdu[3].toInt() and BYTE_MASK)
        if (offset >= target.size) return SW_WRONG_P1_P2
        val requested = when {
            apdu.size >= 7 && (apdu[APDU_OFFSET_LC].toInt() and BYTE_MASK) == 0 -> {
                val extLe = ((apdu[5].toInt() and BYTE_MASK) shl BYTE_SHIFT) or
                    (apdu[6].toInt() and BYTE_MASK)
                if (extLe == 0) 65_536 else extLe
            }
            apdu.size > APDU_OFFSET_LC -> {
                val le = apdu[APDU_OFFSET_LC].toInt() and BYTE_MASK
                if (le == 0) MAX_SINGLE_LE else le
            }
            else -> target.size - offset
        }
        val end = (offset + requested).coerceAtMost(target.size)
        return target.copyOfRange(offset, end) + SW_OK
    }

    private fun extractCommandData(apdu: ByteArray): ByteArray? {
        if (apdu.size <= APDU_OFFSET_LC) return null
        val lc = apdu[APDU_OFFSET_LC].toInt() and BYTE_MASK
        if (apdu.size < APDU_DATA_START + lc) return null
        return apdu.copyOfRange(APDU_DATA_START, APDU_DATA_START + lc)
    }

    private enum class SelectedFile { NONE, CC, NDEF }

    companion object {
        const val MAX_NDEF_MESSAGE_LEN = MAX_CC_NDEF_FILE_LEN - 2
        const val AID_NDEF_TYPE4_HEX = "D2760000850101"
        const val AID_NDEF_TYPE4_V1_HEX = "D2760000850100"
        const val AID_FLIPPER_REMOTE_HEX = "F0464C4950504552"

        val AID_NDEF_TYPE4: ByteArray = FlipperNfcCardParser.hexToBytes(AID_NDEF_TYPE4_HEX)
        val AID_NDEF_TYPE4_V1: ByteArray = FlipperNfcCardParser.hexToBytes(AID_NDEF_TYPE4_V1_HEX)
        val AID_FLIPPER_REMOTE: ByteArray = FlipperNfcCardParser.hexToBytes(AID_FLIPPER_REMOTE_HEX)

        val SW_OK: ByteArray = byteArrayOf(0x90.toByte(), 0x00)
        val SW_FILE_NOT_FOUND: ByteArray = byteArrayOf(0x6A, 0x82.toByte())
        val SW_WRONG_P1_P2: ByteArray = byteArrayOf(0x6B, 0x00)
        val SW_WRONG_LENGTH: ByteArray = byteArrayOf(0x67, 0x00)
        val SW_INS_NOT_SUPPORTED: ByteArray = byteArrayOf(0x6D, 0x00)

        fun forCardProfile(card: NfcCardProfile): Type4NdefApduProcessor {
            val uid = FlipperNfcCardParser.hexToBytes(card.uidHex)
            val ndef = card.ndefHex?.let(FlipperNfcCardParser::hexToBytes)?.takeIf { it.isNotEmpty() }
                ?: buildTextNdefMessage("${card.title} (${card.uidHex})")
            return Type4NdefApduProcessor(uid, ndef)
        }

        fun buildTextNdefMessage(text: String): ByteArray {
            val langBytes = "en".toByteArray(StandardCharsets.US_ASCII)
            val textBytes = text.toByteArray(StandardCharsets.UTF_8)
            val payload = ByteArray(1 + LANG_CODE_EN_LEN + textBytes.size)
            payload[0] = (LANG_CODE_EN_LEN and 0x3F).toByte()
            langBytes.copyInto(payload, 1)
            textBytes.copyInto(payload, 1 + LANG_CODE_EN_LEN)
            return wrapWellKnownRecord('T'.code.toByte(), payload)
        }

        private fun wrapWellKnownRecord(typeByte: Byte, payload: ByteArray): ByteArray =
            if (payload.size <= SHORT_RECORD_LIMIT) {
                byteArrayOf(
                    NDEF_HEADER_SR_WELL_KNOWN.toByte(),
                    0x01,
                    payload.size.toByte(),
                    typeByte,
                ) + payload
            } else {
                val len = payload.size
                byteArrayOf(
                    NDEF_HEADER_LONG_WELL_KNOWN.toByte(),
                    0x01,
                    ((len ushr 24) and BYTE_MASK).toByte(),
                    ((len ushr 16) and BYTE_MASK).toByte(),
                    ((len ushr 8) and BYTE_MASK).toByte(),
                    (len and BYTE_MASK).toByte(),
                    typeByte,
                ) + payload
            }

        private fun buildNdefFile(ndefMessage: ByteArray): ByteArray {
            val len = ndefMessage.size.coerceAtMost(MAX_NDEF_MESSAGE_LEN)
            val out = ByteArray(2 + len)
            out[0] = ((len ushr BYTE_SHIFT) and BYTE_MASK).toByte()
            out[1] = (len and BYTE_MASK).toByte()
            ndefMessage.copyInto(out, destinationOffset = 2, startIndex = 0, endIndex = len)
            return out
        }

        private fun buildCapabilityContainer(ndefFileLength: Int, mappingVersion: Int): ByteArray {
            val maxSize = ndefFileLength.coerceIn(MAX_NDEF_FILE_LEN, MAX_CC_NDEF_FILE_LEN)
            return byteArrayOf(
                0x00, 0x0F, mappingVersion.toByte(),
                CC_MAX_R_APDU_HI.toByte(), CC_MAX_R_APDU_LO.toByte(),
                CC_MAX_C_APDU_HI.toByte(), CC_MAX_C_APDU_LO.toByte(),
                0x04, 0x06, 0xE1.toByte(), 0x04,
                ((maxSize ushr BYTE_SHIFT) and BYTE_MASK).toByte(),
                (maxSize and BYTE_MASK).toByte(),
                0x00, 0xFF.toByte(),
            )
        }
    }
}
