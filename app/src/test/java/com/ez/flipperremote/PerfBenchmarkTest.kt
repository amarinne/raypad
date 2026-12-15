package com.ez.flipperremote

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.ButtonSignalQuery
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.FlipperRfidKeyParser
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzKeyInfo
import com.ez.flipperremote.ui.RemoteDisplayFormat
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt

/**
 * Repeatable JVM microbenchmark harness for RayPad's CPU/allocation hot paths.
 *
 * Skipped during regular `:app:testDebugUnitTest` unless `-DrunPerfBench=true` is passed.
 */
class PerfBenchmarkTest {

    private data class BenchStats(
        val name: String,
        val runs: Int,
        val medianMs: Double,
        val meanMs: Double,
        val p95Ms: Double,
        val minMs: Double,
        val stddevMs: Double,
    )

    private inline fun measure(
        name: String,
        warmup: Int = 3,
        runs: Int = 15,
        block: () -> Any?,
    ): BenchStats {
        var sink = 0
        repeat(warmup) {
            sink = sink xor (block()?.hashCode() ?: 0)
        }
        val samples = DoubleArray(runs)
        for (i in 0 until runs) {
            val t0 = System.nanoTime()
            sink = sink xor (block()?.hashCode() ?: 0)
            val dt = (System.nanoTime() - t0) / 1_000_000.0
            samples[i] = dt
        }
        if (sink == Int.MIN_VALUE) println("") // prevent dead-code elimination
        val sorted = samples.sorted()
        val median = if (runs % 2 == 1) sorted[runs / 2] else (sorted[runs / 2 - 1] + sorted[runs / 2]) / 2.0
        val mean = samples.average()
        val p95Idx = ((runs - 1) * 0.95).toInt().coerceIn(0, runs - 1)
        val variance = samples.map { (it - mean) * (it - mean) }.average()
        return BenchStats(
            name = name,
            runs = runs,
            medianMs = median,
            meanMs = mean,
            p95Ms = sorted[p95Idx],
            minMs = sorted.first(),
            stddevMs = sqrt(variance),
        )
    }

