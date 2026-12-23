package com.ez.flipperremote.catalog

import com.ez.flipperremote.model.DeviceCategory
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Collections

/**
 * Single-pass streaming & ByteArray UTF-8 parser for `irdb-index.json`.
 *
 * Streams directly from an [InputStream] through a reusable 64 KB sliding buffer without
 * materializing a 6.7 MB intermediate `ByteArray`, interns categories, brands, and button
 * labels directly from byte slices, computes precomputed `mirrorDigestLo/Hi` at parse time
 * when `"h"` (`exactSignalHash`) is present, and uses zero-copy exact-sized backing arrays.
 */
internal class IrdbCatalogParser private constructor(
    private var data: ByteArray,
    private var len: Int,
    private val stream: InputStream?,
) {
    constructor(data: ByteArray, len: Int = data.size) : this(data, len, null)

    constructor(input: InputStream) : this(ByteArray(STREAM_BUF_SIZE), 0, input)

    private var pos = 0
    private var eof = (stream == null)
    private val strBuf = StringBuilder(128)
    private val utf8Buf = ByteArray(4)

    private class InternedCategory(
        val name: String,
        val lower: String,
        val deviceCategory: DeviceCategory,
        val exactSeedLo: Long = IrdbMirrorDigest.categoryExactSeedLo(lower),
        val exactSeedHi: Long = IrdbMirrorDigest.categoryExactSeedHi(lower),
    )

    private class InternedBrand(
        val name: String,
        val lower: String,
    )

    // Open-addressed byte-slice intern tables (power-of-two sizes)
    private val catHashes = IntArray(256)
    private val catVals = arrayOfNulls<InternedCategory>(256)
    private var catCount = 0

    private val brandHashes = IntArray(8192)
    private val brandRawKeys = arrayOfNulls<String>(8192)
    private val brandVals = arrayOfNulls<InternedBrand>(8192)
    private var brandCount = 0

    private val btnHashes = IntArray(16384)
    private val btnVals = arrayOfNulls<String>(16384)
    private var btnCount = 0

    private var buttonBuf = arrayOfNulls<String>(64)
    private var strListBuf = arrayOfNulls<String>(16)
    private var rawGroupPaIdx = IntArray(8)
    private var rawGroupCsv = arrayOfNulls<String>(8)
    private val fpsHolder = arrayOfNulls<List<String>>(1)

    private fun ensureAvailable(minBytes: Int): Boolean {
        if (len - pos >= minBytes) return true
        if (eof) return false
        return refillTo(minBytes)
    }

    private fun refillTo(minBytes: Int): Boolean {
        val s = stream ?: return false
        val remaining = len - pos
        if (pos > 0) {
            if (remaining > 0) {
                System.arraycopy(data, pos, data, 0, remaining)
            }
            pos = 0
            len = remaining
        }
        if (data.size < minBytes) {
            var newCap = data.size
            while (newCap < minBytes) newCap = newCap shl 1
            data = data.copyOf(newCap)
        }
        while (len < minBytes) {
            val n = s.read(data, len, data.size - len)
            if (n < 0) {
                eof = true
                break
            }
            len += n
        }
        return len >= minBytes
    }

    /**
     * Compacts `data[start..len)` to `data[0..kept)` and reads at least 1 more byte from [stream].
     * Returns the new scan index `kept`, or `-1` on EOF.
     */
    private fun refillPreserving(start: Int): Int {
        val s = stream ?: return -1
        if (eof) return -1
        val kept = len - start
        if (start > 0) {
            if (kept > 0) {
                System.arraycopy(data, start, data, 0, kept)
            }
            len = kept
        }
        if (len == data.size) {
            data = data.copyOf(data.size shl 1)
        }
        while (true) {
            val n = s.read(data, len, data.size - len)
            if (n < 0) {
                eof = true
                return -1
            }
            if (n > 0) {
                len += n
                return kept
            }
        }
    }

    private fun nextByteOrThrow(): Int {
        if (pos >= len && !ensureAvailable(1)) {
            throw IllegalArgumentException("Unexpected end of JSON stream")
        }
        return data[pos++].toInt() and 0xFF
    }

    private fun skipWs(): Int {
        while (true) {
            val d = data
            val n = len
            var p = pos
            if (p < n) {
                val b0 = d[p].toInt()
                if (b0 > 32 || b0 < 0) return b0 and 0xFF
            }
            while (p < n) {
                val b = d[p].toInt()
                if (b == 32 || b == 10 || b == 13 || b == 9) {
                    p++
                } else {
                    pos = p
                    return b and 0xFF
                }
            }
            pos = p
            if (!ensureAvailable(1)) return -1
        }
    }

    private fun expect(ch: Char) {
        val p = pos
        if (p < len && data[p].toInt() == ch.code) {
            pos = p + 1
            return
        }
        val b = skipWs()
        if (b != ch.code) throw IllegalArgumentException("Expected '$ch' at $pos, got '$b'")
        pos++
    }

    private fun readShortEntryKeyAndColon(): Int {
        val p0 = pos
        val d0 = data
        if (p0 + 4 < len && d0[p0].toInt() == '"'.code) {
            val b0 = d0[p0 + 1].toInt() and 0xFF
            val b1 = d0[p0 + 2].toInt() and 0xFF
            if (b0 != '\\'.code && b1 == '"'.code && d0[p0 + 3].toInt() == ':'.code) {
                pos = p0 + 4
                return b0
            }
            if (b0 != '\\'.code && b1 != '\\'.code && d0[p0 + 3].toInt() == '"'.code && d0[p0 + 4].toInt() == ':'.code) {
                pos = p0 + 5
                return (b0 shl 8) or b1
            }
        }
        val keyCode = readShortEntryKey()
        expect(':')
        return keyCode
    }

    private fun readShortEntryKey(): Int {
        expect('"')
        if (len - pos < 3 && !eof) {
            ensureAvailable(3)
        }
        val d = data
        val p = pos
        if (p + 1 < len) {
            val b0 = d[p].toInt() and 0xFF
            val b1 = d[p + 1].toInt() and 0xFF
            if (b0 != '\\'.code && b1 == '"'.code) {
                pos = p + 2
                return b0
            }
            if (p + 2 < len && b0 != '\\'.code && b1 != '\\'.code && d[p + 2].toInt() == '"'.code) {
                pos = p + 3
                return (b0 shl 8) or b1
            }
        }
        skipStringBody()
        return -1
    }

    private fun sliceEqualsAscii(d: ByteArray, s: String, start: Int, count: Int): Boolean {
        if (s.length != count) return false
        for (i in 0 until count) {
            if (s[i].code != d[start + i].toInt()) return false
        }
        return true
    }

    private fun readInternedCategory(): InternedCategory {
        expect('"')
        var d = data
        var n = len
        var start = pos
        var p = start
        var h = 0x811C9DC5.toInt()
        while (true) {
            while (p < n) {
                val b = d[p].toInt()
                if (b == '"'.code) {
                    pos = p + 1
                    val count = p - start
                    val hash = if (h == 0) 1 else h
                    var slot = hash and 255
                    var probes = 0
                    while (probes < 256) {
                        val sh = catHashes[slot]
                        if (sh == 0) {
                            val name = if (count == 0) "" else String(d, start, count, StandardCharsets.ISO_8859_1)
                            val entry = InternedCategory(
                                name = name,
                                lower = IrdbRemoteEntry.asciiLowercase(name),
                                deviceCategory = DeviceCategory.fromCatalogCategory(name),
                            )
                            if (catCount < 200) {
                                catHashes[slot] = hash
                                catVals[slot] = entry
                                catCount++
                            }
                            return entry
                        }
                        if (sh == hash) {
                            val existing = catVals[slot]!!
                            if (sliceEqualsAscii(d, existing.name, start, count)) return existing
                        }
                        slot = (slot + 1) and 255
                        probes++
                    }
                    val fallbackName = if (count == 0) "" else String(d, start, count, StandardCharsets.ISO_8859_1)
                    return InternedCategory(
                        name = fallbackName,
                        lower = IrdbRemoteEntry.asciiLowercase(fallbackName),
                        deviceCategory = DeviceCategory.fromCatalogCategory(fallbackName),
                    )
                }
                if (b == '\\'.code || b < 0) {
                    val name = if (b == '\\'.code) readEscapedString(start, p) else readNonAsciiRemainder(start, p)
                    return InternedCategory(
                        name = name,
                        lower = IrdbRemoteEntry.asciiLowercase(name),
                        deviceCategory = DeviceCategory.fromCatalogCategory(name),
                    )
                }
                h = (h xor b) * 0x01000193
                p++
            }
            val nextP = refillPreserving(start)
            if (nextP < 0) throw IllegalArgumentException("Unterminated JSON string at $start")
            d = data
            n = len
            start = 0
            p = nextP
        }
    }

    private fun readInternedBrand(): InternedBrand {
        expect('"')
        var d = data
        var n = len
        var start = pos
        var p = start
        var h = 0x811C9DC5.toInt()
        while (true) {
            while (p < n) {
                val b = d[p].toInt()
                if (b == '"'.code) {
                    pos = p + 1
                    val count = p - start
                    val hash = if (h == 0) 1 else h
                    var slot = hash and 8191
                    var probes = 0
                    while (probes < 16) {
                        val sh = brandHashes[slot]
                        if (sh == 0) {
                            val raw = if (count == 0) "" else String(d, start, count, StandardCharsets.ISO_8859_1)
                            val created = buildInternedBrand(raw)
                            if (brandCount < 6000) {
                                brandHashes[slot] = hash
                                brandRawKeys[slot] = raw
                                brandVals[slot] = created
                                brandCount++
                            }
                            return created
                        }
                        if (sh == hash) {
                            val key = brandRawKeys[slot]!!
                            if (sliceEqualsAscii(d, key, start, count)) return brandVals[slot]!!
                        }
                        slot = (slot + 1) and 8191
                        probes++
                    }
                    val raw = if (count == 0) "" else String(d, start, count, StandardCharsets.ISO_8859_1)
                    return buildInternedBrand(raw)
                }
                if (b == '\\'.code || b < 0) {
                    val raw = if (b == '\\'.code) readEscapedString(start, p) else readNonAsciiRemainder(start, p)
                    return buildInternedBrand(raw)
                }
                h = (h xor b) * 0x01000193
                p++
            }
            val nextP = refillPreserving(start)
            if (nextP < 0) throw IllegalArgumentException("Unterminated JSON string at $start")
            d = data
            n = len
            start = 0
            p = nextP
        }
    }

    private fun buildInternedBrand(raw: String): InternedBrand {
        val trimmedLower = IrdbRemoteEntry.asciiLowercase(raw.trim())
        val fixed = IrdbIndexEngine.resolveBrandTypoFix(trimmedLower)
        return if (fixed != null) {
            InternedBrand(fixed, IrdbRemoteEntry.asciiLowercase(fixed))
        } else {
            val lower = if (raw.length == trimmedLower.length) trimmedLower else IrdbRemoteEntry.asciiLowercase(raw)
            InternedBrand(raw, lower)
        }
    }

    private fun readInternedButton(): String {
        expect('"')
        var d = data
        var n = len
        var start = pos
        var p = start
        var h = 0x811C9DC5.toInt()
        while (true) {
            while (p < n) {
                val b = d[p].toInt()
                if (b == '"'.code) {
                    pos = p + 1
                    val count = p - start
                    if (count == 0) return ""
                    val hash = if (h == 0) 1 else h
                    var slot = hash and 16383
                    var probes = 0
                    while (probes < 8) {
                        val sh = btnHashes[slot]
                        if (sh == 0) {
                            val created = String(d, start, count, StandardCharsets.ISO_8859_1)
                            if (btnCount < 11_500) {
                                btnHashes[slot] = hash
                                btnVals[slot] = created
                                btnCount++
                            }
                            return created
                        }
                        if (sh == hash) {
                            val existing = btnVals[slot]!!
                            if (sliceEqualsAscii(d, existing, start, count)) return existing
                        }
                        slot = (slot + 1) and 16383
                        probes++
                    }
                    return String(d, start, count, StandardCharsets.ISO_8859_1)
                }
                if (b == '\\'.code || b < 0) {
                    return if (b == '\\'.code) readEscapedString(start, p) else readNonAsciiRemainder(start, p)
                }
                h = (h xor b) * 0x01000193
                p++
            }
            val nextP = refillPreserving(start)
            if (nextP < 0) throw IllegalArgumentException("Unterminated JSON string at $start")
            d = data
            n = len
            start = 0
            p = nextP
        }
    }

    private fun readInternedButtonList(): List<String> {
        expect('[')
        if (skipWs() == ']'.code) {
            pos++
            return emptyList()
        }
        var count = 0
        var buf = buttonBuf
        while (true) {
            val s = readInternedButton()
            if (count == buf.size) {
                buf = buf.copyOf(buf.size shl 1)
                buttonBuf = buf
            }
            buf[count++] = s
            val p = pos
            if (p < len && data[p].toInt() == ','.code) {
                pos = p + 1
            } else if (p < len && data[p].toInt() == ']'.code) {
                pos = p + 1
                break
            } else if (skipWs() == ','.code) {
                pos++
            } else {
                expect(']')
                break
            }
        }
        if (count == 1) return Collections.singletonList(buf[0]!!)
        @Suppress("UNCHECKED_CAST")
        val exact = Arrays.copyOf(buf, count) as Array<String>
        return exact.asList()
    }

    private fun readNonAsciiRemainder(start0: Int, cur: Int): String {
        var d = data
        var n = len
        var start = start0
        var p = cur
        while (true) {
            while (p < n) {
                val b = d[p].toInt()
                if (b == '"'.code) {
                    pos = p + 1
                    return String(d, start, p - start, StandardCharsets.UTF_8)
                }
                if (b == '\\'.code) {
                    return readEscapedString(start, p)
                }
                p++
            }
            val nextP = refillPreserving(start)
            if (nextP < 0) throw IllegalArgumentException("Unterminated JSON string at $start")
            d = data
            n = len
            start = 0
            p = nextP
        }
    }

    private fun readString(): String {
        expect('"')
        var d = data
        var n = len
        var start = pos
        var p = start
        while (true) {
            while (p < n) {
                val b = d[p].toInt()
                if (b == '"'.code) {
                    pos = p + 1
                    val count = p - start
                    if (count == 0) return ""
                    return String(d, start, count, StandardCharsets.ISO_8859_1)
                }
                if (b == '\\'.code) return readEscapedString(start, p)
                if (b < 0) return readNonAsciiRemainder(start, p)
                p++
            }
            val nextP = refillPreserving(start)
            if (nextP < 0) throw IllegalArgumentException("Unterminated JSON string at $start")
            d = data
            n = len
            start = 0
            p = nextP
        }
    }

    private fun readEscapedString(start: Int, firstEscape: Int): String {
        strBuf.setLength(0)
        if (firstEscape > start) {
            strBuf.append(String(data, start, firstEscape - start, StandardCharsets.UTF_8))
        }
        pos = firstEscape
        while (true) {
            val b = nextByteOrThrow()
            if (b == '"'.code) {
                return strBuf.toString()
            }
            if (b == '\\'.code) {
                when (val esc = nextByteOrThrow()) {
                    '"'.code -> strBuf.append('"')
                    '\\'.code -> strBuf.append('\\')
                    '/'.code -> strBuf.append('/')
                    'b'.code -> strBuf.append('\b')
                    'f'.code -> strBuf.append('\u000C')
                    'n'.code -> strBuf.append('\n')
                    'r'.code -> strBuf.append('\r')
                    't'.code -> strBuf.append('\t')
                    'u'.code -> {
                        var code = 0
                        repeat(4) {
                            val h = nextByteOrThrow()
                            val v = when (h) {
                                in '0'.code..'9'.code -> h - '0'.code
                                in 'a'.code..'f'.code -> h - 'a'.code + 10
                                in 'A'.code..'F'.code -> h - 'A'.code + 10
                                else -> 0
                            }
                            code = (code shl 4) or v
                        }
                        strBuf.append(code.toChar())
                    }
                    else -> strBuf.append(esc.toChar())
                }
            } else if (b < 0x80) {
                strBuf.append(b.toChar())
            } else {
                val seqLen = when {
                    (b and 0xE0) == 0xC0 -> 2
                    (b and 0xF0) == 0xE0 -> 3
                    (b and 0xF8) == 0xF0 -> 4
                    else -> 1
                }
                utf8Buf[0] = b.toByte()
                for (i in 1 until seqLen) {
                    if (pos >= len && !ensureAvailable(1)) {
                        strBuf.append(String(utf8Buf, 0, i, StandardCharsets.UTF_8))
                        throw IllegalArgumentException("Unterminated escaped JSON string")
                    }
                    utf8Buf[i] = data[pos++]
                }
                strBuf.append(String(utf8Buf, 0, seqLen, StandardCharsets.UTF_8))
            }
        }
    }

    private fun readInt(): Int {
        val b = skipWs()
        var neg = false
        if (b == '-'.code) {
            neg = true
            pos++
        }
        var v = 0
        while (true) {
            val d = data
            val n = len
            var p = pos
            while (p < n) {
                val digit = (d[p].toInt() and 0xFF) - '0'.code
                if (digit !in 0..9) {
                    pos = p
                    return if (neg) -v else v
                }
                v = v * 10 + digit
                p++
            }
            pos = p
            if (!ensureAvailable(1)) return if (neg) -v else v
        }
    }

    private fun consumeLiteral(expected: String) {
        val n = expected.length
        if (!ensureAvailable(n)) {
            throw IllegalArgumentException("Truncated JSON literal '$expected'")
        }
        val d = data
        val p = pos
        for (i in 0 until n) {
            if ((d[p + i].toInt() and 0xFF) != expected[i].code) {
                throw IllegalArgumentException("Unexpected JSON literal, expected '$expected'")
            }
        }
        pos = p + n
    }

    private fun readBoolean(): Boolean {
        return when (skipWs()) {
            't'.code -> {
                consumeLiteral("true")
                true
            }
            'f'.code -> {
                consumeLiteral("false")
                false
            }
            else -> {
                skipValue()
                false
            }
        }
    }

    private fun skipString() {
        expect('"')
        skipStringBody()
    }

    private fun skipStringBody() {
        outer@ while (true) {
            val d = data
            val n = len
            var p = pos
            while (p < n) {
                val b = d[p++].toInt()
                if (b == '"'.code) {
                    pos = p
                    return
                }
                if (b == '\\'.code) {
                    if (p < n) {
                        p++
                    } else {
                        pos = p
                        if (!ensureAvailable(1)) return
                        pos++
                        continue@outer
                    }
                }
            }
            pos = n
            if (!ensureAvailable(1)) return
        }
    }

    private fun skipValue(depth: Int = 0) {
        if (depth > MAX_SKIP_DEPTH) {
            throw IllegalArgumentException("JSON nesting exceeds maximum depth ($MAX_SKIP_DEPTH)")
        }
        when (skipWs()) {
            '"'.code -> skipString()
            '{'.code -> {
                pos++
                if (skipWs() == '}'.code) {
                    pos++
                    return
                }
                while (true) {
                    skipString()
                    expect(':')
                    skipValue(depth + 1)
                    if (skipWs() == ','.code) pos++ else {
                        expect('}')
                        return
                    }
                }
            }
            '['.code -> {
                pos++
                if (skipWs() == ']'.code) {
                    pos++
                    return
                }
                while (true) {
                    skipValue(depth + 1)
                    if (skipWs() == ','.code) pos++ else {
                        expect(']')
                        return
                    }
                }
            }
            't'.code -> consumeLiteral("true")
            'f'.code -> consumeLiteral("false")
            'n'.code -> consumeLiteral("null")
            else -> {
                while (true) {
                    val d = data
                    val n = len
                    var p = pos
                    while (p < n) {
                        val b = d[p].toInt()
                        if (b == ','.code || b == '}'.code || b == ']'.code || b == 32 || b == 10 || b == 13 || b == 9) {
                            pos = p
                            return
                        }
                        p++
                    }
                    pos = p
                    if (!ensureAvailable(1)) return
                }
            }
        }
    }

    private fun readStringList(initialCap: Int = 8): List<String> {
        expect('[')
        if (skipWs() == ']'.code) {
            pos++
            return emptyList()
        }
        val first = readString()
        val p0 = pos
        if (p0 < len && data[p0].toInt() == ']'.code) {
            pos = p0 + 1
            return Collections.singletonList(first)
        }
        if (p0 < len && data[p0].toInt() == ','.code) {
            pos = p0 + 1
        } else if (skipWs() == ','.code) {
            pos++
        } else {
            expect(']')
            return Collections.singletonList(first)
        }
        var buf = strListBuf
        if (initialCap > buf.size) {
            buf = arrayOfNulls(initialCap)
            strListBuf = buf
        }
        buf[0] = first
        var count = 1
        while (true) {
            val s = readString()
            if (count == buf.size) {
                buf = buf.copyOf(buf.size shl 1)
                strListBuf = buf
            }
            buf[count++] = s
            val p = pos
            if (p < len && data[p].toInt() == ','.code) {
                pos = p + 1
            } else if (p < len && data[p].toInt() == ']'.code) {
                pos = p + 1
                break
            } else if (skipWs() == ','.code) {
                pos++
            } else {
                expect(']')
                break
            }
        }
        @Suppress("UNCHECKED_CAST")
        val exact = Arrays.copyOf(buf, count) as Array<String>
        return exact.asList()
    }

    private fun readSources(): List<CatalogSource> {
        expect('[')
        if (skipWs() == ']'.code) {
            pos++
            return emptyList()
        }
        val list = ArrayList<CatalogSource>(4)
        while (true) {
            expect('{')
            var id = 0
            var name = ""
            var repo = ""
            var rev = ""
            if (skipWs() != '}'.code) {
                while (true) {
                    val key = readString()
                    expect(':')
                    when (key) {
                        "id" -> id = readInt()
                        "name" -> name = readString()
                        "repo" -> repo = readString()
                        "rev" -> rev = readString()
                        else -> skipValue()
                    }
                    if (skipWs() == ','.code) pos++ else break
                }
            }
            expect('}')
            list.add(CatalogSource(id, name, repo, rev))
            if (skipWs() == ','.code) {
                pos++
            } else {
                expect(']')
                return list
            }
        }
    }

    private class DeferredEntryGroups(
        val entryIndex: Int,
        val paIndices: IntArray,
        val csvs: Array<String>,
        val hasExplicitFingerprints: Boolean,
    )

    fun parse(): ParsedCatalogIndex {
        var expectedCount = 12_800
        var parsedSources: List<CatalogSource> = emptyList()
        var sawSources = false
        var paDict: List<String> = emptyList()
        var sawPa = false
        var entriesParsedBeforeSources = false
        var deferredGroups: ArrayList<DeferredEntryGroups>? = null
        var entries: ArrayList<IrdbRemoteEntry> = ArrayList(0)

        expect('{')
        if (skipWs() != '}'.code) {
            while (true) {
                val key = readString()
                expect(':')
                when (key) {
                    "count" -> expectedCount = readInt().coerceIn(16, MAX_EXPECTED_ENTRIES)
                    "sources" -> {
                        parsedSources = readSources()
                        sawSources = true
                    }
                    "pa" -> {
                        paDict = readStringList(initialCap = 2048)
                        sawPa = true
                    }
                    "entries" -> {
                        if (!sawSources) entriesParsedBeforeSources = true
                        val activeSources = parsedSources.ifEmpty { IrdbIndexEngine.DEFAULT_SOURCES }
                        val deferredHolder = if (!sawPa) ArrayList<DeferredEntryGroups>() else null
                        entries = readEntries(expectedCount, paDict, activeSources, deferredHolder)
                        if (deferredHolder != null && deferredHolder.isNotEmpty()) {
                            deferredGroups = deferredHolder
                        }
                    }
                    else -> skipValue()
                }
                if (skipWs() == ','.code) pos++ else break
            }
        }
        expect('}')
        val finalSources = parsedSources.ifEmpty { IrdbIndexEngine.DEFAULT_SOURCES }
        if (deferredGroups != null && paDict.isNotEmpty()) {
            for (d in deferredGroups) {
                val cur = entries[d.entryIndex]
                val resolvedGroups = resolveGroups(
                    gCount = d.paIndices.size,
                    paIndices = d.paIndices,
                    csvs = d.csvs,
                    paDict = paDict,
                    buttons = cur.buttons,
                    explicitFingerprints = if (d.hasExplicitFingerprints) cur.fingerprints else emptyList(),
                    outFps = fpsHolder,
                )
                val updated = cur.copy(
                    commandGroups = resolvedGroups,
                    fingerprints = fpsHolder[0]!!,
                )
                updated.initInternedLowers(cur.brandLower, cur.categoryLower, cur.sourceLower)
                updated.copyMirrorDigestFrom(cur)
                entries[d.entryIndex] = updated
            }
        }
        if (entriesParsedBeforeSources && parsedSources.isNotEmpty()) {
            val sourceById = HashMap<Int, CatalogSource>(finalSources.size * 2)
            val sourceLowerById = HashMap<Int, String>(finalSources.size * 2)
            for (s in finalSources) {
                sourceById[s.id] = s
                sourceLowerById[s.id] = IrdbRemoteEntry.resolveSourceLower(s.id, s.name)
            }
            for (i in entries.indices) {
                val cur = entries[i]
                val src = sourceById[cur.sourceId]
                val resolvedName = src?.name ?: "Flipper-IRDB"
                val resolvedLower = sourceLowerById[cur.sourceId] ?: "flipper-irdb"
                if (resolvedName != cur.sourceName || resolvedLower != cur.sourceLower) {
                    val updated = cur.copy(sourceName = resolvedName)
                    updated.initInternedLowers(cur.brandLower, cur.categoryLower, resolvedLower)
                    updated.copyMirrorDigestFrom(cur)
                    entries[i] = updated
                }
            }
        }
        return ParsedCatalogIndex(sources = finalSources, entries = entries)
    }

    private fun resolveGroups(
        gCount: Int,
        paIndices: IntArray,
        csvs: Array<out String?>,
        paDict: List<String>,
        buttons: List<String>,
        explicitFingerprints: List<String>,
        outFps: Array<List<String>?>,
    ): List<ParsedCommandGroup> {
        if (gCount <= 0 || paDict.isEmpty()) {
            outFps[0] = explicitFingerprints
            return emptyList()
        }
        if (gCount == 1) {
            val paIdx = paIndices[0]
            return if (paIdx in paDict.indices) {
                val paStr = paDict[paIdx]
                outFps[0] = if (explicitFingerprints.isEmpty()) Collections.singletonList(paStr) else explicitFingerprints
                Collections.singletonList(ParsedCommandGroup(paStr, csvs[0]!!, buttons))
            } else {
                outFps[0] = explicitFingerprints
                emptyList()
            }
        }
        val gList = ArrayList<ParsedCommandGroup>(gCount)
        val derivedFps = if (explicitFingerprints.isEmpty()) ArrayList<String>(gCount) else null
        for (i in 0 until gCount) {
            val paIdx = paIndices[i]
            if (paIdx in paDict.indices) {
                val paStr = paDict[paIdx]
                gList.add(ParsedCommandGroup(paStr, csvs[i]!!, buttons))
                derivedFps?.add(paStr)
            }
        }
        outFps[0] = derivedFps ?: explicitFingerprints
        return gList
    }

    private fun readEntries(
        expectedCount: Int,
        paDict: List<String>,
        activeSources: List<CatalogSource>,
        deferredOut: ArrayList<DeferredEntryGroups>?,
    ): ArrayList<IrdbRemoteEntry> {
        expect('[')
        if (skipWs() == ']'.code) {
            pos++
            return ArrayList(0)
        }
        val sourceNamesFast = arrayOfNulls<String>(8)
        val sourceLowersFast = arrayOfNulls<String>(8)
        var sourceById: HashMap<Int, CatalogSource>? = null
        var sourceLowerById: HashMap<Int, String>? = null
        for (s in activeSources) {
            val lower = IrdbRemoteEntry.resolveSourceLower(s.id, s.name)
            if (s.id in 0..7) {
                sourceNamesFast[s.id] = s.name
                sourceLowersFast[s.id] = lower
            } else {
                val m = sourceById ?: HashMap<Int, CatalogSource>(4).also { sourceById = it }
                val ml = sourceLowerById ?: HashMap<Int, String>(4).also { sourceLowerById = it }
                m[s.id] = s
                ml[s.id] = lower
            }
        }
        val emptyCat = InternedCategory("", "", DeviceCategory.OTHER_IR)
        val emptyBrand = InternedBrand("", "")
        val out = ArrayList<IrdbRemoteEntry>(expectedCount)

        while (true) {
            expect('{')
            var srcId = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB
            var path = ""
            var cat = emptyCat
            var brand = emptyBrand
            var model = ""
            var buttons: List<String> = emptyList()
            var buttonCount = -1
            var explicitFingerprints: List<String> = emptyList()
            var rawSigs: List<String> = emptyList()
            var exactHash: String? = null
            var isAc = false
            var gCount = 0

            if (skipWs() != '}'.code) {
                while (true) {
                    when (readShortEntryKeyAndColon()) {
                        's'.code -> srcId = readInt()
                        'p'.code -> path = readString()
                        'c'.code -> cat = readInternedCategory()
                        'b'.code -> brand = readInternedBrand()
                        'm'.code -> model = readString()
                        'k'.code -> buttons = readInternedButtonList()
                        (('k'.code shl 8) or 'c'.code) -> buttonCount = readInt()
                        'f'.code -> explicitFingerprints = readStringList()
                        'r'.code -> rawSigs = readStringList()
                        'h'.code -> exactHash = readString()
                        (('a'.code shl 8) or 'c'.code) -> isAc = readBoolean()
                        'g'.code -> gCount = readGroups()
                        else -> skipValue()
                    }
                    val p = pos
                    if (p < len && data[p].toInt() == ','.code) {
                        pos = p + 1
                    } else if (p < len && data[p].toInt() == '}'.code) {
                        break
                    } else if (skipWs() == ','.code) {
                        pos++
                    } else {
                        break
                    }
                }
            }
            expect('}')

            val groups: List<ParsedCommandGroup>
            val fps: List<String>
            if (gCount == 0) {
                groups = emptyList()
                fps = explicitFingerprints
            } else if (deferredOut != null) {
                deferredOut.add(
                    DeferredEntryGroups(
                        entryIndex = out.size,
                        paIndices = rawGroupPaIdx.copyOf(gCount),
                        csvs = Array(gCount) { rawGroupCsv[it]!! },
                        hasExplicitFingerprints = explicitFingerprints.isNotEmpty(),
                    )
                )
                groups = emptyList()
                fps = explicitFingerprints
            } else if (gCount == 1) {
                val paIdx = rawGroupPaIdx[0]
                if (paIdx in paDict.indices) {
                    val paStr = paDict[paIdx]
                    groups = Collections.singletonList(ParsedCommandGroup(paStr, rawGroupCsv[0]!!, buttons))
                    fps = if (explicitFingerprints.isEmpty()) Collections.singletonList(paStr) else explicitFingerprints
                } else {
                    groups = emptyList()
                    fps = explicitFingerprints
                }
            } else {
                groups = resolveGroups(gCount, rawGroupPaIdx, rawGroupCsv, paDict, buttons, explicitFingerprints, fpsHolder)
                fps = fpsHolder[0]!!
            }

            val srcName = (if (srcId in 0..7) sourceNamesFast[srcId] else sourceById?.get(srcId)?.name) ?: "Flipper-IRDB"
            val srcLower = (if (srcId in 0..7) sourceLowersFast[srcId] else sourceLowerById?.get(srcId)) ?: "flipper-irdb"
            val entry = IrdbRemoteEntry(
                path = path,
                category = cat.name,
                brand = brand.name,
                model = model,
                buttons = buttons,
                fingerprints = fps,
                isAc = isAc,
                sourceId = srcId,
                sourceName = srcName,
                totalButtonCount = if (buttonCount >= 0) buttonCount else buttons.size,
                commandGroups = groups,
                rawSigTokens = rawSigs,
                deviceCategory = cat.deviceCategory,
                exactSignalHash = exactHash,
            )
            entry.initInternedLowers(brand.lower, cat.lower, srcLower)
            if (!exactHash.isNullOrEmpty() && srcId != IrdbRemoteEntry.SOURCE_STATEFUL_AC) {
                IrdbMirrorDigest.initPrecomputedDigest(entry, cat.exactSeedLo, cat.exactSeedHi, exactHash)
            }
            out.add(entry)

            val p = pos
            if (p < len && data[p].toInt() == ','.code) {
                pos = p + 1
            } else if (p < len && data[p].toInt() == ']'.code) {
                pos = p + 1
                return out
            } else if (skipWs() == ','.code) {
                pos++
            } else {
                expect(']')
                return out
            }
        }
    }

    private fun readGroups(): Int {
        expect('[')
        if (skipWs() == ']'.code) {
            pos++
            return 0
        }
        var count = 0
        while (true) {
            expect('[')
            if (skipWs() != ']'.code) {
                val paIdx = readInt()
                var csv = ""
                val p = pos
                if (p < len && data[p].toInt() == ','.code) {
                    pos = p + 1
                    csv = readString()
                    while (skipWs() == ','.code) {
                        pos++
                        skipValue()
                    }
                } else if (skipWs() == ','.code) {
                    pos++
                    csv = readString()
                    while (skipWs() == ','.code) {
                        pos++
                        skipValue()
                    }
                }
                if (count == rawGroupPaIdx.size) {
                    val newCap = rawGroupPaIdx.size shl 1
                    rawGroupPaIdx = rawGroupPaIdx.copyOf(newCap)
                    rawGroupCsv = rawGroupCsv.copyOf(newCap)
                }
                rawGroupPaIdx[count] = paIdx
                rawGroupCsv[count] = csv
                count++
            }
            expect(']')
            val p2 = pos
            if (p2 < len && data[p2].toInt() == ','.code) {
                pos = p2 + 1
            } else if (p2 < len && data[p2].toInt() == ']'.code) {
                pos = p2 + 1
                return count
            } else if (skipWs() == ','.code) {
                pos++
            } else {
                expect(']')
                return count
            }
        }
    }

    companion object {
        private const val STREAM_BUF_SIZE = 65_536
        private const val MAX_SKIP_DEPTH = 64
        private const val MAX_EXPECTED_ENTRIES = 100_000
    }
}
