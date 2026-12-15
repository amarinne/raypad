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

    internal fun containsCommand(cmd: String): Boolean {
        _commands?.let { return cmd in it }
        val csv = rawCmdsCsv ?: return false
        val len = csv.length
        val cmdLen = cmd.length
        if (len == 0 || cmdLen == 0) return false
        val c0 = cmd[0]
        var pos = 0
        if (cmdLen == 2) {
            val c1 = cmd[1]
            while (pos < len) {
                if (pos + 2 <= len && csv[pos] == c0 && csv[pos + 1] == c1) {
                    val after = pos + 2
                    if (after == len || csv[after] == ',' || csv[after] == '@') return true
                }
                val comma = csv.indexOf(',', pos)
                if (comma < 0) return false
                pos = comma + 1
            }
            return false
        }
        while (pos < len) {
            if (pos + cmdLen <= len && csv[pos] == c0 && csv.regionMatches(pos, cmd, 0, cmdLen)) {
                val after = pos + cmdLen
                if (after == len || csv[after] == ',' || csv[after] == '@') return true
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
                var comma = csv.indexOf(',', pos)
                if (comma < 0) comma = len
                var cmdEnd = comma
                for (i in pos until comma) {
                    if (csv[i] == '@') {
                        cmdEnd = i
                        break
                    }
                }
                val cmdLen = cmdEnd - pos
                var b = -1
                if (cmdLen == 2) {
                    b = ParsedCommandKey.parseHexByte(csv, pos)
                } else if (allowInvertedNecCmd && cmdLen == 4) {
                    val b2 = ParsedCommandKey.parseHexByte(csv, pos)
                    val b3 = ParsedCommandKey.parseHexByte(csv, pos + 2)
                    if (b2 >= 0 && b3 >= 0 && (b2 xor b3) == 0xFF) b = b2
                }
                if (b >= 0) {
                    val word = b ushr 6
                    val bit = 1L shl (b and 63)
                    if ((targetMask[word] and bit) != 0L) {
                        hitMask[word] = hitMask[word] or bit
                    }
                }
                pos = comma + 1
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
     * Single-pass combined membership + button lookup.
     * Returns `null` if [cmd] is NOT in this group; returns the (possibly empty) button list if present.
     */
    internal fun findButtonsIfContainsCommand(cmd: String): List<String>? {
        _commands?.let { cmds ->
            return if (cmd in cmds) commandButtons[cmd].orEmpty() else null
        }
        val csv = rawCmdsCsv ?: return null
        val len = csv.length
        val cmdLen = cmd.length
        if (len == 0 || cmdLen == 0) return null
        val c0 = cmd[0]
        var pos = 0
        while (pos < len) {
            val comma = csv.indexOf(',', pos).let { if (it < 0) len else it }
            if (pos + cmdLen <= comma && csv[pos] == c0 && csv.regionMatches(pos, cmd, 0, cmdLen)) {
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
            }
            pos = comma + 1
        }
        return null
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

    @Volatile
    private var _rawSignatures: List<String>? = null

    @Volatile
    private var _rawSignatureButtons: Map<String, List<String>>? = explicitRawSignatureButtons

    val rawSignatures: List<String>
        get() = _rawSignatures ?: buildRawSignatures().also { _rawSignatures = it }

    val rawSignatureButtons: Map<String, List<String>>
        get() = _rawSignatureButtons ?: buildRawSignatureButtons().also { _rawSignatureButtons = it }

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
         * Zero-allocation case-insensitive ASCII substring search against an already-lowercase [lowerNeedle].
         */
        internal fun containsLowerAscii(s: String, lowerNeedle: String): Boolean {
            val nLen = lowerNeedle.length
            if (nLen == 0) return true
            val sLen = s.length
            if (sLen < nLen) return false
            val firstLower = lowerNeedle[0]
            if (firstLower.code >= 128) return asciiLowercase(s).contains(lowerNeedle)
            val firstUpper = if (firstLower in 'a'..'z') (firstLower.code - 32).toChar() else firstLower
            val maxStart = sLen - nLen
            var i = 0
            while (i <= maxStart) {
                val c = s[i]
                if (c.code >= 128) return asciiLowercase(s).contains(lowerNeedle)
                if (c == firstLower || c == firstUpper) {
                    var j = 1
                    while (j < nLen) {
                        val cj = s[i + j]
                        if (cj.code >= 128) return asciiLowercase(s).contains(lowerNeedle)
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

        internal fun listContainsLowerAscii(items: List<String>, lowerNeedle: String): Boolean {
            if (items.isEmpty()) return false
            val nLen = lowerNeedle.length
            if (nLen == 0) return true
            for (i in items.indices) {
                if (containsLowerAscii(items[i], lowerNeedle)) return true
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