    @Test
    fun runPerfBenchmarks() {
        assumeTrue("Pass -DrunPerfBench=true to run perf benchmarks", System.getProperty("runPerfBench") == "true")

        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val gzBytes = gzFile.readBytes()
        val rawJsonBytes = GZIPInputStream(ByteArrayInputStream(gzBytes)).use { it.readBytes() }
        val rawJson = rawJsonBytes.toString(Charsets.UTF_8)

        val catalog = IrdbIndexEngine.parseCatalogIndex(rawJson)
        val entries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + catalog.entries

        val results = mutableListOf<BenchStats>()

        // 1. Full catalog index parse from uncompressed bytes/stream (what APK asset open returns)
        results += measure("irdb_parse_stream_full", warmup = 2, runs = 9) {
            IrdbIndexEngine.parseCatalogIndex(ByteArrayInputStream(rawJsonBytes)).entries.size
        }

        // 2. Full catalog index parse from already-read JSON string
        results += measure("irdb_parse_json_only", warmup = 2, runs = 9) {
            IrdbIndexEngine.parseCatalogIndex(rawJson).entries.size
        }

        // 3. Catalog search: empty query (initial Find Remote screen)
        results += measure("irdb_search_empty", warmup = 4, runs = 20) {
            IrdbIndexEngine.search(entries, "", null, null).size
        }

        // 4. Catalog search: 2-token brand+category ("samsung tv")
        results += measure("irdb_search_samsung_tv", warmup = 4, runs = 20) {
            IrdbIndexEngine.search(entries, "samsung tv", null, null).size
        }

        // 5. Catalog search: alias query ("funiki ac")
        results += measure("irdb_search_alias_funiki", warmup = 4, runs = 20) {
            IrdbIndexEngine.search(entries, "funiki ac", null, null).size
        }

        // 6. Catalog category summary (12,737 entries)
        results += measure("irdb_summarize_categories", warmup = 4, runs = 20) {
            IrdbIndexEngine.summarizeCategories(entries) { false }.size
        }

        // 7. Sibling lookup by protocol:address fingerprints
        results += measure("irdb_find_siblings", warmup = 4, runs = 20) {
            IrdbIndexEngine.findSiblings(entries, setOf("NEC:00 00 00 00", "SAMSUNG32:07 07 00 00")).size
        }

        // 8. Signal matcher ("Identify a Remote" with 3 realistic captured signals)
        val sampleCaptured = listOf<IrSignal>(
            IrSignal.Parsed("Power", "NEC", "00 00 00 00", "45 00 00 00"),
            IrSignal.Parsed("Speed", "NEC", "00 00 00 00", "46 00 00 00"),
            IrSignal.Parsed("Swing", "NEC", "00 00 00 00", "47 00 00 00"),
        )
        results += measure("matcher_identify_3sig", warmup = 3, runs = 15) {
            IrSignalMatcher.match(sampleCaptured, entries).matches.size
        }

        // 9. Button signal pivot ("Shared Signal" scan across 12,737 entries)
        val pivotQuery = listOf(ButtonSignalQuery(sampleCaptured[0], "Power"))
        val siblingSignals = (0 until 12).map { i ->
            IrSignal.Parsed("Key_$i", "NEC", "00 00 00 00", String.format(Locale.ROOT, "%02X 00 00 00", 0x40 + i))
        }
        results += measure("matcher_pivot_1sig", warmup = 3, runs = 15) {
            IrSignalMatcher.matchByButtonSignals(
                queries = pivotQuery,
                entries = entries,
                categoryFilter = "Fans",
                sourceSiblingSignals = siblingSignals,
            ).matches.size
        }

        // 10. Realistic 50-button IR file parse
        val bigIrContent = buildString {
            appendLine("Filetype: IR signals file")
            appendLine("Version: 1")
            for (i in 0 until 40) {
                appendLine("#")
                appendLine("name: Btn_$i")
                appendLine("type: parsed")
                appendLine("protocol: NEC")
                appendLine("address: 04 00 00 00")
                appendLine("command: ${String.format(Locale.ROOT, "%02X 00 00 00", i)}")
            }
            for (i in 0 until 10) {
                appendLine("#")
                appendLine("name: Raw_$i")
                appendLine("type: raw")
                appendLine("frequency: 38000")
                appendLine("duty_cycle: 0.330000")
                appendLine("data: " + (0 until 68).joinToString(" ") { if (it % 2 == 0) "560" else "1680" })
            }
        }
        results += measure("ir_file_parse_50btn", warmup = 5, runs = 25) {
            val sigs = IrFileCodec.parse(bigIrContent)
            IrPrimarySignalSelector.selectPowerSignal(sigs)?.name?.length ?: sigs.size
        }

        // 11. Realistic 60-item library summarize + SubGhz grouping + UI list display formatting
        val sampleSubContent = """
            Filetype: Flipper SubGhz Key File
            Version: 1
            Frequency: 433920000
            Preset: FuriHalSubGhzPresetOok650Async
            Protocol: Princeton
            Bit: 24
            Key: 00 00 00 00 00 12 34 56
            TE: 350
        """.trimIndent()
        val sampleNfcContent = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: Mifare Classic
            UID: 04 11 22 33
            ATQA: 00 04
            SAK: 08
        """.trimIndent()
        val sampleRfidContent = """
            Filetype: Flipper RFID key
            Version: 1
            Key type: EM4100
            Data: 01 02 03 04 05
        """.trimIndent()

        val mockItems = buildList {
            for (i in 0 until 25) {
                add(
                    SavedItem(
                        id = "infrared/Living_TV_$i.ir",
                        kind = ItemKind.IR,
                        title = "Samsung_Living_TV_$i",
                        fileName = "Living_TV_$i.ir",
                        absolutePath = "/tmp/Living_TV_$i.ir",
                        isPinned = i < 4,
                        room = if (i % 2 == 0) "Living Room" else "Bedroom",
                        category = if (i % 5 == 0) DeviceCategory.AC else DeviceCategory.TV,
                        subtitleDetail = "40 buttons",
                        buttonCount = 40,
                        hasPowerSignal = true,
                        acFamily = if (i % 5 == 0) AcProtocolFamily.DAIKIN else null,
                        lastAcState = if (i % 5 == 0) PersistedAcState(power = true, tempC = 24) else null,
                    )
                )
            }
            val fobNames = listOf("Home_garage_door", "Gate1", "Gate2", "ShopGate", "Shutter_main")
            val actions = listOf("up", "down", "lock", "unlock")
            for (fob in fobNames) {
                for (act in actions) {
                    add(
                        SavedItem(
                            id = "subghz/${fob}_$act.sub",
                            kind = ItemKind.SUB_GHZ,
                            title = "${fob}_$act",
                            fileName = "${fob}_$act.sub",
                            absolutePath = "/tmp/${fob}_$act.sub",
                            category = DeviceCategory.FLIPPER_KEYS,
                            subtitleDetail = "433.92 MHz · Princeton · 24-bit",
                            subGhzInfo = SubGhzKeyInfo(433_920_000L, "Princeton", 24, 350, false),
                        )
                    )
                }
            }
            for (i in 0 until 10) {
                add(
                    SavedItem(
                        id = "nfc/Office_Card_$i.nfc",
                        kind = ItemKind.NFC,
                        title = "Office_Card_$i",
                        fileName = "Office_Card_$i.nfc",
                        absolutePath = "/tmp/Office_Card_$i.nfc",
                        isPinned = i == 0,
                        category = DeviceCategory.NFC,
                        subtitleDetail = "Mifare Classic · 04 11 22 33",
                    )
                )
            }
            for (i in 0 until 5) {
                add(
                    SavedItem(
                        id = "lfrfid/Gate_Key_$i.rfid",
                        kind = ItemKind.RFID,
                        title = "Gate_Key_$i",
                        fileName = "Gate_Key_$i.rfid",
                        absolutePath = "/tmp/Gate_Key_$i.rfid",
                        category = DeviceCategory.FLIPPER_KEYS,
                        subtitleDetail = "EM4100 · 01 02 03 04 05",
                    )
                )
            }
        }

        results += measure("library_parse_40files", warmup = 3, runs = 15) {
            var acc = 0
            repeat(20) {
                val sigs = IrFileCodec.parse(bigIrContent)
                acc += sigs.size + (if (IrPrimarySignalSelector.selectPowerSignal(sigs) != null) 1 else 0)
            }
            repeat(12) {
                acc += SubGhzGroupEngine.parseKeyInfo(sampleSubContent).shortSummary().length
            }
            repeat(5) {
                acc += FlipperNfcCardParser.parse("id", "title", sampleNfcContent)?.uidHex?.length ?: 0
            }
            repeat(3) {
                acc += FlipperRfidKeyParser.parse("id", "title", sampleRfidContent)?.dataHex?.length ?: 0
            }
            acc
        }

        results += measure("ui_remotes_list_compute_60", warmup = 5, runs = 25) {
            val (groups, standalone) = SubGhzGroupEngine.buildGroups(mockItems, emptyList(), emptyList())
            var acc = groups.size + standalone.size
            for (item in mockItems) {
                val t = RemoteDisplayFormat.displayTitle(item.title, item.category)
                val m = RemoteDisplayFormat.buildItemMeta(item, cleanedTitle = t)
                acc += t.length + m.plainText().length
            }
            acc
        }

        results += measure("ac_encode_all_11_families", warmup = 5, runs = 25) {
            var acc = 0
            val state = AcState(power = true, tempC = 24)
            for (f in AcProtocolFamily.entries) {
                acc += StatefulAcEncoder.encode(f, state).patternUs.size
            }
            acc
        }

        // Additional Round-2 hot paths (dedup search, 50-query batch, structured, brands, cold composite)
        results += measure("search_catalog_empty_dedup", warmup = 3, runs = 15) {
            IrdbIndexEngine.searchCatalog(entries, query = "", dedupMirrors = true).totalMatchedCount
        }
        results += measure("search_catalog_samsung_dedup", warmup = 3, runs = 15) {
            IrdbIndexEngine.searchCatalog(entries, query = "samsung", dedupMirrors = true).totalMatchedCount
        }
        results += measure("search_catalog_structured", warmup = 3, runs = 15) {
            IrdbIndexEngine.searchCatalog(entries, query = "proto:NEC addr:00", category = "Fans", dedupMirrors = false).totalMatchedCount
        }
        results += measure("irdb_summarize_brands_dedup", warmup = 3, runs = 15) {
            IrdbIndexEngine.summarizeBrands(entries, dedupMirrors = true).size
        }
        val seeded50 = listOf(
            "samsung", "samsung tv", "lg", "lg tv", "sony", "sony tv", "panasonic", "toshiba", "sharp", "philips",
            "daikin", "daikin ac", "mitsubishi", "funiki", "funiki ac", "gree", "midea", "coolix", "fujitsu", "hitachi",
            "senko", "igenix", "kdk", "hatari", "dyson", "xiaomi", "mi", "tcl", "hisense", "vizio",
            "roku", "apple", "bose", "yamaha", "denon", "jbl", "edifier", "marantz", "onkyo", "pioneer",
            "led", "rgb", "projector", "epson", "benq", "optoma", "ac", "tv", "fan", "power",
        )
        results += measure("search_catalog_50_seeded", warmup = 2, runs = 10) {
            var acc = 0
            for (q in seeded50) {
                acc += IrdbIndexEngine.searchCatalog(entries, query = q, dedupMirrors = true).totalMatchedCount
            }
            acc
        }
        results += measure("cold_parse_search_brands", warmup = 2, runs = 7) {
            val parsed = IrdbIndexEngine.parseCatalogIndex(ByteArrayInputStream(rawJsonBytes))
            val all = IrdbIndexEngine.buildStatefulAcCatalogEntries() + parsed.entries
            val s1 = IrdbIndexEngine.searchCatalog(all, query = "", dedupMirrors = true).totalMatchedCount
            val s2 = IrdbIndexEngine.searchCatalog(all, query = "samsung", dedupMirrors = true).totalMatchedCount
            val b = IrdbIndexEngine.summarizeBrands(all, dedupMirrors = true).size
            s1 + s2 + b
        }

        // Measure approximate retained heap of parsed catalog + trigram index
        System.gc()
        Thread.sleep(50)
        val usedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024.0 * 1024.0)
        println(String.format(Locale.ROOT, "HEAP_USED_MB|%.2f", usedMb))

        println("PERF_BENCH_START")
        for (r in results) {
            println(
                String.format(
                    Locale.ROOT,
                    "BENCH|%s|%d|%.3f|%.3f|%.3f|%.3f|%.3f",
                    r.name,
                    r.runs,
                    r.medianMs,
                    r.meanMs,
                    r.p95Ms,
                    r.minMs,
                    r.stddevMs,
                )
            )
        }
        println("PERF_BENCH_END")
    }
}
