package com.ez.flipperremote

import com.ez.flipperremote.catalog.CatalogLookupIndex
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.IrdbRepository
import com.ez.flipperremote.catalog.ParsedCatalogIndex
import com.ez.flipperremote.catalog.ParsedCommandGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

class IrdbIndexEngineTest {
    @Test
    fun parsesAndSearchesCuratedIndexAndSiblings() {
        val sample = """
            {"schema":1,"count":3,"entries":[
              {"p":"Fans/Senko/Senko_TR1628.ir","c":"Fans","b":"Senko","m":"TR1628","k":["Power","Speed","Swing"],"f":["NEC:00000000"],"ac":false},
              {"p":"Fans/Asia/Asia_Fan.ir","c":"Fans","b":"Asia","m":"Vina","k":["Power","Timer","Speed","Swing"],"f":["NEC:00000000"],"ac":false},
              {"p":"Converted (IRDB)/TVs/LG/LG_1.ir","c":"Converted (IRDB) - TVs","b":"LG","m":"1","k":["Power"],"f":["NEC:04000000"],"ac":false}
            ]}
        """.trimIndent()

        val entries = IrdbIndexEngine.parseIndexJson(sample)
        assertEquals(3, entries.size)

        val cats = IrdbIndexEngine.summarizeCategories(entries) { it.path.contains("Senko") }
        assertEquals("Fans", cats.first().name)
        assertEquals(1, cats.first().cachedCount)
        assertTrue(cats.last().isConverted)

        val search = IrdbIndexEngine.search(entries, "senko")
        assertEquals("Senko", search.first().brand)

        val siblings = IrdbIndexEngine.findSiblings(entries, setOf("NEC:00 00 00 00"), excludePath = entries[0].path)
        assertEquals(1, siblings.size)
        assertEquals("Asia", siblings.first().brand)
    }

    @Test
    fun encodesSpacesInRawGithubUrl() {
        val url = IrdbIndexEngine.buildRawGithubUrl("rev1", "LED Lighting/Generic RGB/My Remote.ir")
        assertEquals(
            "https://raw.githubusercontent.com/Lucaslhm/Flipper-IRDB/rev1/LED%20Lighting/Generic%20RGB/My%20Remote.ir",
            url,
        )
    }

    @Test
    fun bundledMultiCatalogAssetParsesAllThreeSources() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        assertTrue("Bundled irdb-index.json.gz must exist", gzFile.isFile)
        val rawJson = GZIPInputStream(gzFile.inputStream()).bufferedReader().use { it.readText() }
        val catalog = IrdbIndexEngine.parseCatalogIndex(rawJson)
        val streamCatalog = GZIPInputStream(gzFile.inputStream()).use { IrdbIndexEngine.parseCatalogIndex(it) }
        assertEquals(catalog.sources, streamCatalog.sources)
        assertEquals(catalog.entries.size, streamCatalog.entries.size)
        assertEquals(catalog.entries.first().path, streamCatalog.entries.first().path)
        assertEquals(catalog.entries.last().path, streamCatalog.entries.last().path)
        assertEquals(3, catalog.sources.size)
        assertTrue("Expected > 12000 entries, got ${catalog.entries.size}", catalog.entries.size > 12_000)
        assertTrue(catalog.entries.any { it.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE })
        assertTrue(catalog.entries.any { it.sourceId == IrdbRemoteEntry.SOURCE_FLIPPER_IRDB })
        assertTrue(catalog.entries.any { it.sourceId == IrdbRemoteEntry.SOURCE_SMART_IR })

