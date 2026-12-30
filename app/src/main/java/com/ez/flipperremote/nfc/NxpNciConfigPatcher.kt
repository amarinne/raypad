package com.ez.flipperremote.nfc

import java.util.Locale

private const val HEX_RADIX = 16
private const val BYTE_MASK = 0xFF
private const val NCI_SET_CONFIG_GID = 0x20
private const val NCI_SET_CONFIG_OID = 0x02
private const val NCI_HEADER_LEN = 4
private const val PARAM_LA_BIT_FRAME_SDD = 0x30
private const val PARAM_LA_PLATFORM_CONFIG = 0x31
private const val PARAM_LA_SEL_INFO = 0x32
private const val PARAM_LA_NFCID1 = 0x33
private const val SDD_MASK = 0x1F
private const val PLATFORM_MASK = 0x0F
private const val ISO_DEP_SAK_BIT = 0x20
private const val UID_LEN_SINGLE = 4
private const val UID_LEN_DOUBLE = 7
private const val UID_LEN_TRIPLE = 10

object NxpNciConfigPatcher {
    private val VALID_UID_LENGTHS = setOf(UID_LEN_SINGLE, UID_LEN_DOUBLE, UID_LEN_TRIPLE)
    private const val SCALAR_VALUE_PATTERN = """(?:0[xX][0-9A-Fa-f]+|\d+)"""
    private val INLINE_COMMENT_REGEX = Regex("""(?m)#.*$""")
    private val HEX_BYTE_TOKEN_REGEX = Regex("""^(?:0[xX])?[0-9A-Fa-f]{1,2}$""")
    private val NXP_CORE_CONF_REGEX = Regex("""(?m)^\s*NXP_CORE_CONF\s*=\s*\{([^}]*)\}""")
    private val NCI_RESET_TYPE_REGEX = Regex("""(?m)^\s*NCI_RESET_TYPE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val NFA_MAX_EE_SUPPORTED_REGEX = Regex("""(?m)^\s*NFA_MAX_EE_SUPPORTED\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val HOST_LISTEN_ENABLE_REGEX = Regex("""(?m)^\s*HOST_LISTEN_ENABLE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val UICC_LISTEN_TECH_MASK_REGEX = Regex("""(?m)^\s*UICC_LISTEN_TECH_MASK\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val P2P_LISTEN_TECH_MASK_REGEX = Regex("""(?m)^\s*P2P_LISTEN_TECH_MASK\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val ISO_DEP_MERGE_SAK_REGEX = Regex("""(?m)^\s*NXP_ISO_DEP_MERGE_SAK\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val SET_CONFIG_ALWAYS_REGEX = Regex("""(?m)^\s*NXP_SET_CONFIG_ALWAYS\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val DEFAULT_AID_ROUTE_REGEX = Regex("""(?m)^\s*DEFAULT_AID_ROUTE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val DEFAULT_ISODEP_ROUTE_REGEX = Regex("""(?m)^\s*DEFAULT_ISODEP_ROUTE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val DEFAULT_MIFARE_CLT_ROUTE_REGEX = Regex("""(?m)^\s*DEFAULT_MIFARE_CLT_ROUTE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val DEFAULT_OFFHOST_ROUTE_REGEX = Regex("""(?m)^\s*DEFAULT_OFFHOST_ROUTE\s*=\s*$SCALAR_VALUE_PATTERN""")
    private val HOST_LISTEN_TECH_MASK_REGEX = Regex("""(?m)^\s*HOST_LISTEN_TECH_MASK\s*=\s*$SCALAR_VALUE_PATTERN""")

    class PatchRequest(
        val uidBytes: ByteArray,
        val atqaBytes: ByteArray? = null,
        val sakByte: Byte? = null,
        val keepIsoDepSak: Boolean = false,
        val atqaIsMsbFirst: Boolean? = null,
    )

    fun patchNxpConf(originalText: String, request: PatchRequest): Result<String> {
        if (request.uidBytes.size !in VALID_UID_LENGTHS) {
            return Result.failure(
                IllegalArgumentException("UID must be 4, 7, or 10 bytes (got ${request.uidBytes.size})")
            )
        }
        val match = NXP_CORE_CONF_REGEX.find(originalText)
            ?: return Result.failure(IllegalStateException("NXP_CORE_CONF block not found in config"))
        val rawBytes = parseCommaHexBytes(match.groupValues[1])
            ?: return Result.failure(IllegalStateException("Invalid hex token in NXP_CORE_CONF"))
        if (rawBytes.size < NCI_HEADER_LEN ||
            rawBytes[0] != NCI_SET_CONFIG_GID ||
            rawBytes[1] != NCI_SET_CONFIG_OID
        ) {
            return Result.failure(IllegalStateException("Unexpected NXP_CORE_CONF NCI header"))
        }
        val tlvs = parseTlvs(rawBytes, startOffset = NCI_HEADER_LEN)
            ?: return Result.failure(IllegalStateException("Malformed TLV sequence in NXP_CORE_CONF"))
        val updatedTlvs = applyUidParams(tlvs, request)
        val payloadLen = 1 + updatedTlvs.sumOf { 2 + it.second.size }
        if (payloadLen > BYTE_MASK) {
            return Result.failure(
                IllegalArgumentException("NXP_CORE_CONF payload length ($payloadLen) exceeds 255-byte NCI limit")
            )
        }
        if (updatedTlvs.size > BYTE_MASK || updatedTlvs.any { it.second.size > BYTE_MASK }) {
            return Result.failure(
                IllegalArgumentException("NXP_CORE_CONF TLV count or value length exceeds 255-byte NCI limit")
            )
        }
        val formattedBlock = formatNxpCoreConfBlock(updatedTlvs, payloadLen)
        var patched = originalText.replaceRange(match.range, formattedBlock)
        patched = upsertLine(patched, SET_CONFIG_ALWAYS_REGEX, "NXP_SET_CONFIG_ALWAYS=0x01")
        patched = replaceIfPresent(
            patched,
            ISO_DEP_MERGE_SAK_REGEX,
            if (request.keepIsoDepSak) "NXP_ISO_DEP_MERGE_SAK=0x01" else "NXP_ISO_DEP_MERGE_SAK=0x00",
        )
        patched = replaceIfPresent(patched, DEFAULT_AID_ROUTE_REGEX, "DEFAULT_AID_ROUTE=0x00")
        patched = replaceIfPresent(patched, DEFAULT_ISODEP_ROUTE_REGEX, "DEFAULT_ISODEP_ROUTE=0x00")
        patched = replaceIfPresent(patched, DEFAULT_MIFARE_CLT_ROUTE_REGEX, "DEFAULT_MIFARE_CLT_ROUTE=0x00")
        patched = replaceIfPresent(patched, DEFAULT_OFFHOST_ROUTE_REGEX, "DEFAULT_OFFHOST_ROUTE=0x00")
        // Focus Host Listen on NFC-A (0x01) so multi-tech readers do not activate Type B or FeliCa instead of the static UID.
        patched = replaceIfPresent(patched, HOST_LISTEN_TECH_MASK_REGEX, "HOST_LISTEN_TECH_MASK=0x01")
        return Result.success(patched)
    }

    private fun replaceIfPresent(text: String, regex: Regex, replacement: String): String =
        if (regex.containsMatchIn(text)) regex.replace(text, replacement) else text

    private fun upsertLine(text: String, regex: Regex, replacement: String): String =
        if (regex.containsMatchIn(text)) {
            regex.replace(text, replacement)
        } else {
            val sep = if (text.isEmpty() || text.endsWith('\n')) "" else "\n"
            "$text$sep$replacement\n"
        }

    /**
     * Forces a fresh NCI config load and disables off-host NFCEEs (eSE/UICC) while static UID
     * emulation is active so OEM wallet services (e.g., HyperOS Mi Wallet eSE) cannot hijack
     * TECHNOLOGY_A / ISO-DEP routing away from the host's LA_NFCID1.
     */
    fun patchNciConf(originalNciConf: String): String {
        var patched = upsertLine(originalNciConf, NCI_RESET_TYPE_REGEX, "NCI_RESET_TYPE=0x00")
        patched = upsertLine(patched, NFA_MAX_EE_SUPPORTED_REGEX, "NFA_MAX_EE_SUPPORTED=0x00")
        patched = upsertLine(patched, HOST_LISTEN_ENABLE_REGEX, "HOST_LISTEN_ENABLE=0x01")
        patched = replaceIfPresent(patched, UICC_LISTEN_TECH_MASK_REGEX, "UICC_LISTEN_TECH_MASK=0x00")
        patched = upsertLine(patched, P2P_LISTEN_TECH_MASK_REGEX, "P2P_LISTEN_TECH_MASK=0x00")
        return patched
    }

    private fun parseCommaHexBytes(body: String): IntArray? {
        val stripped = INLINE_COMMENT_REGEX.replace(body, "")
        val tokens = stripped.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
        val out = IntArray(tokens.size)
        for (i in tokens.indices) {
            val token = tokens[i]
            if (!HEX_BYTE_TOKEN_REGEX.matches(token)) return null
            val parsed = token.removePrefix("0x").removePrefix("0X").toIntOrNull(HEX_RADIX) ?: return null
            out[i] = parsed and BYTE_MASK
        }
        return out
    }

    private fun parseTlvs(bytes: IntArray, startOffset: Int): MutableList<Pair<Int, IntArray>>? {
        val result = mutableListOf<Pair<Int, IntArray>>()
        var idx = startOffset
        while (idx < bytes.size) {
            if (idx + 1 >= bytes.size) return null
            val tag = bytes[idx]
            val len = bytes[idx + 1]
            if (idx + 2 + len > bytes.size) return null
            result.add(tag to bytes.copyOfRange(idx + 2, idx + 2 + len))
            idx += 2 + len
        }
        return result
    }

    private fun applyUidParams(
        tlvs: MutableList<Pair<Int, IntArray>>,
        request: PatchRequest,
    ): List<Pair<Int, IntArray>> {
        val uidInts = IntArray(request.uidBytes.size) { request.uidBytes[it].toInt() and BYTE_MASK }
        upsertTlv(tlvs, PARAM_LA_NFCID1, uidInts)

        request.atqaBytes?.takeIf { it.size >= 2 }?.let { atqa ->
            val b0 = atqa[0].toInt() and BYTE_MASK
            val b1 = atqa[1].toInt() and BYTE_MASK
            // Flipper v3 and v4 store ATQA MSB-first (00 04, 00 44, 03 04, 03 44); v2 & ISO air order are LSB-first (04 00, 44 00).
            val isMsbFirst = request.atqaIsMsbFirst ?: inferAtqaIsMsbFirst(b0, b1)
            val sddByte = if (isMsbFirst) b1 else b0
            val platformByte = if (isMsbFirst) b0 else b1
            val sdd = sddByte and SDD_MASK
            if (sdd != 0) upsertTlv(tlvs, PARAM_LA_BIT_FRAME_SDD, intArrayOf(sdd))
            upsertTlv(tlvs, PARAM_LA_PLATFORM_CONFIG, intArrayOf(platformByte and PLATFORM_MASK))
        }

        request.sakByte?.let { sak ->
            val rawSak = sak.toInt() and BYTE_MASK
            val resolvedSak = if (request.keepIsoDepSak) rawSak or ISO_DEP_SAK_BIT else rawSak
            upsertTlv(tlvs, PARAM_LA_SEL_INFO, intArrayOf(resolvedSak))
        }
        return tlvs
    }

    private fun inferAtqaIsMsbFirst(b0: Int, b1: Int): Boolean {
        val b0LooksSdd = isValidSddByte(b0)
        val b1LooksSdd = isValidSddByte(b1)
        if (b1LooksSdd && !b0LooksSdd) return true
        if (b0LooksSdd && !b1LooksSdd) return false
        return (b0 == 0 && (b1 and SDD_MASK) != 0) || ((b0 and 0xF0) == 0 && (b1 and 0xC0) != 0)
    }

    private fun isValidSddByte(b: Int): Boolean {
        val sdd = b and SDD_MASK
        val rfuBit5 = (b and 0x20) == 0
        val uidSizeValid = (b and 0xC0) != 0xC0
        return rfuBit5 && uidSizeValid && Integer.bitCount(sdd) == 1
    }

    private fun upsertTlv(tlvs: MutableList<Pair<Int, IntArray>>, tag: Int, value: IntArray) {
        val idx = tlvs.indexOfFirst { it.first == tag }
        if (idx >= 0) tlvs[idx] = tag to value else tlvs.add(tag to value)
    }

    private fun formatNxpCoreConfBlock(
        tlvs: List<Pair<Int, IntArray>>,
        payloadLen: Int = 1 + tlvs.sumOf { 2 + it.second.size },
    ): String {
        val sb = StringBuilder()
        sb.append(
            String.format(
                Locale.ROOT,
                "NXP_CORE_CONF={ 20, 02, %02X, %02X,\n",
                payloadLen and BYTE_MASK,
                tlvs.size and BYTE_MASK,
            )
        )
        tlvs.forEachIndexed { idx, (tag, value) ->
            val bytes = buildList {
                add(tag)
                add(value.size)
                value.forEach { add(it) }
            }.joinToString(", ") { b -> String.format(Locale.ROOT, "%02X", b and BYTE_MASK) }
            val trailing = if (idx < tlvs.lastIndex) "," else ""
            sb.append("        ").append(bytes).append(trailing).append('\n')
        }
        sb.append("        }")
        return sb.toString()
    }
}
