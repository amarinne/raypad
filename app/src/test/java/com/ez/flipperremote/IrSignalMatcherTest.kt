package com.ez.flipperremote

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.ButtonRole
import com.ez.flipperremote.catalog.ButtonSignalQuery
import com.ez.flipperremote.catalog.IrRawWaveformCodec
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.ParsedCommandGroup
import com.ez.flipperremote.catalog.RawWaveformSignature
import com.ez.flipperremote.catalog.SmartIrConverter
import com.ez.flipperremote.flipper.FlipperCliIrParser
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrEncodeResult
import com.ez.flipperremote.ir.IrSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class IrSignalMatcherTest {
    private fun loadBundledEntries(): List<IrdbRemoteEntry> {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val rawJson = GZIPInputStream(gzFile.inputStream()).bufferedReader().use { it.readText() }
        return IrdbIndexEngine.parseCatalogIndex(rawJson).entries
    }

    @Test
    fun matchesCapturedParsedButtonsAcrossMiRemoteAndFlipperIrdb() {
        val entries = loadBundledEntries()
        // LG TV standard NEC codes (Addr 04, Power 08, Vol+ 02, Vol- 03)
        val captured = listOf(
            IrSignal.Parsed("Btn_1", "NEC", "04 00 00 00", "08 00 00 00"),
            IrSignal.Parsed("Btn_2", "NEC", "04 00 00 00", "02 00 00 00"),
            IrSignal.Parsed("Btn_3", "NEC", "04 00 00 00", "03 00 00 00"),
        )
        val report = IrSignalMatcher.match(captured, entries)
        assertTrue(report.matches.isNotEmpty())
        val top = report.matches.first()
        assertEquals(3, top.exactButtonHits)
        assertTrue(
            "Expected LG in top 10 matches, got ${report.matches.take(10).map { it.entry.brand }}",
            report.matches.take(10).any { it.entry.brand.equals("LG", ignoreCase = true) },
        )
        assertTrue(report.matches.any { it.entry.sourceId == IrdbRemoteEntry.SOURCE_MI_REMOTE })
    }

    @Test
    fun matchesRawJitteredAsianPwmFanAgainstMiRemoteCatalog() {
        val entries = loadBundledEntries()
        // Asian PWM fan capture with +/-90us receiver jitter matching 3M_1_6_1_11407 (bits 110110000010 = 0xD82)
        val jitteredRaw = IrSignal.Raw(
            name = "Btn_1",
            frequency = "38000",
            dutyCycle = "0.330000",
            data = "1190 485 1210 470 460 1210 1200 475 1195 480 455 1220 465 1215 460 1220 450 1230 465 1215 1205 470 460 7950",
        )
        val report = IrSignalMatcher.match(listOf(jitteredRaw), entries, sourceFilter = IrdbRemoteEntry.SOURCE_MI_REMOTE)
        assertTrue("Expected raw PWM fan matches", report.matches.isNotEmpty())
        assertTrue(report.matches.first().rawWaveformHits >= 1)
        assertTrue(report.matches.first().score >= 90)
    }

    @Test
    fun demodulatesRawNecSignalAndDetectsStatefulAcFamilies() {
        // Encode a standard NEC button to raw and verify demodulator recovers exact NEC addr/cmd
        val burst = (IrProtocolEncoder.encode(IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00")) as IrEncodeResult.Success).burst
        val demod = IrSignalMatcher.demodulateRawToParsed(burst.patternUs)
        assertNotNull(demod)
        assertEquals("NEC", demod!!.protocol)
        assertEquals("04000000", demod.addressHex)
        assertEquals("08", demod.commandHex)

        // Encode Daikin AC raw frame and verify Stateful AC matcher identifies Daikin
        val daikinRaw = StatefulAcEncoder.encodeToRawSignal(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = 24), "Cool_24")
        val report = IrSignalMatcher.match(listOf(daikinRaw), emptyList())
        assertTrue(
            "Expected DAIKIN stateful AC match, got ${report.statefulAcMatches}",
            report.statefulAcMatches.any { it.family == AcProtocolFamily.DAIKIN },
        )
    }

    @Test
    fun convertsSmartIrBroadlinkAndEspHomeToFlipperIr() {
        val broadlinkJson = """
            {
              "manufacturer": "Philips",
              "supportedModels": ["26PFL560H"],
              "supportedController": "Broadlink",
              "commandsEncoding": "Base64",
              "commands": {
                "off": "JgAaAB0dOx4cHhweHR4cHhw8HR0dHhweOzsdAA0FAAAAAAAAAAAAAAAAAAA=",
                "on": "JgAcABweHR07HhweHR0dHhw8HR0dHhweHB4dHhwADQUAAAAAAAAAAAAAAAA=",
              }
            }
        """.trimIndent()
        val irText = SmartIrConverter.convertJsonToFlipperIr(broadlinkJson, "Philips").getOrThrow()
        val parsed = IrFileCodec.parse(irText)
        assertEquals(2, parsed.size)
        assertEquals("off", parsed[0].name)

        val espJson = """
            {
              "manufacturer": "ZTE",
              "supportedModels": ["B860H"],
              "supportedController": "ESPHome",
              "commandsEncoding": "Raw",
              "commands": {
                "off": "[8991, -4546, 553, -578, 553, -1709, 553, -578, 552, -579, 553, -1709, 553, -1709]"
              }
            }
        """.trimIndent()
        val espIr = SmartIrConverter.convertJsonToFlipperIr(espJson, "ZTE").getOrThrow()
        assertEquals(1, IrFileCodec.parse(espIr).size)
    }

    /** SmartIR hub recordings must decode to the durations that the same hub format sends. */
    @Test
    fun smartIrBroadlinkTimingsMatchTheProtocolAndTheHubEncoder() {
        val pulses = intArrayOf(3500, 1740, 435, 435, 435, 1300, 435, 435, 435, 435, 435, 10000)
        val packet = com.ez.flipperremote.ir.external.BroadLinkProtocol.encodeIrData(pulses)
        val decoded = SmartIrConverter.decodeBroadlinkBase64(java.util.Base64.getEncoder().encodeToString(packet))!!
        for (i in pulses.indices) {
            assertEquals("Pulse $i must survive a hub round trip", pulses[i].toDouble(), decoded[i].toDouble(), 16.0)
        }

        val philips = """{"supportedController":"Broadlink","commandsEncoding":"Base64","commands":{"off":"JgAaAB0dOx4cHhweHR4cHhw8HR0dHhweOzsdAA0FAAAAAAAAAAAAAAAAAAA="}}"""
        val raw = IrFileCodec.parse(SmartIrConverter.convertJsonToFlipperIr(philips).getOrThrow()).single() as IrSignal.Raw
        // 0x1D ticks is one RC5 half bit, nominally 889 us.
        assertEquals(883, raw.data.split(' ').first().toInt())
    }

    @Test
    fun repairsRecordingsConvertedWithTheOldTickAndLeavesOthersAlone() {
        val ticks = listOf(116, 55, 14, 14, 14, 43, 14, 14, 14, 14, 14, 328)
        fun file(header: String, tickUs: Double) = "Filetype: IR signals file\nVersion: 1\n# $header\n#\nname: off\ntype: raw\n" +
            "frequency: 38000\nduty_cycle: 0.330000\ndata: ${ticks.joinToString(" ") { Math.round(it * tickUs).toString() }}\n"
        val old = file("Converted from SmartIR (Panasonic CS (#1020))", 269.0 / 8.192)
        val fixed = file("Converted from SmartIR: (Panasonic CS (#1020))", 8192.0 / 269.0)
        assertEquals(fixed, SmartIrConverter.repairLegacyTiming(old))
        assertEquals("Repair must run once", fixed, SmartIrConverter.repairLegacyTiming(fixed))

        val espHome = old.replace(Regex("data: .*"), "data: 8991 4546 553 578 553 1709 553 578 552 579 553 1709")
        assertEquals("ESPHome recordings hold real microseconds", espHome, SmartIrConverter.repairLegacyTiming(espHome))
        val userFile = old.replace("# Converted from SmartIR (", "# Living room (")
        assertEquals(userFile, SmartIrConverter.repairLegacyTiming(userFile))
        val lateHeader = "# " + "x".repeat(600) + "\n" + old
        assertEquals("Header beyond scan window must be ignored", lateHeader, SmartIrConverter.repairLegacyTiming(lateHeader))

        val cached = java.io.File.createTempFile("smartir", ".ir").apply { writeText(old); deleteOnExit() }
        assertEquals(fixed, com.ez.flipperremote.catalog.IrdbRepository.readCachedIr(cached))
        assertEquals("The cache must be stored back corrected", fixed, cached.readText())

        val tmpLib = java.nio.file.Files.createTempDirectory("smartir-lib-").toFile()
        try {
            val irFolder = com.ez.flipperremote.model.ItemKind.IR.folder
            val irDir = java.io.File(tmpLib, "library/$irFolder").apply { mkdirs() }
            val reloadFile = java.io.File(irDir, "LegacyReload.ir").apply { writeText(old) }
            val repo = com.ez.flipperremote.storage.LibraryRepository.createForDirectory(tmpLib)
            kotlinx.coroutines.runBlocking {
                repo.reload()
                val loaded = repo.items.value.single { it.fileName == "LegacyReload.ir" }
                assertEquals("reload() must repair saved SmartIR files on disk", fixed, reloadFile.readText())
                assertEquals(fixed, repo.readContent(loaded))

                // Cold widget readContent() before reload() must also repair and persist once on disk.
                val coldFile = java.io.File(irDir, "LegacyCold.ir").apply { writeText(old) }
                val coldItem = loaded.copy(
                    id = "$irFolder/LegacyCold.ir",
                    title = "LegacyCold",
                    fileName = "LegacyCold.ir",
                    absolutePath = coldFile.absolutePath,
                )
                assertEquals(fixed, repo.readContent(coldItem))
                assertEquals("readContent() must persist repaired SmartIR file on disk", fixed, coldFile.readText())
            }
        } finally {
            tmpLib.deleteRecursively()
        }
    }

    @Test
    fun parsesFlipperUsbCliIrRxOutputFormats() {
        val parser = FlipperCliIrParser()
        val s1 = parser.feedLine("NECext, A:0x0400, C:0x08") as IrSignal.Parsed
        assertEquals("NECext", s1.protocol)
        assertEquals("00 04 00 00", s1.address)
        assertEquals("08 00 00 00", s1.command)

        assertEquals(null, parser.feedLine("NEC, A:0x04, C:0x08, R"))

        val s2 = parser.feedLine("RAW, F:38000, DC:33%, 9000 4500 560 560 560 1690 560 560 560 560 560 1690") as IrSignal.Raw
        assertEquals("38000", s2.frequency)

        assertEquals(null, parser.feedLine("Protocol: Samsung32"))
        assertEquals(null, parser.feedLine("Address: 07 00 00 00"))
        val s3 = parser.feedLine("Command: 02 00 00 00") as IrSignal.Parsed
        assertEquals("Samsung32", s3.protocol)
        assertEquals("07 00 00 00", s3.address)
        assertEquals("02 00 00 00", s3.command)
    }

    @Test
    fun buttonSignalPivotFindsIgenixAndEasyHomeOfflineWithRoleFilterAndDedup() {
        val entries = loadBundledEntries()

        // Verify Schema v3 button mappings loaded on bundled Igenix DF0035TBL
        val igenix = entries.firstOrNull { it.brand == "Igenix" && it.model.contains("DF0035TBL") }
        assertNotNull("Expected Igenix DF0035TBL in bundled catalog", igenix)
        assertTrue(
            "Expected Schema v3 rawSignatureButtons populated",
            igenix!!.rawSignatureButtons.values.any { "On_speed" in it },
        )

        // Exact raw signal for WIND DIRECTION (0xD82) from 3M 1 6 1 11407
        val d82 = IrSignal.Raw(
            name = "WIND DIRECTION",
            frequency = "38020",
            dutyCycle = "0.330000",
            data = "1255 431 1255 431 412 1274 1255 431 1255 431 412 1275 413 1274 412 1274 412 1274 413 1274 1255 431 412 8022",
        )
        val d81 = IrSignal.Raw(
            name = "AIR PURIFYING",
            frequency = "38020",
            dutyCycle = "0.330000",
            data = "1274 412 1274 412 431 1255 1274 412 1274 412 431 1256 431 1256 432 1255 432 1255 432 1255 432 1255 1274 7161",
        )
        val source3m = entries.first { it.brand == "3M" && it.model.contains("11407") }

        val onSpeedReport = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(ButtonSignalQuery(d82, "WIND DIRECTION", expectedRole = ButtonRole.ON_SPEED)),
            entries = entries,
            categoryFilter = "Fans",
            roleFilter = ButtonRole.ON_SPEED,
            excludeUniqueKey = source3m.uniqueKey,
            sourceSiblingSignals = listOf(d82, d81),
        )

        assertTrue("Category counts should include Fans", onSpeedReport.categoryCounts.any { it.first == "Fans" && it.second >= 50 })
        assertTrue("Role counts should include ON_SPEED", onSpeedReport.roleCounts.any { it.first == ButtonRole.ON_SPEED })
        assertTrue("Source 3M preset must be excluded", onSpeedReport.matches.none { it.entry.uniqueKey == source3m.uniqueKey })

        val brands = onSpeedReport.matches.map { "${it.entry.brand} ${it.entry.model}" }
        assertTrue("Expected Igenix DF0035TBL in ON_SPEED matches, got $brands", brands.any { it.contains("Igenix") && it.contains("DF0035TBL") })
        assertTrue("Expected EasyHome PFR40RT in ON_SPEED matches, got $brands", brands.any { it.contains("EasyHome") && it.contains("PFR40RT") })

        // Mi Remote + Flipper-IRDB mirrors of Igenix DF0035TBL should collapse into 1 deduplicated row
        val igenixRows = onSpeedReport.matches.filter { it.entry.brand == "Igenix" && it.entry.model.contains("DF0035TBL") }
        assertEquals(1, igenixRows.size)
        assertEquals("On_speed", igenixRows.first().primaryMapping?.displayButtonName)

        // Stacking a 2nd working button (D81) + findMatchingSignalNames highlights exact buttons
        val stacked = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(ButtonSignalQuery(d82, "WIND DIRECTION"), ButtonSignalQuery(d81, "AIR PURIFYING")),
            entries = entries,
            categoryFilter = "Fans",
            roleFilter = ButtonRole.ON_SPEED,
            excludeUniqueKey = source3m.uniqueKey,
        )
        assertTrue("Stacked D82+D81 should still include Igenix DF0035TBL", stacked.matches.any { it.entry.brand == "Igenix" })

        val matchedNames = IrSignalMatcher.findMatchingSignalNames(
            querySignals = listOf(d82),
            candidateSignals = listOf(d81.copy(name = "Off"), d82.copy(name = "On_speed")),
        )
        assertEquals(listOf("On_speed"), matchedNames["WIND DIRECTION"])
    }

    @Test
    fun necAndNecextMatch1ByteAndInverted2ByteCommandsAndBothNecextCompatibility() {
        assertTrue(IrSignalMatcher.isNecCompatible("NECEXT:04000000", "NECEXT:04FB0000"))
        assertTrue(IrSignalMatcher.isNecCompatible("NECEXT:04FB0000", "NECEXT:04000000"))
        assertFalse(IrSignalMatcher.isNecCompatible("NECEXT:04120000", "NECEXT:04340000"))

        val extInvertedEntry = IrdbRemoteEntry(
            path = "TVs/LG/ExtInv.ir",
            category = "TVs",
            brand = "LG",
            model = "ExtInv",
            buttons = listOf("Power"),
            fingerprints = listOf("NECEXT:04FB0000"),
            commandGroups = listOf(ParsedCommandGroup("NECEXT:04FB0000", "08F7@0", listOf("Power"))),
        )
        val extNonInvertedEntry = IrdbRemoteEntry(
            path = "TVs/LG/ExtNonInv.ir",
            category = "TVs",
            brand = "LG",
            model = "ExtNonInv",
            buttons = listOf("Power"),
            fingerprints = listOf("NECEXT:04FB0000"),
            commandGroups = listOf(ParsedCommandGroup("NECEXT:04FB0000", "0812@0", listOf("Power"))),
        )
        val extSamePa1ByteEntry = IrdbRemoteEntry(
            path = "TVs/Other/Ext1B.ir",
            category = "TVs",
            brand = "Other",
            model = "Ext1B",
            buttons = listOf("Power"),
            fingerprints = listOf("NECEXT:04120000"),
            commandGroups = listOf(ParsedCommandGroup("NECEXT:04120000", "08@0", listOf("Power"))),
        )

        // 1-byte NEC query matches inverted 2-byte NECEXT (08F7) and NOT non-inverted (0812)
        val nec1Byte = IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00")
        val report1 = IrSignalMatcher.match(listOf(nec1Byte), listOf(extInvertedEntry, extNonInvertedEntry))
        assertEquals(1, report1.matches.first { it.entry.model == "ExtInv" }.exactButtonHits)
        assertEquals(0, report1.matches.first { it.entry.model == "ExtNonInv" }.exactButtonHits)

        // 2-byte inverted NECEXT query matches 1-byte NECEXT on the same PA
        val necExt2Byte = IrSignal.Parsed("Power", "NECext", "04 12 00 00", "08 F7 00 00")
        val report2 = IrSignalMatcher.match(listOf(necExt2Byte), listOf(extSamePa1ByteEntry))
        assertEquals(1, report2.matches.single().exactButtonHits)

        // NECEXT 1-byte address query matches NECEXT inverted 2-byte address + inverted 2-byte cmd
        val necExt1ByteAddr = IrSignal.Parsed("Power", "NECext", "04 00 00 00", "08 00 00 00")
        val pivot = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(ButtonSignalQuery(necExt1ByteAddr, "Power")),
            entries = listOf(extInvertedEntry, extNonInvertedEntry),
        )
        assertEquals(listOf("ExtInv"), pivot.matches.map { it.entry.model })

        // limit <= 0 guard
        val emptyPivot = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(ButtonSignalQuery(necExt1ByteAddr, "Power")),
            entries = listOf(extInvertedEntry),
            limit = 0,
        )
        assertTrue(emptyPivot.matches.isEmpty())

        // findMatchingSignalNames exact semantics
        val matched = IrSignalMatcher.findMatchingSignalNames(
            querySignals = listOf(necExt1ByteAddr),
            candidateSignals = listOf(
                IrSignal.Parsed("InvMatch", "NECext", "04 FB 00 00", "08 F7 00 00"),
                IrSignal.Parsed("NonInvNoMatch", "NECext", "04 FB 00 00", "08 12 00 00"),
            ),
        )
        assertEquals(listOf("InvMatch"), matched["Power"])

        // collectByteCommandHits recognizes inverted 4-char NECEXT and ignores non-inverted
        val targetMask = LongArray(4)
        targetMask[0x08 ushr 6] = 1L shl (0x08 and 63)
        val hitInv = LongArray(4)
        extInvertedEntry.commandGroups.single().collectByteCommandHits(targetMask, hitInv)
        assertTrue((hitInv[0] and (1L shl 0x08)) != 0L)

        val hitNonInv = LongArray(4)
        extNonInvertedEntry.commandGroups.single().collectByteCommandHits(targetMask, hitNonInv)
        assertEquals(0L, hitNonInv[0])
    }

    @Test
    fun pivotDedupPreservesAllAlternateSourcesInThreeWayMerge() {
        val baseGroup = listOf(ParsedCommandGroup("NEC:04000000", "08@0", listOf("Power")))
        val eSmart = IrdbRemoteEntry(
            path = "TVs/LG/Model1.json",
            category = "TVs",
            brand = "LG",
            model = "Model1",
            buttons = listOf("Power"),
            fingerprints = listOf("NEC:04000000"),
            sourceId = IrdbRemoteEntry.SOURCE_SMART_IR,
            sourceName = "SmartIR",
            commandGroups = baseGroup,
        )
        val eIrdb = eSmart.copy(
            path = "TVs/LG/Model1.ir",
            sourceId = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
            sourceName = "Flipper-IRDB",
        )
        val eMi = eSmart.copy(
            path = "database/categories/TVs/LG/LG_Model1.ir",
            sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE,
            sourceName = "Mi Remote",
        )
        val q = ButtonSignalQuery(IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00"), "Power")
        // Order: SmartIR + Flipper-IRDB merge first, then higher-scoring Mi Remote replaces winner
        val report = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(q),
            entries = listOf(eSmart, eIrdb, eMi),
        )
        assertEquals(1, report.matches.size)
        val winner = report.matches.single()
        assertEquals("Mi Remote", winner.entry.sourceName)
        assertEquals(setOf("Flipper-IRDB", "SmartIR"), winner.alternateSources.toSet())
    }

    @Test
    fun sircSingleFrameDemodulationRawSignatureSymmetryOddMarkAndZeroDurationGuard() {
        fun buildSirc(nBits: Int, cmd: Int, addr: Int, trailingGap: Int? = null): IntArray {
            val bits = (cmd and 0x7F) or ((addr and ((1 shl (nBits - 7)) - 1)) shl 7)
            val list = ArrayList<Int>(2 + nBits * 2)
            list.add(2400)
            list.add(600)
            for (b in 0 until nBits) {
                list.add(if (((bits ushr b) and 1) == 1) 1200 else 600)
                if (b < nBits - 1) list.add(600)
            }
            if (trailingGap != null) list.add(trailingGap)
            return list.toIntArray()
        }

        // Single-frame 12-bit SIRC (25 timings, odd length)
        val sirc12Single = buildSirc(12, cmd = 0x15, addr = 0x01)
        assertEquals(25, sirc12Single.size)
        val demod12 = IrRawWaveformCodec.demodulateRawToParsed(sirc12Single)
        assertNotNull(demod12)
        assertEquals("SIRC", demod12!!.protocol)
        assertEquals("01000000", demod12.addressHex)
        assertEquals("15", demod12.commandHex)

        // Odd-length single frame raw signature preserves final bit (12 bits == even-length frame with gap)
        val sigSingle = IrRawWaveformCodec.computeRawSignature(sirc12Single)
        val sigWithGap = IrRawWaveformCodec.computeRawSignature(buildSirc(12, cmd = 0x15, addr = 0x01, trailingGap = 25000))
        assertNotNull(sigSingle)
        assertNotNull(sigWithGap)
        assertEquals(12, sigSingle!!.bitCount)
        assertEquals(sigWithGap!!.toCompactString(), sigSingle.toCompactString())

        // Corrupt inter-bit space rejected
        val corruptSirc = sirc12Single.copyOf()
        corruptSirc[5] = 1800
        assertNull(IrRawWaveformCodec.demodulateRawToParsed(corruptSirc))

        // compareRawSignatures symmetry
        val sigNoHdrSpace = RawWaveformSignature('S', 40, 90, 0, 6, 17, "AABBCCDDEE")
        val sigWithHdrSpace = RawWaveformSignature('S', 40, 90, 45, 6, 17, "AABBCCDDEE")
        assertEquals(
            IrRawWaveformCodec.compareRawSignatures(sigNoHdrSpace, sigWithHdrSpace),
            IrRawWaveformCodec.compareRawSignatures(sigWithHdrSpace, sigNoHdrSpace),
        )
        assertEquals(0, IrRawWaveformCodec.compareRawSignatures(sigNoHdrSpace, sigWithHdrSpace))

        val sig40 = RawWaveformSignature('S', 40, 90, 45, 6, 17, "0000000000")
        val sig39 = RawWaveformSignature('S', 39, 90, 45, 6, 17, "FFFFFFFFFF")
        assertEquals(
            IrRawWaveformCodec.compareRawSignatures(sig40, sig39),
            IrRawWaveformCodec.compareRawSignatures(sig39, sig40),
        )
        assertEquals(0, IrRawWaveformCodec.compareRawSignatures(sig40, sig39))

        // Zero duration guard (must reject instead of silently dropping and inverting polarity)
        assertEquals(0, IrRawWaveformCodec.parseTimings("9000 4500 560 0 560 1690").size)
        assertNull(SmartIrConverter.parseEspHomeRaw("[9000, -4500, 560, 0, 560, -1690, 560, -560, 560, -560, 560, -560, 560]"))
    }

    @Test
    fun smartIrHandlesWrappedBase64AndJsonArrayEspHomeRaw() {
        val wrappedBroadlink = """
            {
              "manufacturer": "Philips",
              "supportedModels": ["26PFL560H"],
              "supportedController": "Broadlink",
              "commandsEncoding": "Base64",
              "commands": {
                "off": "JgAaAB0dOx4cHhwe\nHR4cHhw8HR0dHhwe\r\nOzsdAA0FAAAAAAAAAAAAAAAAAAA="
              }
            }
        """.trimIndent()
        val blIr = SmartIrConverter.convertJsonToFlipperIr(wrappedBroadlink, "Philips").getOrThrow()
        assertEquals(1, IrFileCodec.parse(blIr).size)

        val espArrayJson = """
            {
              "manufacturer": "ZTE",
              "supportedModels": ["B860H"],
              "supportedController": "ESPHome",
              "commandsEncoding": "Raw",
              "commands": {
                "off": [8991, -4546, 553, -578, 553, -1709, 553, -578, 552, -579, 553, -1709, 553, -1709],
                "cool": {
                  "24": [8991, -4546, 553, -578, 553, -1709, 553, -578, 552, -579, 553, -1709, 553, -578]
                }
              }
            }
        """.trimIndent()
        val espIr = SmartIrConverter.convertJsonToFlipperIr(espArrayJson, "ZTE").getOrThrow()
        val parsedEsp = IrFileCodec.parse(espIr)
        assertEquals(2, parsedEsp.size)
        assertEquals(setOf("off", "cool_24"), parsedEsp.map { it.name }.toSet())
    }
}