        // Brand alias & typo normalization + Mi Remote matchId resolution
        val withStateful = IrdbIndexEngine.buildStatefulAcCatalogEntries() + catalog.entries
        assertTrue("Funiki alias should find Coolix Stateful AC", IrdbIndexEngine.search(withStateful, "funiki", "ACs").isNotEmpty())
        assertTrue("Aikibi alias should find Aux Stateful AC", IrdbIndexEngine.search(withStateful, "aikibi", "ACs").isNotEmpty())
        assertTrue("Mitsubishi typo fix should find fan 4695", IrdbIndexEngine.findByMiRemoteMatchId(catalog.entries, "kk_6_122_4695", "Mitsubishi") != null)
        assertTrue("KDK 11357 matchId should resolve", IrdbIndexEngine.findByMiRemoteMatchId(catalog.entries, "kk_6_2253_11357", "KDK") != null)
        assertTrue("Westinghouse 11577 matchId should resolve", IrdbIndexEngine.findByMiRemoteMatchId(catalog.entries, "kk_6_1804_11577", "Westinghouse") != null)
        assertTrue("TCL xm_1_230 matchId should resolve", IrdbIndexEngine.findByMiRemoteMatchId(catalog.entries, "xm_1_230", "TCL") != null)
    }

    @Test
    fun structuredQueryNormalizesProtocolAddressAndWarnsOnUnknown() {
        val parsed = IrdbIndexEngine.parseCatalogQuery("""proto:NEC addr:00 key:"On / Speed" src:mi cached:true fan""")
        assertEquals("NEC", parsed.protocolFilter)
        assertEquals("00000000", parsed.addressHex)
        assertEquals("onspeed", parsed.keyFilter)
        assertEquals(IrdbRemoteEntry.SOURCE_MI_REMOTE, parsed.sourceIdFilter)
        assertEquals(true, parsed.cachedOnly)
        assertEquals("NEC:00000000", parsed.normalizedChip)
        assertNull(parsed.warning)
        assertEquals(listOf("fan"), parsed.freeTokens)

        val shorthand = IrdbIndexEngine.parseCatalogQuery("samsung32:07")
        assertEquals("SAMSUNG32", shorthand.protocolFilter)
        assertEquals("07000000", shorthand.addressHex)
        assertEquals("SAMSUNG32:07000000", shorthand.normalizedChip)

        val badOp = IrdbIndexEngine.parseCatalogQuery("bogus:123")
        assertNotNull(badOp.warning)

        val badProto = IrdbIndexEngine.parseCatalogQuery("proto:notarealproto")
        assertNotNull(badProto.warning)
    }

    @Test
    fun exactMirrorDedupCollapsesSenkoAndPreservesDistinctSamsungVariants() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val catalog = GZIPInputStream(gzFile.inputStream()).use { IrdbIndexEngine.parseCatalogIndex(it) }
        val entries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + catalog.entries

        // Senko TR828 has 2 exact cross-source mirrors (Mi Remote + Flipper-IRDB) -> collapses to 1 with mirrorCount=2
        val senko = IrdbIndexEngine.searchCatalog(entries, query = "senko", category = "Fans", dedupMirrors = true)
        assertEquals(1, senko.totalMatchedCount)
        assertEquals(2, senko.items.first().mirrorCount)

        // Igenix DF0035TBL has 2 exact cross-source mirrors -> collapses to 1 with mirrorCount=2
        val igenix = IrdbIndexEngine.searchCatalog(entries, query = "igenix", category = "Fans", dedupMirrors = true)
        assertEquals(1, igenix.totalMatchedCount)
        assertEquals(2, igenix.items.first().mirrorCount)

        // Samsung TVs must NOT collapse into 6 buckets; distinct command layouts remain distinct
        val samsung = IrdbIndexEngine.searchCatalog(entries, brandExact = "Samsung", category = "TVs", dedupMirrors = true, limit = 200)
        assertTrue("Expected > 60 unique Samsung TV layouts, got ${samsung.totalMatchedCount}", samsung.totalMatchedCount in 60..116)

        // proto:NEC addr:00 in Fans finds all 52 NEC:00000000 fans cleanly
        val necFans = IrdbIndexEngine.searchCatalog(entries, query = "proto:NEC addr:00", category = "Fans", dedupMirrors = false, limit = 100)
        assertEquals(52, necFans.totalMatchedCount)

        // Funiki surfaces all 3 separate Stateful AC families (Coolix / Midea, Midea 48-bit, Gree)
        val funiki = IrdbIndexEngine.searchCatalog(entries, query = "funiki", category = "ACs", sourceId = IrdbRemoteEntry.SOURCE_STATEFUL_AC)
        val names = funiki.items.map { it.entry.brand }.toSet()
        assertTrue("Expected Coolix / Midea, got $names", "Coolix / Midea" in names)
        assertTrue("Expected Midea 48-bit, got $names", "Midea 48-bit" in names)
        assertTrue("Expected Gree, got $names", "Gree" in names)

        // Converted entries excluded by default and counted accurately
        val defaultAll = IrdbIndexEngine.searchCatalog(entries, query = "samsung", includeConverted = false)
        assertTrue("Expected excluded Converted count > 0", defaultAll.excludedConvertedCount > 0)
        assertTrue("No Converted entries in default result", defaultAll.items.none { it.entry.isConverted })
    }

    @Test
    fun preTruncationHashCollapsesLargeExactMirrorsOnlyWhenHashesMatch() {
        val json = """
            {"schema":4,"count":3,"pa":["NEC:00000000"],"entries":[
              {"s":0,"p":"TVs/Brand/A.ir","c":"TVs","b":"Brand","m":"Model A","k":["Power"],"kc":40,"g":[[0,"01@0"]],"h":"abcdef0123456789"},
              {"s":1,"p":"TVs/Brand/A_copy.ir","c":"TVs","b":"Brand","m":"Model A Copy","k":["Power"],"kc":40,"g":[[0,"01@0"]],"h":"abcdef0123456789"},
              {"s":1,"p":"TVs/Brand/B_diff.ir","c":"TVs","b":"Brand","m":"Model B","k":["Power"],"kc":40,"g":[[0,"01@0"]],"h":"9999999999999999"}
            ]}
        """.trimIndent()
        val parsed = IrdbIndexEngine.parseCatalogIndex(json).entries
        val res = IrdbIndexEngine.searchCatalog(parsed, dedupMirrors = true)
        assertEquals(2, res.totalMatchedCount)
        assertEquals(2, res.items.first { it.entry.model == "Model A" }.mirrorCount)
        assertEquals(1, res.items.first { it.entry.model == "Model B" }.mirrorCount)
    }

    @Test
    fun trigramIndexMatchesLinearScanExactParity() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val catalog = GZIPInputStream(gzFile.inputStream()).use { IrdbIndexEngine.parseCatalogIndex(it) }
        val baseEntries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + catalog.entries

        val queries = listOf(
            "samsung",
            "samsung tv",
            "lg",
            "lg tv",
            "ac",
            "mi",
            "xiaomi",
            "funiki",
            "funiki ac",
            "kdk fan",
            "daikin",
            "senko",
            "igenix",
            "proto:NEC samsung",
            "proto:NEC addr:00 fan",
            "key:swing fan",
            "src:mi sony",
            "\"air purifiers\"",
            "zzzz_nonexistent_xyz",
            "a",
        )
        // Compute all unindexed linear baselines first so CatalogLookupIndex.slot0 is never evicted mid-test.
        val expectedByQuery = queries.associateWith { q ->
            val linearEntries = ArrayList(baseEntries)
            val res = IrdbIndexEngine.searchCatalog(linearEntries, query = q, dedupMirrors = true, limit = 120)
            assertFalse("Linear baseline unexpectedly built trigram index for '$q'", IrdbIndexEngine.isTrigramIndexBuilt(linearEntries))
            res
        }

        // Warm trigram index once on `indexedEntries` (triggers on 2nd free-text query) and assert it actually built.
        val indexedEntries = ArrayList(baseEntries)
        IrdbIndexEngine.searchCatalog(indexedEntries, query = "warmup_a")
        IrdbIndexEngine.searchCatalog(indexedEntries, query = "warmup_b")
        assertTrue("Expected trigram index to be built after 2 free-text queries", IrdbIndexEngine.isTrigramIndexBuilt(indexedEntries))

        for (q in queries) {
            val expected = expectedByQuery.getValue(q)
            val actual = IrdbIndexEngine.searchCatalog(indexedEntries, query = q, dedupMirrors = true, limit = 120)
            assertTrue("Expected trigram index to stay active for '$q'", IrdbIndexEngine.isTrigramIndexBuilt(indexedEntries))
            assertEquals("totalMatchedCount mismatch for '$q'", expected.totalMatchedCount, actual.totalMatchedCount)
            assertEquals("excludedConvertedCount mismatch for '$q'", expected.excludedConvertedCount, actual.excludedConvertedCount)
            assertEquals(
                "item order/mirrors mismatch for '$q'",
                expected.items.map { it.entry.uniqueKey to it.mirrorCount },
                actual.items.map { it.entry.uniqueKey to it.mirrorCount },
            )
        }
    }

    @Test
    fun brandSearchPrefersCommonDeviceTypesLikeTvOverReceiversAndCategoryCountsMatchDedup() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val catalog = GZIPInputStream(gzFile.inputStream()).use { IrdbIndexEngine.parseCatalogIndex(it) }
        val entries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + catalog.entries

        val sony = IrdbIndexEngine.searchCatalog(entries, query = "sony", includeConverted = false, dedupMirrors = true, limit = 10)
        assertTrue("Expected Sony matches", sony.items.isNotEmpty())
        assertEquals("Sony", sony.items.first().entry.brand)
        assertEquals("TVs", sony.items.first().entry.category)
        assertTrue("Top 3 Sony matches should be TVs", sony.items.take(3).all { it.entry.category == "TVs" })

        val sonyAudio = IrdbIndexEngine.searchCatalog(entries, query = "sony receiver", includeConverted = false, dedupMirrors = true, limit = 10)
        assertTrue("Expected Sony AV receiver matches", sonyAudio.items.isNotEmpty())
        assertEquals("Audio and Video Receivers", sonyAudio.items.first().entry.category)

        val dedupCats = IrdbIndexEngine.summarizeCategories(entries, dedupMirrors = true) { false }
        val tvTileCount = dedupCats.first { it.name == "TVs" }.remoteCount
        val tvListCount = IrdbIndexEngine.searchCatalog(entries, category = "TVs", includeConverted = false, dedupMirrors = true).totalMatchedCount
        assertEquals("TV tile count must match TV list deduped count", tvListCount, tvTileCount)
    }

    @Test
    fun cacheFileForAllowsDoubleDotFilenameAndRejectsTraversal() {
        val root = Files.createTempDirectory("irdb-cache-test-").toFile()
        try {
            val bomaker = IrdbRemoteEntry(
                path = "SoundBars/Bomaker/Bomaker_Odine_Soundbar..ir",
                category = "SoundBars",
                brand = "Bomaker",
                model = "Odine",
                sourceId = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
            )
            val resolved = IrdbRepository.resolveCacheFile(root, bomaker)
            assertNotNull("Real bundled double-dot filename must resolve", resolved)
            assertTrue(resolved!!.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))

            val badPaths = listOf(
                "",
                "   ",
                "/",
                "../escape.ir",
                "SoundBars/../../escape.ir",
                "SoundBars\\Bomaker\\file.ir",
            )
            for (bad in badPaths) {
                assertNull(
                    "Path '$bad' must be rejected",
                    IrdbRepository.resolveCacheFile(root, bomaker.copy(path = bad)),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun repositoryHelpersValidateIrContentEnforceByteLimitAndWriteAtomically() {
        assertTrue(IrdbRepository.isValidFlipperIrContent("Filetype: IR signals file\nVersion: 1\n"))
        assertTrue(IrdbRepository.isValidFlipperIrContent("name: Power\ntype: parsed\n"))
        assertFalse(IrdbRepository.isValidFlipperIrContent(""))
        assertFalse(IrdbRepository.isValidFlipperIrContent("   \n\t  "))
        assertFalse(IrdbRepository.isValidFlipperIrContent("<html><body>404 Not Found</body></html>"))

        val small = ByteArrayInputStream("hello".toByteArray(StandardCharsets.UTF_8))
        assertEquals("hello", IrdbRepository.readBoundedUtf8(small, maxBytes = 16))

        val huge = ByteArrayInputStream(ByteArray(32) { 'A'.code.toByte() })
        var threw = false
        try {
            IrdbRepository.readBoundedUtf8(huge, maxBytes = 16)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Expected bounded read to throw past limit", threw)

        val dir = Files.createTempDirectory("irdb-atomic-").toFile()
        try {
            val target = File(dir, "sub/test.ir")
            IrdbRepository.writeAtomically(target, "Filetype: IR signals file\nVersion: 1\n")
            IrdbRepository.writeAtomically(target, "Filetype: IR signals file\nVersion: 2\n")
            assertEquals("Filetype: IR signals file\nVersion: 2\n", target.readText())
            val leftovers = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
            assertTrue("Expected no leftover .tmp files, found $leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lookupIndexPreservesHigherLimitAndSublistDoesNotEvictMainCatalog() {
        val mainList = (0 until 150).map { i ->
            IrdbRemoteEntry(
                path = "TVs/Brand$i/Model$i.ir",
                category = "TVs",
                brand = "Brand$i",
                model = "Model$i",
                buttons = listOf("Power"),
                sourceId = if (i % 2 == 0) IrdbRemoteEntry.SOURCE_MI_REMOTE else IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
                commandGroups = listOf(ParsedCommandGroup("NEC:04000000", setOf("08"))),
            )
        }
        val catalog = ParsedCatalogIndex(IrdbIndexEngine.DEFAULT_SOURCES, mainList)
        val mainLookup = catalog.lookupIndex
        assertNotNull(mainLookup)
        assertSame(mainLookup, CatalogLookupIndex.forEntries(mainList))

        // Warm trigram index on main list
        IrdbIndexEngine.searchCatalog(mainList, query = "brand1")
        IrdbIndexEngine.searchCatalog(mainList, query = "brand2")
        assertTrue(IrdbIndexEngine.isTrigramIndexBuilt(mainList))

        // Query a smaller filtered sublist (>= 64 entries) — must NOT evict mainList from slot0
        val subList = mainList.filter { it.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE }
        assertTrue(subList.size >= 64 && subList.size < mainList.size)
        IrdbIndexEngine.searchCatalog(subList, query = "brand4")
        assertSame(mainLookup, CatalogLookupIndex.forEntries(mainList))
        assertTrue("Main trigram index must survive smaller sublist lookup", IrdbIndexEngine.isTrigramIndexBuilt(mainList))

        // Higher computedLimit must not be overwritten by lower computedLimit
        val high = CatalogLookupIndex.CachedEmptySearch(emptyList(), 150, 0, computedLimit = 200)
        val low = CatalogLookupIndex.CachedEmptySearch(emptyList(), 150, 0, computedLimit = 50)
        mainLookup!!.putCachedEmptySearch(includeConverted = false, dedupMirrors = true, result = high)
        mainLookup.putCachedEmptySearch(includeConverted = false, dedupMirrors = true, result = low)
        assertEquals(200, mainLookup.getCachedEmptySearch(false, true, 150)?.computedLimit)

        // In-place sourceId filtering in summarizeCategories matches sublist result without thrashing
        val inPlace = IrdbIndexEngine.summarizeCategories(mainList, dedupMirrors = false, sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE) { false }
        val filtered = IrdbIndexEngine.summarizeCategories(subList, dedupMirrors = false) { false }
        assertEquals(filtered, inPlace)
    }

    @Test
    fun mirrorDigestIsThreadSafeUnderConcurrentComputation() {
        val entries = (0 until 120).map { i ->
            IrdbRemoteEntry(
                path = "Fans/Demo/Model_$i.ir",
                category = "Fans",
                brand = "Demo",
                model = "Model_$i",
                buttons = listOf("Power", "Speed"),
                fingerprints = listOf("NEC:00000000"),
                commandGroups = listOf(
                    ParsedCommandGroup(
                        protocolAddress = "NEC:00000000",
                        commands = setOf(String.format("%02X", i % 200)),
                        commandButtons = mapOf(String.format("%02X", i % 200) to listOf("Power")),
                    )
                ),
            )
        }
        val expected = entries.map { IrdbIndexEngine.exactMirrorKey(it.copy()) }
        val threads = 8
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        repeat(threads) {
            Thread {
                try {
                    startLatch.await()
                    for (i in entries.indices) {
                        val key = IrdbIndexEngine.exactMirrorKey(entries[i])
                        if (key != expected[i]) {
                            failure.compareAndSet(null, AssertionError("Mismatch at $i: $key != ${expected[i]}"))
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }.start()
        }
        startLatch.countDown()
        doneLatch.await()
        assertNull("Concurrent mirror digest race: ${failure.get()}", failure.get())
    }

    @Test
    fun analyticsFixesMiRemoteMatchIdCategorySortBrandGroupAndSiblingDedup() {
        // 1. Mi Remote matchId mapping (kk_8/10/12/13, mx_6, delimiter boundary)
        val miEntries = listOf(
            IrdbRemoteEntry("database/categories/TVs/TCL/TCL_100_xm_1_230/TCL_100_xm_1_230.ir", "TVs", "TCL", "230", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/A_V_receiver/ADA/ADA_1959_1959_10367/ADA_1959_1959_10367.ir", "Audio and Video Receivers", "ADA", "10367", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/Projector/BenQ/BenQ_55_55_8592/BenQ_55_55_8592.ir", "Projectors", "BenQ", "8592", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/Box/Roku/Roku_77_77_5757/Roku_77_77_5757.ir", "Streaming Devices", "Roku", "5757", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/Camera/Canon/Canon_84_84_12112/Canon_84_84_12112.ir", "Cameras", "Canon", "12112", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/Fan/KDK/KDK_99_99_4733/KDK_99_99_4733.ir", "Fans", "KDK", "4733", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
            IrdbRemoteEntry("database/categories/TVs/Wrong/Wrong_99_99_4733/Wrong_99_99_4733.ir", "TVs", "Wrong", "4733", sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE),
        )
        assertNull("Prefix xm_1_23 must not falsely match xm_1_230", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "xm_1_23", "TCL"))
        assertEquals("TCL", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "xm_1_230", "TCL")?.brand)
        assertEquals("Audio and Video Receivers", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "kk_8_1959_10367", "ADA")?.category)
        assertEquals("Projectors", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "kk_10_55_8592", "BenQ")?.category)
        assertEquals("Streaming Devices", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "kk_12_77_5757", "Roku")?.category)
        assertEquals("Cameras", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "kk_13_84_12112", "Canon")?.category)
        assertEquals("Fans", IrdbIndexEngine.findByMiRemoteMatchId(miEntries, "mx_6_99_4733", "KDK")?.category)

        // 2. summarizeCategories(dedupMirrors = true) sorts non-curated categories by uniqueCount (indexed >= 64 entries)
        val catEntries = ArrayList<IrdbRemoteEntry>()
        // Non-curated "ZebraCat": 40 identical mirrors -> uniqueCount = 1
        repeat(40) { i ->
            catEntries.add(
                IrdbRemoteEntry(
                    path = "ZebraCat/B/M_$i.ir",
                    category = "ZebraCat",
                    brand = "B",
                    model = "M_$i",
                    buttons = listOf("Power"),
                    commandGroups = listOf(ParsedCommandGroup("NEC:01000000", setOf("01"))),
                    exactSignalHash = "samehash00000001",
                )
            )
        }
        // Non-curated "AlphaCat": 30 distinct remotes -> uniqueCount = 30
        repeat(30) { i ->
            catEntries.add(
                IrdbRemoteEntry(
                    path = "AlphaCat/B/M_$i.ir",
                    category = "AlphaCat",
                    brand = "B",
                    model = "M_$i",
                    buttons = listOf("Power"),
                    commandGroups = listOf(ParsedCommandGroup("NEC:02000000", setOf(String.format("%02X", i)))),
                    exactSignalHash = String.format("uniqhash%08d", i),
                )
            )
        }
        val catSummary = IrdbIndexEngine.summarizeCategories(catEntries, dedupMirrors = true) { false }
        assertEquals(listOf("AlphaCat", "ZebraCat"), catSummary.map { it.name })
        assertEquals(30, catSummary[0].remoteCount)
        assertEquals(1, catSummary[1].remoteCount)

        // 3. summarizeBrands honors categoryGroup even when category is also non-null (indexed >= 64 entries)
        val mismatchBrands = IrdbIndexEngine.summarizeBrands(
            entries = catEntries,
            category = "AlphaCat",
            categoryGroup = setOf("ZebraCat"),
            includeConverted = false,
            dedupMirrors = true,
        )
        assertTrue("Non-overlapping category and categoryGroup must return empty", mismatchBrands.isEmpty())

        // 4. findSiblings does not double-count duplicate fingerprints within one entry
        val dupFpEntry = IrdbRemoteEntry(
            path = "TVs/A/Dup.ir",
            category = "TVs",
            brand = "A",
            model = "Dup",
            fingerprints = listOf("NEC:04000000", "NEC:04 00 00 00", "nec:04000000"),
        )
        val twoDistinctFpEntry = IrdbRemoteEntry(
            path = "TVs/B/Two.ir",
            category = "TVs",
            brand = "B",
            model = "Two",
            fingerprints = listOf("NEC:04000000", "SAMSUNG32:07000000"),
        )
        val siblings = IrdbIndexEngine.findSiblings(
            entries = listOf(dupFpEntry, twoDistinctFpEntry),
            fingerprints = setOf("NEC:04000000", "SAMSUNG32:07000000"),
        )
        assertEquals(listOf("Two", "Dup"), siblings.map { it.model })
    }

    @Test
    fun queryParserAliasScoringLimitsAndCatalogParserHardening() {
        // Strict hex validation for addr: and shorthand PROTO:ADDR
        val badAddr = IrdbIndexEngine.parseCatalogQuery("addr:samsung")
        assertNull(badAddr.addressHex)
        assertNotNull(badAddr.warning)

        val badShort = IrdbIndexEngine.parseCatalogQuery("nec:samsung")
        assertNull(badShort.protocolFilter)
        assertNull(badShort.addressHex)
        assertNotNull(badShort.warning)

        val hexPrefixed = IrdbIndexEngine.parseCatalogQuery("addr:0x04-FB")
        assertEquals("04FB0000", hexPrefixed.addressHex)
        assertNull(hexPrefixed.warning)

        val shortPrefixed = IrdbIndexEngine.parseCatalogQuery("nec:0x04-fb")
        assertEquals("NEC", shortPrefixed.protocolFilter)
        assertEquals("04FB0000", shortPrefixed.addressHex)
        assertNull(shortPrefixed.warning)

        // rawOnly clears proto and addrHex
        val rawCleared = IrdbIndexEngine.parseCatalogQuery("proto:NEC addr:00 proto:raw")
        assertTrue(rawCleared.rawOnly)
        assertNull(rawCleared.protocolFilter)
        assertNull(rawCleared.addressHex)

        // key: preserves +, -, −
        val volPlusEntry = IrdbRemoteEntry("TVs/LG/P.ir", "TVs", "LG", "P", buttons = listOf("Vol+"))
        val volMinusEntry = IrdbRemoteEntry("TVs/LG/M.ir", "TVs", "LG", "M", buttons = listOf("Vol-"))
        val volUnicodeMinus = IrdbRemoteEntry("TVs/LG/U.ir", "TVs", "LG", "U", buttons = listOf("Vol−"))
        val volPlusSearch = IrdbIndexEngine.searchCatalog(listOf(volPlusEntry, volMinusEntry, volUnicodeMinus), query = "key:vol+", dedupMirrors = false)
        assertEquals(listOf("P"), volPlusSearch.items.map { it.entry.model })
        val volMinusSearch = IrdbIndexEngine.searchCatalog(listOf(volPlusEntry, volMinusEntry, volUnicodeMinus), query = "key:vol−", dedupMirrors = false)
        assertEquals(setOf("M", "U"), volMinusSearch.items.map { it.entry.model }.toSet())

        // Alias scoring takes true maximum across aliases before 0.85x scaling
        // For "funiki", aliases are ["coolix", "midea", "gree"].
        // Entry A has brand="Coolix" (50) and model="Midea" (45) -> must score 42, NOT be overwritten down to 38!
        // Entry B has brand="Zzz" and model="Gree" (45) -> scores 38.
        val aliasA = IrdbRemoteEntry("ACs/Coolix/Midea.ir", "ACs", "Coolix", "Midea")
        val aliasB = IrdbRemoteEntry("ACs/Zzz/Gree.ir", "ACs", "Zzz", "Gree")
        val aliasHits = IrdbIndexEngine.search(listOf(aliasB, aliasA), "funiki")
        assertEquals(listOf("Coolix", "Zzz"), aliasHits.map { it.brand })

        // search() clamps huge limit without OOM, and blank protocolFilter is ignored
        assertEquals(2, IrdbIndexEngine.search(listOf(aliasA, aliasB), "funiki", limit = Int.MAX_VALUE).size)
        val blankProto = IrdbIndexEngine.searchCatalog(listOf(volPlusEntry), protocolFilter = "   ", dedupMirrors = false)
        assertEquals(1, blankProto.totalMatchedCount)

        // Parser hardening: clamped count, huge/negative sourceId, deferred pa/sources ordering
        val reorderedJson = """
            {
              "schema": 4,
              "count": 2000000000,
              "entries": [
                {"s": 999999999, "p": "TVs/Demo/A.ir", "c": "TVs", "b": "Demo", "m": "A", "k": ["Power"], "g": [[0, "08@0"]]},
                {"s": -5, "p": "TVs/Demo/B.ir", "c": "TVs", "b": "Demo", "m": "B", "k": ["Mute"], "g": [[1, "09@0"]]}
              ],
              "pa": ["NEC:04000000", "SAMSUNG32:07000000"],
              "sources": [
                {"id": 999999999, "name": "HugeSource", "repo": "r/a", "rev": "1"},
                {"id": -5, "name": "NegSource", "repo": "r/b", "rev": "2"}
              ]
            }
        """.trimIndent()
        val parsed = IrdbIndexEngine.parseCatalogIndex(reorderedJson)
        assertEquals(2, parsed.entries.size)
        assertEquals("HugeSource", parsed.entries[0].sourceName)
        assertEquals(listOf("NEC:04000000"), parsed.entries[0].fingerprints)
        assertEquals(setOf("08"), parsed.entries[0].commandGroups.single().commands)
        assertEquals(listOf("Power"), parsed.entries[0].commandGroups.single().commandButtons["08"])
        assertEquals("NegSource", parsed.entries[1].sourceName)
        assertEquals(listOf("SAMSUNG32:07000000"), parsed.entries[1].fingerprints)

        // Deeply nested unknown value must throw IllegalArgumentException (not StackOverflowError)
        val deepNest = "[".repeat(100) + "]".repeat(100)
        val badDepthJson = """{"schema":4,"unknown":$deepNest,"entries":[]}"""
        var depthThrew = false
        try {
            IrdbIndexEngine.parseCatalogIndex(badDepthJson)
        } catch (_: IllegalArgumentException) {
            depthThrew = true
        }
        assertTrue("Expected deep nesting to throw IllegalArgumentException", depthThrew)
    }
}
