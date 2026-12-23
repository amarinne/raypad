package com.ez.flipperremote.catalog

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.model.DeviceCategory
import java.util.Locale

@Immutable
data class CatalogSource(
    val id: Int,
    val name: String,
    val repo: String,
    val rev: String,
)

@Immutable
class ParsedCommandGroup private constructor(
    val protocolAddress: String,
    internal val rawCmdsCsv: String?,
    internal val ownerButtons: List<String>?,
    precomputedCommands: Set<String>?,
    precomputedCommandButtons: Map<String, List<String>>?,
) {
    constructor(
        protocolAddress: String,
        commands: Set<String>,
        commandButtons: Map<String, List<String>> = emptyMap(),
    ) : this(
        protocolAddress = protocolAddress,
        rawCmdsCsv = null,
        ownerButtons = null,
        precomputedCommands = commands,
        precomputedCommandButtons = commandButtons,
    )

    internal constructor(
        protocolAddress: String,
        rawCmdsCsv: String,
        ownerButtons: List<String>,
    ) : this(
        protocolAddress = protocolAddress,
        rawCmdsCsv = rawCmdsCsv,
        ownerButtons = ownerButtons,
        precomputedCommands = null,
        precomputedCommandButtons = null,
    )

    @Volatile
    private var _commands: Set<String>? = precomputedCommands

    @Volatile
    private var _commandButtons: Map<String, List<String>>? = precomputedCommandButtons

    val commands: Set<String>
        get() = _commands ?: parseCommandsOnly().also { _commands = it }

    val commandButtons: Map<String, List<String>>
        get() = _commandButtons ?: parseButtonsOnly().also { _commandButtons = it }

    internal fun containsCommand(cmd: String, altCmd: String? = null): Boolean {
        _commands?.let { cmds ->
            return cmd in cmds || (altCmd != null && altCmd in cmds)
        }
        val csv = rawCmdsCsv ?: return false
        val len = csv.length
        val cmdLen = cmd.length
        if (len == 0 || cmdLen == 0) return false
        val c0 = cmd[0]
        var pos = 0
        if (cmdLen == 2) {
            val c1 = cmd[1]
            val checkAlt4 = altCmd != null && altCmd.length == 4 && altCmd[0] == c0 && altCmd[1] == c1
            val a2 = if (checkAlt4) altCmd[2] else '\u0000'
            val a3 = if (checkAlt4) altCmd[3] else '\u0000'
            while (pos < len) {
                if (pos + 2 <= len && csv[pos] == c0 && csv[pos + 1] == c1) {
                    val after = pos + 2
                    if (after == len || csv[after] == ',' || csv[after] == '@') return true
                    if (checkAlt4 && pos + 4 <= len && csv[after] == a2 && csv[after + 1] == a3) {
                        val after4 = pos + 4
                        if (after4 == len || csv[after4] == ',' || csv[after4] == '@') return true
                    }
                }
                val comma = csv.indexOf(',', pos)
                if (comma < 0) return false
                pos = comma + 1
            }
            return false
        }
        val checkAlt2 = altCmd != null && altCmd.length == 2 && cmdLen == 4 && altCmd[0] == c0 && altCmd[1] == cmd[1]
        while (pos < len) {
            if (pos + 2 <= len && csv[pos] == c0) {
                if (pos + cmdLen <= len && csv.regionMatches(pos, cmd, 0, cmdLen)) {
                    val after = pos + cmdLen
                    if (after == len || csv[after] == ',' || csv[after] == '@') return true
                }
                if (checkAlt2 && csv[pos + 1] == altCmd[1]) {
                    val after2 = pos + 2
                    if (after2 == len || csv[after2] == ',' || csv[after2] == '@') return true
                }
            }
            val comma = csv.indexOf(',', pos)
            if (comma < 0) return false
            pos = comma + 1
        }
        return false
    }

    /**
     * Single-pass scan marking matched 1-byte commands (0x00..0xFF) present in this group
     * against a 256-bit target bitset (`targetMask[0..3]`), ORing hits into `hitMask[0..3]`.
     * For NEC/NECEXT groups, also recognizes inverted 4-char commands `b2b3` where `b2 xor b3 == 0xFF`.
     */
    internal fun collectByteCommandHits(targetMask: LongArray, hitMask: LongArray) {
        val allowInvertedNecCmd = protocolAddress.startsWith("NECEXT:") || protocolAddress.startsWith("NEC:")
        val csv = rawCmdsCsv
        if (csv != null) {
            val len = csv.length
            var pos = 0
            while (pos < len) {
                val p2 = pos + 2
                var b = -1
                val nextPos: Int
                if (p2 <= len && (p2 == len || csv[p2] == ',' || csv[p2] == '@')) {
                    b = ParsedCommandKey.parseHexByte(csv, pos)
                    nextPos = when {
                        p2 == len -> len
                        csv[p2] == ',' -> p2 + 1
                        else -> {
                            val comma = csv.indexOf(',', p2 + 1)
                            if (comma < 0) len else comma + 1
                        }
                    }
                } else {
                    val comma = csv.indexOf(',', pos).let { if (it < 0) len else it }
                    val p4 = pos + 4
                    if (allowInvertedNecCmd && p4 <= comma && (p4 == comma || csv[p4] == '@')) {
                        val b2 = ParsedCommandKey.parseHexByte(csv, pos)
                        val b3 = ParsedCommandKey.parseHexByte(csv, pos + 2)
                        if (b2 >= 0 && b3 >= 0 && (b2 xor b3) == 0xFF) b = b2
                    }
                    nextPos = if (comma < len) comma + 1 else len
                }
                if (b >= 0) {
                    val word = b ushr 6
                    val bit = 1L shl (b and 63)
                    if ((targetMask[word] and bit) != 0L) {
                        hitMask[word] = hitMask[word] or bit
                    }
                }
                pos = nextPos
            }
            return
        }
        for (cmd in commands) {
            var b = -1
            if (cmd.length == 2) {
                b = ParsedCommandKey.parseHexByte(cmd, 0)
            } else if (allowInvertedNecCmd && cmd.length == 4) {
                val b2 = ParsedCommandKey.parseHexByte(cmd, 0)
                val b3 = ParsedCommandKey.parseHexByte(cmd, 2)
                if (b2 >= 0 && b3 >= 0 && (b2 xor b3) == 0xFF) b = b2
            }
            if (b >= 0) {
                val word = b ushr 6
                val bit = 1L shl (b and 63)
                if ((targetMask[word] and bit) != 0L) {
                    hitMask[word] = hitMask[word] or bit
                }
            }
        }
    }

    /**
     * Single-pass combined membership + button lookup, optionally checking an NEC alternate
     * command representation (`altCmd`, sharing the same first 2 hex chars) in the same scan.
     * Prefers [cmd] over [altCmd] if both are present in the group.
     * Returns `null` if neither command is in this group.
     */
    internal fun findButtonsIfContainsCommand(cmd: String, altCmd: String? = null): List<String>? {
        _commands?.let { cmds ->
            if (cmd in cmds) return commandButtons[cmd].orEmpty()
            if (altCmd != null && altCmd in cmds) return commandButtons[altCmd].orEmpty()
            return null
        }
        val csv = rawCmdsCsv ?: return null
        val len = csv.length
        val cmdLen = cmd.length
        if (len == 0 || cmdLen == 0) return null
        val c0 = cmd[0]
        var pos = 0
        var altFound = false
        var altAtStart = -1
        var altAtEnd = -1
        if (cmdLen == 2) {
            val c1 = cmd[1]
            val checkAlt4 = altCmd != null && altCmd.length == 4 && altCmd[0] == c0 && altCmd[1] == c1
            val a2 = if (checkAlt4) altCmd[2] else '\u0000'
            val a3 = if (checkAlt4) altCmd[3] else '\u0000'
            while (pos < len) {
                if (pos + 2 <= len && csv[pos] == c0 && csv[pos + 1] == c1) {
                    val after = pos + 2
                    if (after == len || csv[after] == ',') return emptyList()
                    if (csv[after] == '@') {
                        val buttons = ownerButtons
                        if (buttons.isNullOrEmpty()) return emptyList()
                        val comma = csv.indexOf(',', after + 1).let { if (it < 0) len else it }
                        return IrdbIndexEngine.resolveButtonIndicesSlice(csv, after + 1, comma, buttons)
                    }
                    if (!altFound && checkAlt4 && pos + 4 <= len && csv[after] == a2 && csv[after + 1] == a3) {
                        val after4 = pos + 4
                        if (after4 == len || csv[after4] == ',') {
                            altFound = true
                        } else if (csv[after4] == '@') {
                            altFound = true
                            altAtStart = after4 + 1
                            val comma = csv.indexOf(',', after4 + 1).let { if (it < 0) len else it }
                            altAtEnd = comma
                            pos = if (comma < len) comma + 1 else len
                            continue
                        }
                    }
                }
                val comma = csv.indexOf(',', pos)
                if (comma < 0) break
                pos = comma + 1
            }
            if (!altFound) return null
            val buttons = ownerButtons
            return if (altAtStart >= 0 && !buttons.isNullOrEmpty()) {
                IrdbIndexEngine.resolveButtonIndicesSlice(csv, altAtStart, altAtEnd, buttons)
            } else {
                emptyList()
            }
        }
        val checkAlt2 = altCmd != null && altCmd.length == 2 && cmdLen == 4 && altCmd[0] == c0 && altCmd[1] == cmd[1]
        while (pos < len) {
            val comma = csv.indexOf(',', pos).let { if (it < 0) len else it }
            if (pos + 2 <= comma && csv[pos] == c0) {
                if (pos + cmdLen <= comma && csv.regionMatches(pos, cmd, 0, cmdLen)) {
                    val after = pos + cmdLen
                    if (after == comma) return emptyList()
                    if (csv[after] == '@') {
                        val buttons = ownerButtons
                        return if (buttons.isNullOrEmpty()) {
                            emptyList()
                        } else {
                            IrdbIndexEngine.resolveButtonIndicesSlice(csv, after + 1, comma, buttons)
                        }
                    }
                } else if (!altFound && checkAlt2 && csv[pos + 1] == altCmd[1]) {
                    val after2 = pos + 2
                    if (after2 == comma) {
                        altFound = true
                    } else if (csv[after2] == '@') {
                        altFound = true
                        altAtStart = after2 + 1
                        altAtEnd = comma
                    }
                }
            }
            if (comma >= len) break
            pos = comma + 1
        }
        if (!altFound) return null
        val buttons = ownerButtons
        return if (altAtStart >= 0 && !buttons.isNullOrEmpty()) {
            IrdbIndexEngine.resolveButtonIndicesSlice(csv, altAtStart, altAtEnd, buttons)
        } else {
            emptyList()
        }
    }

    /**
     * Computes a 64-bit Bloom filter over the first byte (mod 64) of all commands in this group.
     * For 1-byte hex commands `XX` (or 2-byte `XXYY`), sets bit `(XX and 63)`.
     */
    internal fun computeCmdBloom64(): Long {
        var mask = 0L
        val csv = rawCmdsCsv
        if (csv != null) {
            val len = csv.length
            var pos = 0
            while (pos < len) {
                if (pos + 2 <= len) {
                    val b = ParsedCommandKey.parseHexByte(csv, pos)
                    if (b >= 0) mask = mask or (1L shl (b and 63))
                }
                val comma = csv.indexOf(',', pos)
                if (comma < 0) break
                pos = comma + 1
            }
            return mask
        }
        for (cmd in commands) {
            if (cmd.length >= 2) {
                val b = ParsedCommandKey.parseHexByte(cmd, 0)
                if (b >= 0) mask = mask or (1L shl (b and 63))
            }
        }
        return mask
    }

    private fun parseCommandsOnly(): Set<String> {
        val csv = rawCmdsCsv ?: return emptySet()
        if (csv.isEmpty()) return emptySet()
        val cmds = HashSet<String>(16)
        var start = 0
        val len = csv.length
        while (start < len) {
            var comma = csv.indexOf(',', start)
            if (comma < 0) comma = len
            if (comma > start) {
                val at = indexOfCharInRange(csv, '@', start, comma)
                val cmdEnd = if (at > start) at else comma
                cmds.add(csv.substring(start, cmdEnd))
            }
            start = comma + 1
        }
        return cmds
    }

    private fun parseButtonsOnly(): Map<String, List<String>> {
        val csv = rawCmdsCsv ?: return emptyMap()
        val buttons = ownerButtons
        if (csv.isEmpty() || buttons.isNullOrEmpty()) return emptyMap()
        var map: HashMap<String, List<String>>? = null
        var start = 0
        val len = csv.length
        while (start < len) {
            var comma = csv.indexOf(',', start)
            if (comma < 0) comma = len
            if (comma > start) {
                val at = indexOfCharInRange(csv, '@', start, comma)
                if (at > start) {
                    val names = IrdbIndexEngine.resolveButtonIndicesSlice(csv, at + 1, comma, buttons)
                    if (names.isNotEmpty()) {
                        val target = map ?: HashMap<String, List<String>>(8).also { map = it }
                        target[csv.substring(start, at)] = names
                    }
                }
            }
            start = comma + 1
        }
        return map ?: emptyMap()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedCommandGroup) return false
        return protocolAddress == other.protocolAddress &&
            commands == other.commands &&
            commandButtons == other.commandButtons
    }

    override fun hashCode(): Int {
        var result = protocolAddress.hashCode()
        result = 31 * result + commands.hashCode()
        result = 31 * result + commandButtons.hashCode()
        return result
    }

    companion object {
        private fun indexOfCharInRange(s: String, ch: Char, start: Int, end: Int): Int {
            for (i in start until end) {
                if (s[i] == ch) return i
            }
            return -1
        }
    }
}

