package com.ez.flipperremote

import androidx.lifecycle.ViewModel
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.ParsedCommandGroup
import com.ez.flipperremote.flipper.OfficialFlipperBridge
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.HceProbe
import com.ez.flipperremote.nfc.NxpNciConfigPatcher
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.nfc.Type4NdefApduProcessor
import com.ez.flipperremote.storage.LibraryRepository
import com.ez.flipperremote.ui.AcTransmitSerializer
import com.ez.flipperremote.ui.MainViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HillclimbBugRegressionTest {

    @Test
    fun b1LibraryRepositorySerializesConcurrentMetaAndFileWrites() = runBlocking {
        val tmp = Files.createTempDirectory("lib-repo-b1-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val sampleIr = """
                Filetype: IR signals file
                Version: 1
                #
                name: Power
                type: parsed
                protocol: NEC
                address: 04 00 00 00
                command: 08 00 00 00
            """.trimIndent()

            val saved = (1..12).map { i ->
                async(Dispatchers.IO) {
                    repo.saveFile(
                        kind = ItemKind.IR,
                        rawName = "Remote_$i",
                        content = sampleIr,
                        pin = (i % 2 == 0),
                        room = if (i % 3 == 0) "Bedroom" else "Living Room",
                    )
                }
            }.awaitAll()

            assertEquals(12, saved.map { it.id }.toSet().size)

            saved.mapIndexed { idx, item ->
                async(Dispatchers.IO) {
                    repo.setDisplayName(item.id, "Named_${idx + 1}")
                    repo.setLastAcState(item.id, PersistedAcState(power = true, tempC = 20 + idx))
                }
            }.awaitAll()

            repo.reload()
            val items = repo.items.value
            assertEquals(12, items.size)
            assertTrue(items.all { it.title.startsWith("Named_") })
            assertTrue(items.all { it.lastAcState?.power == true })
            val strayTmp = tmp.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
            assertTrue("Expected no leftover .tmp files, found $strayTmp", strayTmp.isEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun b2AndB3ViewModelExtendsAndroidxViewModelAndGuardsLaunchIntent() {
        assertTrue(ViewModel::class.java.isAssignableFrom(MainViewModel::class.java))
        assertTrue(MainActivity.shouldHandleLaunchIntent(hasSavedInstanceState = false))
        assertFalse(MainActivity.shouldHandleLaunchIntent(hasSavedInstanceState = true))
    }

    @Test
    fun b4AcTransmitSerializerPreservesStrictFifoTransmitAndPersistOrder() = runBlocking {
        val transmittedTemps = CopyOnWriteArrayList<Int>()
        val persistedTemps = CopyOnWriteArrayList<Int>()
        val firstStarted = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val txIndex = AtomicInteger(0)

        val serializer = AcTransmitSerializer(
            scope = this,
            transmit = { _, _ ->
                val idx = txIndex.incrementAndGet()
                if (idx == 1) {
                    firstStarted.complete(Unit)
                    allowFirstFinish.await()
                } else {
                    delay(5L)
                }
                Result.success(Unit)
            },
            persist = { _, state ->
                transmittedTemps.add(state.tempC)
                persistedTemps.add(state.tempC)
                if (persistedTemps.size == 2) done.complete(Unit)
            },
            onSuccess = { _, _, _, _ -> },
            onFailure = {},
        )
        try {
            val s24 = AcState(power = true, tempC = 24)
            val s25 = AcState(power = true, tempC = 25)
            val s26 = AcState(power = true, tempC = 26)
            val s27 = AcState(power = true, tempC = 27)

            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, s24, s25)
            firstStarted.await()
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, s25, s26)
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, s26, s27)
            allowFirstFinish.complete(Unit)

            done.await()
            assertEquals(listOf(25, 27), transmittedTemps.toList())
            assertEquals(listOf(25, 27), persistedTemps.toList())
        } finally {
            serializer.close()
        }
    }

    @Test
    fun b5AndP27PhoneIrRepeatRemainingDelayAndAtomicToggle() {
        assertEquals(68L, PhoneIrTransmitter.computeRepeatRemainingDelayMs(108L, 40L))
        assertEquals(0L, PhoneIrTransmitter.computeRepeatRemainingDelayMs(108L, 120L))
        assertEquals(0L, PhoneIrTransmitter.computeRepeatRemainingDelayMs(40L, 40L))

        val state = AtomicBoolean(false)
        val trueCount = AtomicInteger(0)
        val falseCount = AtomicInteger(0)
        val threads = 8
        val perThread = 500
        val latch = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                repeat(perThread) {
                    if (PhoneIrTransmitter.nextToggle(state)) trueCount.incrementAndGet()
                    else falseCount.incrementAndGet()
                }
                latch.countDown()
            }.start()
        }
        latch.await()
        assertEquals(threads * perThread / 2, trueCount.get())
        assertEquals(threads * perThread / 2, falseCount.get())
    }

    @Test
    fun b7OfficialFlipperBridgePreservesRelativeFolderContextOnCollisions() {
        val tv = OfficialFlipperBridge.buildImportRawName("TV/Samsung.ir", ItemKind.IR)
        val bedroom = OfficialFlipperBridge.buildImportRawName("Bedroom/Samsung.ir", ItemKind.IR)
        assertNotEquals(tv, bedroom)
        assertTrue(tv.contains("TV") && tv.contains("Samsung"))
        assertTrue(bedroom.contains("Bedroom") && bedroom.contains("Samsung"))
        assertEquals("Living_TV", OfficialFlipperBridge.buildImportRawName("/ext/infrared/Living_TV.ir", ItemKind.IR))
    }

    @Test
    fun p29ExactMirrorKeyDistinguishesSwappedButtonCommandMappings() {
        val groupA = ParsedCommandGroup(
            protocolAddress = "NEC:04000000",
            commands = setOf("01", "02"),
            commandButtons = mapOf("01" to listOf("Power"), "02" to listOf("Mute")),
        )
        val groupB = ParsedCommandGroup(
            protocolAddress = "NEC:04000000",
            commands = setOf("01", "02"),
            commandButtons = mapOf("01" to listOf("Mute"), "02" to listOf("Power")),
        )
        val groupSameReordered = ParsedCommandGroup(
            protocolAddress = "NEC:04000000",
            commands = setOf("02", "01"),
            commandButtons = mapOf("02" to listOf("Mute"), "01" to listOf("Power")),
        )

        val remoteA = IrdbRemoteEntry(
            path = "TVs/Demo/A.ir",
            category = "TVs",
            brand = "Demo",
            model = "A",
            buttons = listOf("Power", "Mute"),
            fingerprints = listOf("NEC:04000000"),
            commandGroups = listOf(groupA),
        )
        val remoteB = remoteA.copy(path = "TVs/Demo/B.ir", model = "B", commandGroups = listOf(groupB))
        val remoteSame = remoteA.copy(
            path = "TVs/Demo/A_copy.ir",
            model = "A Copy",
            buttons = listOf("Mute", "Power"),
            commandGroups = listOf(groupSameReordered),
        )

        val keyA = IrdbIndexEngine.exactMirrorKey(remoteA)
        val keyB = IrdbIndexEngine.exactMirrorKey(remoteB)
        val keySame = IrdbIndexEngine.exactMirrorKey(remoteSame)
        assertNotNull(keyA)
        assertNotNull(keyB)
        assertNotEquals("Swapped button mappings must NEVER share exactMirrorKey", keyA, keyB)
        assertEquals("Identical mappings in different order must share exactMirrorKey", keyA, keySame)

        val res = IrdbIndexEngine.searchCatalog(listOf(remoteA, remoteB, remoteSame), dedupMirrors = true)
        assertEquals(2, res.totalMatchedCount)
    }

    @Test
    fun p210StrictNecVsNecextCompatibilityRejectsArbitrarySecondByte() {
        assertTrue(IrSignalMatcher.isNecCompatible("NEC:04000000", "NECEXT:04000000"))
        assertTrue(IrSignalMatcher.isNecCompatible("NEC:04000000", "NECEXT:04FB0000"))
        assertFalse(IrSignalMatcher.isNecCompatible("NEC:04000000", "NECEXT:04120000"))
        assertTrue(IrSignalMatcher.isNecCompatible("NECEXT:04FB0000", "NEC:04000000"))
        assertFalse(IrSignalMatcher.isNecCompatible("NECEXT:04120000", "NEC:04000000"))
        assertFalse(IrSignalMatcher.isNecCompatible("NECEXT:04120000", "NECEXT:04340000"))

        val badExtEntry = IrdbRemoteEntry(
            path = "TVs/Other/BadExt.ir",
            category = "TVs",
            brand = "Other",
            model = "BadExt",
            buttons = listOf("Power"),
            fingerprints = listOf("NECEXT:04120000"),
            commandGroups = listOf(ParsedCommandGroup("NECEXT:04120000", setOf("08"))),
        )
        val goodInvEntry = IrdbRemoteEntry(
            path = "TVs/LG/GoodInv.ir",
            category = "TVs",
            brand = "LG",
            model = "GoodInv",
            buttons = listOf("Power"),
            fingerprints = listOf("NECEXT:04FB0000"),
            commandGroups = listOf(ParsedCommandGroup("NECEXT:04FB0000", setOf("08"))),
        )
        val cap = listOf(IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00"))
        val report = IrSignalMatcher.match(cap, listOf(badExtEntry, goodInvEntry))
        assertEquals(listOf("GoodInv"), report.matches.map { it.entry.model })
    }

    @Test
    fun p211IncompleteOperatorTokensAreIgnoredWhileTyping() {
        for (op in listOf("proto:", "addr:", "key:", "src:", "cached:", "nec:")) {
            val parsed = IrdbIndexEngine.parseCatalogQuery(op)
            assertTrue("Expected empty freeTokens for '$op', got ${parsed.freeTokens}", parsed.freeTokens.isEmpty())
            assertNull("Expected no warning for incomplete '$op'", parsed.warning)
        }
        val partial = IrdbIndexEngine.parseCatalogQuery("samsung proto:")
        assertEquals(listOf("samsung"), partial.freeTokens)
        assertNull(partial.warning)
    }

    @Test
    fun p212NxpNciConfigPatcherRejectsPayloadOver255Bytes() {
        val hugeVal = (1..250).joinToString(", ") { "AA" }
        val bigConf = """
            NXP_CORE_CONF={ 20, 02, FC, 01,
                    99, FA, $hugeVal
                    }
        """.trimIndent()
        val result = NxpNciConfigPatcher.patchNxpConf(
            originalText = bigConf,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0x04, 0x11, 0x22, 0x33),
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
            ),
        )
        assertTrue("Expected failure on >255 byte NCI payload", result.isFailure)
    }

    @Test
    fun p213FlipperNfcCardParserPreservesPageAlignmentAcrossUnreadBytes() {
        val content = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: NTAG/Ultralight
            UID: 04 A1 B2 C3 D4 E5 80
            ATQA: 00 44
            SAK: 00
            Page 4: ?? ?? ?? ??
            Page 5: 03 0C D1 01
            Page 6: 07 54 02 65
            Page 7: 6E 48 65 6C
            Page 8: 6C 6F FE 00
        """.trimIndent()

        val card = FlipperNfcCardParser.parse("nfc/partial.nfc", "Partial", content)
        assertNotNull(card)
        assertTrue(card!!.hasEmbeddedNdef)
        assertEquals("D101075402656E48656C6C6F", card.ndefHex)
    }

    @Test
    fun p214HceProbeRoundTripsLongNdefTextRecord() {
        val uid = byteArrayOf(0x04, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val longText = "FlipperRemote-LongNdefPayload-".repeat(12)
        assertTrue(longText.length > 260)
        val proc = Type4NdefApduProcessor(uid, Type4NdefApduProcessor.buildTextNdefMessage(longText))
        val probe = HceProbe.run(proc::processCommandApdu)
        assertNotNull(probe)
        assertEquals("04 AA BB CC", probe!!.cardUidHex)
        assertEquals(longText, probe.ndefText)
    }

    @Test
    fun p215RootNfcDefaultRestoreTargetsIncludeBothSn220Configs() {
        assertTrue("/vendor/etc/libnfc-SN220_38_4MHZ.conf" in RootNfcUidController.DEFAULT_RESTORE_TARGETS)
        assertTrue("/vendor/etc/libnfc-SN220_19_2MHZ.conf" in RootNfcUidController.DEFAULT_RESTORE_TARGETS)
    }

    @Test
    fun stage4RepeatPullDedupSkipsIdenticalContentAndPreservesDistinctFiles() = runBlocking {
        val tmp = java.nio.file.Files.createTempDirectory("hc-pull-dedup-").toFile()
        try {
            val repo = com.ez.flipperremote.storage.LibraryRepository.createForDirectory(tmp)
            val tvContent = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n"
            val bedContent = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 07 00 00 00\ncommand: 02 00 00 00\n"
            assertTrue(repo.saveFileIfContentDistinct(com.ez.flipperremote.model.ItemKind.IR, "TV_Samsung", tvContent))
            assertTrue(repo.saveFileIfContentDistinct(com.ez.flipperremote.model.ItemKind.IR, "Bedroom_Samsung", bedContent))
            // Repeating pull with same content (even under a different path/basename) must NOT duplicate
            assertFalse(repo.saveFileIfContentDistinct(com.ez.flipperremote.model.ItemKind.IR, "TV_Samsung", tvContent))
            assertFalse(repo.saveFileIfContentDistinct(com.ez.flipperremote.model.ItemKind.IR, "Samsung", tvContent))
            // Different content under colliding name creates a unique file without overwriting user edits
            val editedContent = tvContent + "# user edit\n"
            assertTrue(repo.saveFileIfContentDistinct(com.ez.flipperremote.model.ItemKind.IR, "TV_Samsung", editedContent))
            repo.reload()
            assertEquals(3, repo.items.value.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun stage4MirrorDigestDistinguishesSwappedVolPlusAndVolMinus() {
        val g1 = ParsedCommandGroup(
            protocolAddress = "NEC:04000000",
            commands = setOf("02", "03"),
            commandButtons = mapOf("02" to listOf("Vol+"), "03" to listOf("Vol-")),
        )
        val g2 = ParsedCommandGroup(
            protocolAddress = "NEC:04000000",
            commands = setOf("02", "03"),
            commandButtons = mapOf("02" to listOf("Vol-"), "03" to listOf("Vol+")),
        )
        val a = IrdbRemoteEntry("TVs/Demo/V1.ir", "TVs", "Demo", "V1", listOf("Vol+", "Vol-"), listOf("NEC:04000000"), commandGroups = listOf(g1))
        val b = a.copy(path = "TVs/Demo/V2.ir", model = "V2", commandGroups = listOf(g2))
        assertNotEquals("Swapped Vol+/Vol- must NOT collapse as exact mirrors", IrdbIndexEngine.exactMirrorKey(a), IrdbIndexEngine.exactMirrorKey(b))
    }

    @Test
    fun stage4AcTransmitSerializerSurvivesPersistError() = runBlocking {
        val sent = mutableListOf<Int>()
        val firstFailed = CompletableDeferred<Unit>()
        val secondPersisted = CompletableDeferred<Unit>()
        var failPersist = true
        val serializer = com.ez.flipperremote.ui.AcTransmitSerializer(
            scope = this,
            transmit = { _, _ -> Result.success(Unit) },
            persist = { _, st ->
                if (failPersist) {
                    failPersist = false
                    firstFailed.complete(Unit)
                    throw IllegalStateException("disk busy")
                }
                sent.add(st.tempC)
                secondPersisted.complete(Unit)
            },
            onSuccess = { _, _, _, _ -> },
            onFailure = {},
        )
        try {
            serializer.enqueue("ac/1.ir", com.ez.flipperremote.ac.AcProtocolFamily.DAIKIN, null, com.ez.flipperremote.ac.AcState(tempC = 24))
            firstFailed.await()
            serializer.enqueue("ac/1.ir", com.ez.flipperremote.ac.AcProtocolFamily.DAIKIN, null, com.ez.flipperremote.ac.AcState(tempC = 25))
            secondPersisted.await()
            assertEquals("Worker must keep processing after persist failure", listOf(25), sent)
        } finally {
            serializer.close()
        }
    }

    @Test
    fun astraP1WidgetActionsStayNonExportedInManifest() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "WidgetActionReceiver must be registered with android:exported=\"false\"",
            manifest.contains("android:name=\".widget.WidgetActionReceiver\"") &&
                manifest.substringAfter("android:name=\".widget.WidgetActionReceiver\"")
                    .substringBefore("/>")
                    .contains("android:exported=\"false\""),
        )
        assertFalse(
            "Exported AppWidgetProviders must not declare ACTION_WIDGET_BLAST in manifest",
            manifest.contains("ACTION_WIDGET_BLAST"),
        )
        assertFalse(
            "Exported AppWidgetProviders must not declare ACTION_PAD_BUTTON in manifest",
            manifest.contains("ACTION_PAD_BUTTON"),
        )
    }

    @Test
    fun astraP1SaveFileIfContentDistinctPreservesCategoryAndNeverOverwrites() = runBlocking {
        val tmp = Files.createTempDirectory("astra-mi-import-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val acA = "Filetype: IR signals file\nVersion: 1\n# FlipperRemote-AC-Family: DAIKIN\nname: Power_On\ntype: parsed\nprotocol: NEC\naddress: 01 00 00 00\ncommand: 02 00 00 00\n"
            val acB = "Filetype: IR signals file\nVersion: 1\n# FlipperRemote-AC-Family: GREE\nname: Power_On\ntype: parsed\nprotocol: NEC\naddress: 02 00 00 00\ncommand: 03 00 00 00\n"
            assertTrue(
                repo.saveFileIfContentDistinct(
                    kind = ItemKind.IR,
                    rawName = "Bedroom_AC",
                    content = acA,
                    category = com.ez.flipperremote.model.DeviceCategory.AC,
                    reloadAfter = false,
                ),
            )
            assertFalse(
                repo.saveFileIfContentDistinct(
                    kind = ItemKind.IR,
                    rawName = "Bedroom_AC",
                    content = acA,
                    category = com.ez.flipperremote.model.DeviceCategory.AC,
                    reloadAfter = false,
                ),
            )
            assertTrue(
                repo.saveFileIfContentDistinct(
                    kind = ItemKind.IR,
                    rawName = "Bedroom_AC",
                    content = acB,
                    category = com.ez.flipperremote.model.DeviceCategory.AC,
                    reloadAfter = false,
                ),
            )
            repo.reload()
            val items = repo.items.value
            assertEquals(2, items.size)
            assertTrue(items.all { it.category == com.ez.flipperremote.model.DeviceCategory.AC })
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun astraP1RootNfcRestoreScriptVerifiesUnmountBeforeSuccess() {
        val script = RootNfcUidController.buildRestoreScript(listOf("/vendor/etc/libnfc-SN220_38_4MHZ.conf"))
        assertTrue("Restore script must check /proc/mounts for lingering bind mount", script.contains("/proc/mounts"))
        assertTrue("Restore script must fail non-zero when unmount fails", script.contains("RESTORE_FAIL=1") && script.contains("exit 1"))
    }

    @Test
    fun astraP1SubGhzDuplicateShellRejectedAndDeduplicated() = runBlocking {
        val tmp = Files.createTempDirectory("astra-subghz-shell-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            repo.createSubGhzRemoteFromTemplate(
                com.ez.flipperremote.subghz.SubGhzRemoteShell(name = "Garage", templateId = "gate_4btn"),
            )
            repo.createSubGhzRemoteFromTemplate(
                com.ez.flipperremote.subghz.SubGhzRemoteShell(name = "Front Gate", templateId = "gate_4btn"),
            )
            repo.renameSubGhzGroupAndShell(emptyList(), "Front Gate", "garage")
            assertEquals(
                listOf("Garage", "Front Gate"),
                repo.subGhzShells.value.map { it.name },
            )

            val (groups, _) = com.ez.flipperremote.subghz.SubGhzGroupEngine.buildGroups(
                subItems = emptyList(),
                shells = listOf(
                    com.ez.flipperremote.subghz.SubGhzRemoteShell(name = "Garage", templateId = "gate_4btn"),
                    com.ez.flipperremote.subghz.SubGhzRemoteShell(name = "garage", templateId = "gate_4btn"),
                ),
            )
            assertEquals(1, groups.size)
            assertEquals(groups.map { it.groupKey }.toSet().size, groups.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun astraP2CorruptLibraryMetaRefusesDestructiveOverwrite() = runBlocking {
        val tmp = Files.createTempDirectory("astra-meta-corrupt-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val saved = repo.saveFile(
                kind = ItemKind.IR,
                rawName = "DeskFan",
                content = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 00 00 00 00\ncommand: 01 00 00 00\n",
            )
            val metaFile = java.io.File(tmp, "library_meta.json")
            val corruptPayload = "{not-valid-json"
            metaFile.writeText(corruptPayload)

            var threw = false
            try {
                repo.setDisplayName(saved.id, "NewName")
            } catch (_: Exception) {
                threw = true
            }
            assertTrue("Corrupt library_meta.json must refuse destructive write", threw)
            assertEquals("Corrupt file must stay intact instead of being wiped", corruptPayload, metaFile.readText())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun astraP2CategoryInternTableHandlesOver256DistinctCategories() {
        val entriesJson = (0 until 300).joinToString(",") { i ->
            """{"s":0,"p":"Cat_$i/Brand/Model_$i.ir","c":"Cat_$i","b":"Brand","m":"Model_$i","k":["Power"]}"""
        }
        val json = """{"schema":4,"count":300,"pa":[],"entries":[$entriesJson]}"""
        val parsed = IrdbIndexEngine.parseCatalogIndex(json)
        assertEquals(300, parsed.entries.size)
        assertEquals("Cat_299", parsed.entries.last().category)
    }

    @Test
    fun astraP2ColonlessLinesDoNotDegradeIrFileCodecParsing() {
        val sb = StringBuilder()
        sb.append("Filetype: IR signals file\nVersion: 1\n")
        repeat(4000) { sb.append("this line has no separator at all\n") }
        sb.append("name: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n")
        val signals = com.ez.flipperremote.ir.IrFileCodec.parse(sb.toString())
        assertEquals(1, signals.size)
        assertEquals("Power", signals.first().name)
    }

    @Test
    fun mainActivityIgnoresLaunchedFromHistoryIntents() {
        assertFalse(
            MainActivity.shouldHandleLaunchIntent(
                hasSavedInstanceState = false,
                intentFlags = android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            ),
        )
        assertTrue(
            MainActivity.isLaunchedFromHistory(
                android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or android.content.Intent.FLAG_ACTIVITY_NEW_TASK,
            ),
        )
        assertTrue(
            MainActivity.shouldHandleLaunchIntent(
                hasSavedInstanceState = false,
                intentFlags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK,
            ),
        )
    }

    @Test
    fun acTransmitSerializerRethrowsCancellationFromPersistAndReportsFailureSeq() = runBlocking {
        val processedAfterCancel = AtomicInteger(0)
        val persistStarted = CompletableDeferred<Unit>()
        val serializer = AcTransmitSerializer(
            scope = this,
            transmit = { _, _ -> Result.success(Unit) },
            persist = { _, state ->
                if (state.tempC == 24) {
                    persistStarted.complete(Unit)
                    throw kotlinx.coroutines.CancellationException("cancelled")
                }
                processedAfterCancel.incrementAndGet()
            },
            onSuccess = { _, _, _, _ -> },
            onFailure = {},
        )
        serializer.enqueue("ac/c.ir", AcProtocolFamily.DAIKIN, null, AcState(tempC = 24))
        persistStarted.await()
        serializer.enqueue("ac/c.ir", AcProtocolFamily.DAIKIN, null, AcState(tempC = 25))
        delay(80L)
        serializer.close()
        assertEquals(
            "CancellationException from persist must terminate worker instead of being swallowed",
            0,
            processedAfterCancel.get(),
        )

        val firstTxStarted = CompletableDeferred<Unit>()
        val releaseFirstTx = CompletableDeferred<Unit>()
        val failureSeqs = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val allDone = CompletableDeferred<Unit>()
        lateinit var rollbackSerializer: AcTransmitSerializer
        rollbackSerializer = AcTransmitSerializer(
            scope = this,
            transmit = { _, _ ->
                if (firstTxStarted.complete(Unit)) {
                    releaseFirstTx.await()
                }
                Result.failure(IllegalStateException("no emitter"))
            },
            persist = { _, _ -> },
            onSuccess = { _, _, _, _ -> },
            onFailureForRemote = { remoteId, seq, _ ->
                failureSeqs.add(seq to rollbackSerializer.isLatestSeq(remoteId, seq))
                if (failureSeqs.size == 2) allDone.complete(Unit)
            },
        )
        try {
            val s1 = rollbackSerializer.enqueue("ac/r.ir", AcProtocolFamily.DAIKIN, AcState(tempC = 24), AcState(tempC = 25))
            firstTxStarted.await()
            val s2 = rollbackSerializer.enqueue("ac/r.ir", AcProtocolFamily.DAIKIN, AcState(tempC = 25), AcState(tempC = 26))
            releaseFirstTx.complete(Unit)
            allDone.await()
            assertEquals(listOf(s1 to false, s2 to true), failureSeqs.toList())
        } finally {
            rollbackSerializer.close()
        }
    }

    @Test
    fun subGhzAutoGroupDissolutionAndNfcRfidSignatureHelpers() {
        fun makeSubItem(id: String, title: String) = com.ez.flipperremote.model.SavedItem(
            id = id,
            kind = ItemKind.SUB_GHZ,
            title = title,
            fileName = "$title.sub",
            absolutePath = "/tmp/$title.sub",
        )
        fun makeButton(id: String, label: String) = com.ez.flipperremote.subghz.SubGhzRemoteButton(
            item = makeSubItem(id, label),
            label = label,
            role = com.ez.flipperremote.subghz.SubGhzButtonRole.OTHER,
            info = com.ez.flipperremote.subghz.SubGhzKeyInfo(),
        )
        fun makeGroup(count: Int, isExplicit: Boolean, isShell: Boolean) = com.ez.flipperremote.subghz.SubGhzRemoteGroup(
            groupKey = if (isExplicit) "explicit:Gate" else "auto:gate",
            displayName = "Gate",
            buttons = (1..count).map { makeButton("s$it", "Btn$it") },
            isPinned = false,
            room = null,
            category = com.ez.flipperremote.model.DeviceCategory.OTHER_IR,
            summary = "",
            isExplicitGroup = isExplicit,
            isShell = isShell,
        )

        assertTrue(com.ez.flipperremote.ui.DeviceSessionCoordinator.shouldDissolveFobGroupOnRemove(makeGroup(2, isExplicit = false, isShell = false)))
        assertFalse(com.ez.flipperremote.ui.DeviceSessionCoordinator.shouldDissolveFobGroupOnRemove(makeGroup(3, isExplicit = false, isShell = false)))
        assertTrue(com.ez.flipperremote.ui.DeviceSessionCoordinator.shouldDissolveFobGroupOnRemove(makeGroup(1, isExplicit = true, isShell = false)))
        assertFalse(com.ez.flipperremote.ui.DeviceSessionCoordinator.shouldDissolveFobGroupOnRemove(makeGroup(2, isExplicit = true, isShell = false)))
        assertFalse(com.ez.flipperremote.ui.DeviceSessionCoordinator.shouldDissolveFobGroupOnRemove(makeGroup(1, isExplicit = true, isShell = true)))

        val irBase = com.ez.flipperremote.model.SavedItem(
            id = "ir/ac.ir",
            kind = ItemKind.IR,
            title = "AC",
            fileName = "ac.ir",
            absolutePath = "/tmp/ac.ir",
            lastAcState = PersistedAcState(power = true, tempC = 24),
        )
        val nfcCard = com.ez.flipperremote.model.SavedItem(
            id = "nfc/office.nfc",
            kind = ItemKind.NFC,
            title = "Office",
            fileName = "office.nfc",
            absolutePath = "/tmp/office.nfc",
            subtitleDetail = "UID 04:11:22:33",
        )
        val sig1 = com.ez.flipperremote.ui.DeviceSessionCoordinator.computeNfcRfidSignature(listOf(irBase, nfcCard))
        val sigAfterAcTap = com.ez.flipperremote.ui.DeviceSessionCoordinator.computeNfcRfidSignature(
            listOf(irBase.copy(lastAcState = PersistedAcState(power = true, tempC = 25)), nfcCard),
        )
        val sigAfterNfcRename = com.ez.flipperremote.ui.DeviceSessionCoordinator.computeNfcRfidSignature(
            listOf(irBase, nfcCard.copy(title = "Work Badge")),
        )
        assertEquals(sig1, sigAfterAcTap)
        assertNotEquals(sig1, sigAfterNfcRename)

        assertEquals(
            "Flipper USB Live (2 signals)",
            com.ez.flipperremote.ui.MatchRecoveryCoordinator.updateCaptureSourceLabel("Flipper USB Live (3 signals)", 2),
        )
        assertEquals(
            "Flipper USB Live (1 signal)",
            com.ez.flipperremote.ui.MatchRecoveryCoordinator.updateCaptureSourceLabel("Flipper USB Live (2 signals)", 1),
        )
        assertEquals(
            "No capture loaded",
            com.ez.flipperremote.ui.MatchRecoveryCoordinator.updateCaptureSourceLabel("Flipper USB Live (1 signal)", 0),
        )
    }
}