@Immutable
data class IrdbRemoteEntry(
    val path: String,
    val category: String,
    val brand: String,
    val model: String,
    val buttons: List<String> = emptyList(),
    val fingerprints: List<String> = emptyList(),
    val isAc: Boolean = false,
    val sourceId: Int = SOURCE_FLIPPER_IRDB,
    val sourceName: String = "Flipper-IRDB",
    val totalButtonCount: Int = buttons.size,
    val commandGroups: List<ParsedCommandGroup> = emptyList(),
    internal val rawSigTokens: List<String> = emptyList(),
    internal val explicitRawSignatureButtons: Map<String, List<String>>? = null,
    val deviceCategory: DeviceCategory = DeviceCategory.fromCatalogCategory(category),
    val exactSignalHash: String? = null,
) {
    @Volatile
    private var _brandLower: String? = null

    @Volatile
    private var _modelLower: String? = null

    @Volatile
    private var _categoryLower: String? = null

    @Volatile
    private var _sourceLower: String? = null

    internal val brandLower: String
        get() = _brandLower ?: asciiLowercase(brand).also { _brandLower = it }

    internal val modelLower: String
        get() = _modelLower ?: asciiLowercase(model).also { _modelLower = it }

    internal val categoryLower: String
        get() = _categoryLower ?: asciiLowercase(category).also { _categoryLower = it }

    internal val sourceLower: String
        get() = _sourceLower ?: resolveSourceLower(sourceId, sourceName).also { _sourceLower = it }

    internal fun initInternedLowers(brandLow: String, catLow: String, srcLow: String) {
        _brandLower = brandLow
        _categoryLower = catLow
        _sourceLower = srcLow
    }

    internal val isConverted: Boolean = category.startsWith("Converted (")
    internal val hasRawSignatures: Boolean get() = rawSigTokens.isNotEmpty()

    internal var mirrorDigestLo: Long = 0L
    internal var mirrorDigestHi: Long = 0L

    @Volatile
    internal var mirrorDigestState: Byte = 0

    internal fun initMirrorDigest(lo: Long, hi: Long) {
        mirrorDigestLo = lo
        mirrorDigestHi = hi
        mirrorDigestState = 2
    }

    internal fun copyMirrorDigestFrom(other: IrdbRemoteEntry) {
        val state = other.mirrorDigestState
        if (state == 2.toByte()) {
            mirrorDigestLo = other.mirrorDigestLo
            mirrorDigestHi = other.mirrorDigestHi
            mirrorDigestState = 2
        } else if (state == 1.toByte()) {
            mirrorDigestState = 1
        }
    }

    @Volatile
    private var _rawSignatures: List<String>? = null

    @Volatile
    private var _rawSignatureButtons: Map<String, List<String>>? = explicitRawSignatureButtons

    @Volatile
    private var _parsedRawSigs: Array<RawWaveformSignature>? = null

    @Volatile
    private var _parsedRawTokenIndices: IntArray? = null

    val rawSignatures: List<String>
        get() = _rawSignatures ?: buildRawSignatures().also { _rawSignatures = it }

    val rawSignatureButtons: Map<String, List<String>>
        get() = _rawSignatureButtons ?: buildRawSignatureButtons().also { _rawSignatureButtons = it }

    internal val parsedRawSignatures: Array<RawWaveformSignature>
        get() = _parsedRawSigs ?: buildParsedRawSignatures()

    private fun buildParsedRawSignatures(): Array<RawWaveformSignature> {
        val toks = rawSigTokens
        val n = toks.size
        if (n == 0) {
            _parsedRawSigs = EMPTY_PARSED_RAW_SIGS
            return EMPTY_PARSED_RAW_SIGS
        }
        val tmp = arrayOfNulls<RawWaveformSignature>(n)
        var idxMap: IntArray? = null
        var count = 0
        for (i in 0 until n) {
            val parsed = RawWaveformSignature.parseToken(toks[i])
            if (parsed != null) {
                tmp[count] = parsed
                if (idxMap != null) {
                    idxMap[count] = i
                } else if (count != i) {
                    val map = IntArray(n)
                    for (k in 0 until count) map[k] = k
                    map[count] = i
                    idxMap = map
                }
                count++
            }
        }
        val result = if (count == 0) {
            EMPTY_PARSED_RAW_SIGS
        } else {
            @Suppress("UNCHECKED_CAST")
            (if (count == n) tmp else tmp.copyOf(count)) as Array<RawWaveformSignature>
        }
        if (idxMap != null) {
            _parsedRawTokenIndices = if (count == idxMap.size) idxMap else idxMap.copyOf(count)
        }
        _parsedRawSigs = result
        return result
    }

    internal fun rawSignatureButtonsAt(parsedIdx: Int): List<String> {
        val tokIdx = _parsedRawTokenIndices?.get(parsedIdx) ?: parsedIdx
        val tok = rawSigTokens[tokIdx]
        val at = tok.indexOf('@')
        if (explicitRawSignatureButtons != null) {
            val key = if (at > 0) tok.substring(0, at) else tok
            return explicitRawSignatureButtons[key].orEmpty()
        }
        if (at <= 0 || buttons.isEmpty()) return emptyList()
        val key = tok.substring(0, at)
        return rawSignatureButtons[key].orEmpty()
    }

    private fun buildRawSignatures(): List<String> {
        if (rawSigTokens.isEmpty()) return emptyList()
        var needsStrip = false
        for (i in rawSigTokens.indices) {
            if (rawSigTokens[i].indexOf('@') > 0) {
                needsStrip = true
                break
            }
        }
        if (!needsStrip) return rawSigTokens
        val out = ArrayList<String>(rawSigTokens.size)
        for (tok in rawSigTokens) {
            val at = tok.indexOf('@')
            out.add(if (at > 0) tok.substring(0, at) else tok)
        }
        return out
    }

    private fun buildRawSignatureButtons(): Map<String, List<String>> {
        if (rawSigTokens.isEmpty() || buttons.isEmpty()) return emptyMap()
        var map: HashMap<String, List<String>>? = null
        for (tok in rawSigTokens) {
            val at = tok.indexOf('@')
            if (at > 0) {
                val names = IrdbIndexEngine.resolveButtonIndicesSlice(tok, at + 1, tok.length, buttons)
                if (names.isNotEmpty()) {
                    val target = map ?: HashMap<String, List<String>>(rawSigTokens.size).also { map = it }
                    target[tok.substring(0, at)] = names
                }
            }
        }
        return map ?: emptyMap()
    }

    val uniqueKey: String get() = "$sourceId:$path"
    val isStatefulAcPreset: Boolean get() = sourceId == SOURCE_STATEFUL_AC

    companion object {
        private val EMPTY_PARSED_RAW_SIGS = emptyArray<RawWaveformSignature>()
        const val SOURCE_STATEFUL_AC = -1
        const val SOURCE_MI_REMOTE = 0
        const val SOURCE_FLIPPER_IRDB = 1
        const val SOURCE_SMART_IR = 2

        internal fun resolveSourceLower(sourceId: Int, sourceName: String): String = when {
            sourceId == SOURCE_FLIPPER_IRDB && sourceName == "Flipper-IRDB" -> "flipper-irdb"
            sourceId == SOURCE_MI_REMOTE && sourceName == "Mi Remote" -> "mi remote"
            sourceId == SOURCE_SMART_IR && sourceName == "SmartIR" -> "smartir"
            sourceId == SOURCE_STATEFUL_AC && sourceName == "Stateful AC" -> "stateful ac"
            else -> asciiLowercase(sourceName)
        }

        internal fun asciiLowercase(s: String): String {
            val len = s.length
            var hasUpper = false
            for (i in 0 until len) {
                val c = s[i]
                if (c in 'A'..'Z' || c.code >= 128) {
                    hasUpper = true
                    break
                }
            }
            if (!hasUpper) return s
            val chars = CharArray(len)
            for (i in 0 until len) {
                val c = s[i]
                if (c.code >= 128) return s.lowercase(Locale.ROOT)
                chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(chars)
        }

        /**
         * Zero-allocation case-insensitive ASCII prefix match against an already-lowercase [lowerPrefix].
         * Falls back to `asciiLowercase(s).startsWith(lowerPrefix)` only if non-ASCII chars are present.
         */
        internal fun startsWithLowerAscii(s: String, lowerPrefix: String): Boolean {
            val pLen = lowerPrefix.length
            if (pLen == 0) return true
            if (s.length < pLen) return false
            for (i in 0 until pLen) {
                val sc = s[i]
                if (sc.code >= 128) return asciiLowercase(s).startsWith(lowerPrefix)
                val lc = if (sc in 'A'..'Z') (sc.code + 32).toChar() else sc
                if (lc != lowerPrefix[i]) return false
            }
            return true
        }

        /**
         * Zero-allocation case-insensitive ASCII substring search against an already-lowercase
         * [lowerNeedle] starting at [fromIndex].
         */
        internal fun containsLowerAsciiFrom(s: String, lowerNeedle: String, fromIndex: Int): Boolean {
            val nLen = lowerNeedle.length
            if (nLen == 0) return true
            val maxStart = s.length - nLen
            if (fromIndex > maxStart) return false
            val firstLower = lowerNeedle[0]
            if (firstLower.code >= 128) return asciiLowercase(s).indexOf(lowerNeedle, fromIndex) >= 0
            val firstUpper = if (firstLower in 'a'..'z') (firstLower.code - 32).toChar() else firstLower
            var i = fromIndex
            while (i <= maxStart) {
                val c = s[i]
                if (c.code >= 128) return asciiLowercase(s).indexOf(lowerNeedle, fromIndex) >= 0
                if (c == firstLower || c == firstUpper) {
                    var j = 1
                    while (j < nLen) {
                        val cj = s[i + j]
                        if (cj.code >= 128) return asciiLowercase(s).indexOf(lowerNeedle, fromIndex) >= 0
                        val lcj = if (cj in 'A'..'Z') (cj.code + 32).toChar() else cj
                        if (lcj != lowerNeedle[j]) break
                        j++
                    }
                    if (j == nLen) return true
                }
                i++
            }
            return false
        }

        /**
         * Zero-allocation case-insensitive ASCII substring search against an already-lowercase [lowerNeedle].
         */
        internal fun containsLowerAscii(s: String, lowerNeedle: String): Boolean =
            containsLowerAsciiFrom(s, lowerNeedle, 0)

        internal fun listContainsLowerAscii(items: List<String>, lowerNeedle: String): Boolean {
            val size = items.size
            if (size == 0) return false
            val nLen = lowerNeedle.length
            if (nLen == 0) return true
            val firstLower = lowerNeedle[0]
            if (firstLower.code >= 128) {
                for (k in 0 until size) {
                    if (asciiLowercase(items[k]).contains(lowerNeedle)) return true
                }
                return false
            }
            val firstUpper = if (firstLower in 'a'..'z') (firstLower.code - 32).toChar() else firstLower
            for (k in 0 until size) {
                val s = items[k]
                val maxStart = s.length - nLen
                if (maxStart < 0) continue
                var i = 0
                while (i <= maxStart) {
                    val c = s[i]
                    if (c.code >= 128) {
                        if (asciiLowercase(s).contains(lowerNeedle)) return true
                        break
                    }
                    if (c == firstLower || c == firstUpper) {
                        var j = 1
                        while (j < nLen) {
                            val cj = s[i + j]
                            if (cj.code >= 128) {
                                if (asciiLowercase(s).contains(lowerNeedle)) return true
                                i = maxStart
                                break
                            }
                            val lcj = if (cj in 'A'..'Z') (cj.code + 32).toChar() else cj
                            if (lcj != lowerNeedle[j]) break
                            j++
                        }
                        if (j == nLen) return true
                    }
                    i++
                }
            }
            return false
        }
    }
}

@Immutable
data class IrdbCategorySummary(
    val name: String,
    val remoteCount: Int,
    val cachedCount: Int,
    val isConverted: Boolean,
)

@Immutable
data class IrdbPackProgress(
    val category: String,
    val completed: Int,
    val total: Int,
    val failed: Int = 0,
)

@Immutable
data class CatalogBrandSummary(
    val brand: String,
    val uniqueCount: Int,
    val rawCount: Int,
    val hasStatefulAc: Boolean = false,
)

@Immutable
data class CatalogDisplayItem(
    val entry: IrdbRemoteEntry,
    val mirrorCount: Int = 1,
    val mirrors: List<IrdbRemoteEntry> = listOf(entry),
)

@Immutable
data class ParsedCatalogQuery(
    val raw: String = "",
    val freeTokens: List<String> = emptyList(),
    val protocolFilter: String? = null,
    val rawOnly: Boolean = false,
    val addressHex: String? = null,
    val keyFilter: String? = null,
    val sourceIdFilter: Int? = null,
    val cachedOnly: Boolean? = null,
    val normalizedChip: String? = null,
    val warning: String? = null,
) {
    val hasStructuredFilters: Boolean
        get() = protocolFilter != null || rawOnly || addressHex != null ||
            keyFilter != null || sourceIdFilter != null || cachedOnly != null
}

@Immutable
data class CatalogSearchResult(
    val items: List<CatalogDisplayItem> = emptyList(),
    val totalMatchedCount: Int = 0,
    val excludedConvertedCount: Int = 0,
    val parsedQuery: ParsedCatalogQuery = ParsedCatalogQuery(),
)

data class ParsedCatalogIndex(
    val sources: List<CatalogSource>,
    val entries: List<IrdbRemoteEntry>,
) {
    internal val lookupIndex: CatalogLookupIndex? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CatalogLookupIndex.forEntries(entries)
    }
}
