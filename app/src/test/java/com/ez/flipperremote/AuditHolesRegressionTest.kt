package com.ez.flipperremote

import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.IrRawWaveformCodec
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbQueryEngine
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.SmartIrConverter
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.BroadLinkProtocol
import com.ez.flipperremote.ir.external.TiqiaaIrCodec
import com.ez.flipperremote.ir.external.WifiHubConfig
import com.ez.flipperremote.ir.external.WifiHubType
import com.ez.flipperremote.ir.external.WifiIrHubTransmitter
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.HceProbe
import com.ez.flipperremote.nfc.MOUNT_STARTED_SENTINEL
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.nfc.Type4NdefApduProcessor
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.ui.AcTransmitSerializer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream

/**
 * Focused regression tests for release-audit fixes across root/SELinux, NFC APDU,
 * external IR transports, AC encoding, catalog/recovery, Sub-GHz grouping, and serializers.
 */
class AuditHolesRegressionTest {

    @Test
    fun rootNfcMountScriptUsesStatContextRollbackTrapFailClosedNsenterAndPostMountSentinel() = runBlocking {
        val tmp = Files.createTempDirectory("audit-root-script-").toFile()
        try {
            val workDir = File(tmp, "work")
            val nxpFile = File(tmp, "libnfc-nxp.conf").apply {
                writeText(
                    """
                    NXP_CORE_CONF={ 20, 02, 0C, 04,
                            30, 01, 08,
                            31, 01, 00,
                            32, 01, 60,
                            33, 00
                            }
                    """.trimIndent(),
                )
            }
            val capturedScripts = mutableListOf<String>()
            var currentBootId = "boot-uuid-1"
            val controller = RootNfcUidController.createForTesting(
                workDir = workDir,
                bootCountProvider = { 42 },
                bootIdProvider = { currentBootId },
                nxpCandidates = listOf(nxpFile.absolutePath),
                nciCandidates = emptyList(),
                scriptRunner = { script ->
                    capturedScripts.add(script)
                    Result.success("ok")
                },
            )
            val card = NfcCardProfile(
                id = "nfc/door.nfc",
                title = "Door",
                deviceType = "Mifare Classic",
                uidHex = "11 22 33 44",
                atqaHex = "00 04",
                sakHex = "08",
            )
            assertTrue(controller.applyStaticUid(card, keepIsoDepSak = true).isSuccess)
            val script = capturedScripts.single()

            assertTrue("Expected stat -c %C SELinux preservation", script.contains("stat -c %C"))
            assertFalse("Toybox chcon --reference must not be used", script.contains("chcon --reference"))
            assertFalse("restorecon must not strip MCS categories", script.contains("restorecon"))
            assertTrue("Expected EXIT rollback trap", script.contains("trap rollback_mounts EXIT"))
            assertTrue("Expected nsenter re-exec", script.contains("exec nsenter -t 1 -m"))
            assertTrue("Expected fail-closed nsenter check", script.contains("Cannot enter global mount namespace"))
            val mountIdx = script.indexOf("mount -o bind")
            val sentinelIdx = script.indexOf(MOUNT_STARTED_SENTINEL)
            assertTrue("mount -o bind must appear before MOUNT_STARTED_SENTINEL", mountIdx in 0 until sentinelIdx)

            // PersistedOverrideCard preserves keepIsoDepSak and targetConfigPath across reads.
            val persisted = controller.readActiveOverrideCard()
            assertNotNull(persisted)
            assertEquals("nfc/door.nfc", persisted!!.id)
            assertTrue(persisted.keepIsoDepSak)
            assertEquals(nxpFile.absolutePath, persisted.targetConfigPath)

            // Changing kernel boot_id expires the override even when boot_count stays constant.
            currentBootId = "boot-uuid-2"
            assertFalse(controller.isOverrideActive())
            assertNull(controller.readActiveOverrideCard())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun formatRootFailureDistinguishesCommandErrorFromPermissionDenied() {
        val cmdFail = RootNfcUidController.formatRootFailure(
            prefix = "Root command failed",
            output = "cp: cannot stat '/missing'",
            exitCode = 2,
        )
        assertFalse("Exit code 2 must not claim root denied: $cmdFail", cmdFail.contains("denied", ignoreCase = true))
        assertTrue(cmdFail.contains("cp: cannot stat"))

        val denied = RootNfcUidController.formatRootFailure(
            prefix = "Root command failed",
            output = "su: Permission denied",
            exitCode = 13,
        )
        assertTrue(denied.contains("denied", ignoreCase = true))
    }

    @Test
    fun type4NdefHandlesExtendedLengthReadBinaryAndHceProbeGuardsLargeLength() {
        val uid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
        val msg = Type4NdefApduProcessor.buildTextNdefMessage("RayPad")
        val proc = Type4NdefApduProcessor(uid, msg)

        assertArrayEquals(
            Type4NdefApduProcessor.SW_OK,
            proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 A4 04 00 07 D2 76 00 00 85 01 01 00")),
        )
        assertArrayEquals(
            Type4NdefApduProcessor.SW_OK,
            proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 A4 00 0C 02 E1 04")),
        )
        // Extended-length READ BINARY: 00 B0 00 00 00 00 20 (Le = 0x0020)
        val extRead = proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 B0 00 00 00 00 20"))
        assertEquals(msg.size + 4, extRead.size)
        assertEquals(0x90.toByte(), extRead[extRead.size - 2])
        assertEquals(0x00.toByte(), extRead[extRead.size - 1])

        // Crafted non-SR NDEF header with 0x7FFFFFFF payload length must return null in parseTextRecord without overflow.
        val crafted = byteArrayOf(
            0xC1.toByte(), 0x01, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x54, 0x02,
        )
        assertNull(HceProbe.parseTextRecord(crafted))
    }

    @Test
    fun tiqiaaCodecRejectsEmptyPatternAndPhoneIrRejectsInvalidBurst() = runBlocking {
        var threw = false
        try {
            TiqiaaIrCodec.encodeReports(38_000, IntArray(0))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected TiqiaaIrCodec to reject empty pattern", threw)

        val tx = PhoneIrTransmitter.createForTesting(externalBackend = null, builtInAvailable = true)
        assertTrue(tx.transmitBurstDirect(IrBurst(0, intArrayOf(500, 500))).isFailure)
        assertTrue(tx.transmitBurstDirect(IrBurst(38_000, IntArray(0))).isFailure)
        assertTrue(tx.transmitBurstDirect(IrBurst(38_000, intArrayOf(500, 0))).isFailure)
        assertTrue(tx.transmitBurstDirect(IrBurst(38_000, intArrayOf(-10, 500))).isFailure)
    }

    @Test
    fun wifiHubValidatesTasmotaErrorsIpv6UrlsBroadLinkMacAndDiscoveryCmdByte() = runBlocking {
        assertNotNull(WifiIrHubTransmitter.parseTasmotaError("""{"Command":"Unknown"}"""))
        assertNotNull(WifiIrHubTransmitter.parseTasmotaError("""{"IRSend":"Invalid JSON"}"""))
        assertNull(WifiIrHubTransmitter.parseTasmotaError("""{"IRSend":"Done"}"""))

        val burst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 560))
        assertTrue(WifiIrHubTransmitter.buildTasmotaRawUrl("fe80::1", burst).startsWith("http://[fe80::1]/cm?cmnd="))
        assertTrue(
            WifiIrHubTransmitter.buildTasmotaRawUrl("http://192.168.1.50/cm", burst)
                .startsWith("http://192.168.1.50/cm?cmnd="),
        )
        assertEquals(
            "http://ir-hub.local:8080/custom/tx",
            WifiIrHubTransmitter.buildEspHomeUrl("ir-hub.local:8080/custom/tx"),
        )
        assertEquals("192.168.1.20", WifiIrHubTransmitter.extractBroadLinkHost("http://192.168.1.20:80/foo"))
        assertEquals("fe80::1", WifiIrHubTransmitter.extractBroadLinkHost("http://[fe80::1]:80/foo"))

        // Discovery response with command byte != 0x07 must be ignored.
        val badDiscovery = ByteArray(128).apply {
            this[0x26] = 0x06
            this[0x34] = 0x26
            this[0x35] = 0x52
        }
        assertNull(BroadLinkProtocol.parseDiscoveryResponse("192.168.1.20", badDiscovery, badDiscovery.size))

        // BroadLink transmit without valid MAC must fail fast before network I/O.
        val hub = WifiIrHubTransmitter()
        val missingMac = hub.transmit(
            WifiHubConfig(type = WifiHubType.BROADLINK, host = "192.168.1.20", macHex = ""),
            burst,
        )
        assertTrue(missingMac.isFailure)
    }

    @Test
    fun statefulAcDetectFamilyUsesWordBoundariesForLgAndAux() {
        assertNull(StatefulAcEncoder.detectFamilyFromBaseHex(null, "Dialog_AC"))
        assertNull(StatefulAcEncoder.detectFamilyFromBaseHex(null, "Baux_Split"))
        assertEquals(AcProtocolFamily.LG, StatefulAcEncoder.detectFamilyFromBaseHex(null, "LG_Dual_Inverter"))
        assertEquals(AcProtocolFamily.AUX, StatefulAcEncoder.detectFamilyFromBaseHex(null, "AUX_Freedom"))
    }

    @Test
    fun irdbMatchesFanPwm12SiblingsAndFiltersBrandsBySourceAndConvertedCategory() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val catalog = GZIPInputStream(gzFile.inputStream()).use { IrdbIndexEngine.parseCatalogIndex(it) }
        val fanSiblings = IrdbIndexEngine.findSiblings(catalog.entries, setOf("FANPWM12:36"), limit = 20)
        assertTrue("Expected FanPWM12 siblings for prefix 0x36 in bundled index", fanSiblings.isNotEmpty())

        val miOnlyBrands = IrdbIndexEngine.summarizeBrands(
            entries = catalog.entries,
            category = "TVs",
            sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE,
        )
        val allBrands = IrdbIndexEngine.summarizeBrands(
            entries = catalog.entries,
            category = "TVs",
            sourceId = null,
        )
        assertTrue(miOnlyBrands.isNotEmpty())
        assertTrue(miOnlyBrands.sumOf { it.uniqueCount } < allBrands.sumOf { it.uniqueCount })

        val convertedCategory = catalog.entries.first { it.category.startsWith("Converted (") }.category
        val convertedBrands = IrdbIndexEngine.summarizeBrands(
            entries = catalog.entries,
            category = convertedCategory,
            includeConverted = false,
        )
        assertTrue("Converted category '$convertedCategory' should auto-include converted entries in brand picker", convertedBrands.isNotEmpty())
    }

    @Test
    fun rawWaveformPreservesLeaderSpaceQueryRejects5ByteAddressAndSmartIrCapsDepth() {
        // 5400 us leader space at index 1 must NOT split the frame prematurely.
        val timings = IntArray(40) { i ->
            when (i) {
                0 -> 9000
                1 -> 5400
                else -> if (i % 2 == 0) 560 else if (i % 4 == 1) 1690 else 560
            }
        }
        val sig = IrRawWaveformCodec.computeRawSignature(timings)
        assertNotNull("Leader space at index 1 must not truncate frame", sig)
        assertTrue(sig!!.bitCount >= 16)

        val parsed5Byte = IrdbQueryEngine.parseCatalogQuery("addr:0102030405")
        assertNull("5-byte hex string must not parse as 4-byte address", parsed5Byte.addressHex)

        // Deeply nested SmartIR JSON must not throw StackOverflowError, and newlines in names are stripped.
        val deep = buildString {
            append("""{"supportedController":"Broadlink","commands":{"ok\nline":""")
            repeat(25) { append("""{"k":""") }
            append(""""JgBQAAAB"""")
            repeat(25) { append("}") }
            append("}}")
        }
        val converted = SmartIrConverter.convertJsonToFlipperIr(deep)
        // Either succeeds (skipping >16 depth) or fails gracefully without StackOverflowError
        assertTrue(converted.isSuccess || converted.exceptionOrNull() !is StackOverflowError)

        // Catalog parser must reject truncated literals rather than skipping arbitrary bytes.
        var parserThrew = false
        try {
            IrdbIndexEngine.parseCatalogIndex(ByteArrayInputStream("""{"schema":3,"entries":[tr]}""".toByteArray()))
        } catch (_: Throwable) {
            parserThrew = true
        }
        assertTrue("Expected malformed boolean literal to fail parsing", parserThrew)
    }

    @Test
    fun subGhzNonAsciiFobsDoNotCollideAndTemplatesHaveUniqueIds() {
        val shellA = SubGhzRemoteShell(name = "Cửa cuốn", templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID)
        val shellB = SubGhzRemoteShell(name = "Cổng nhà", templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID)
        val itemA = SavedItem(
            id = "subghz/a.sub",
            kind = ItemKind.SUB_GHZ,
            title = "Mở",
            fileName = "a.sub",
            absolutePath = "/tmp/a.sub",
            subGhzGroup = "Cửa cuốn",
            buttonLabel = "Up",
        )
        val itemB = SavedItem(
            id = "subghz/b.sub",
            kind = ItemKind.SUB_GHZ,
            title = "Mở",
            fileName = "b.sub",
            absolutePath = "/tmp/b.sub",
            subGhzGroup = "Cổng nhà",
            buttonLabel = "Up",
        )
        val (groups, _) = SubGhzGroupEngine.buildGroups(listOf(itemA, itemB), shells = listOf(shellA, shellB))
        assertEquals(2, groups.size)
        assertEquals(setOf("Cửa cuốn", "Cổng nhà"), groups.map { it.displayName }.toSet())

        val t1 = SubGhzGroupEngine.createTemplateFromGroup(groups.first(), "Gate")
        val t2 = SubGhzGroupEngine.createTemplateFromGroup(groups.first(), "Gate")
        assertNotEquals("Custom templates with same name must receive unique IDs", t1.id, t2.id)
    }

    @Test
    fun acTransmitSerializerInvalidatesDeletedRemoteBeforeTransmitAndPersist() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val persisted = CopyOnWriteArrayList<Pair<String, Int>>()
        val transmitted = CopyOnWriteArrayList<Int>()
        val done = CompletableDeferred<Unit>()

        val serializer = AcTransmitSerializer(
            scope = this,
            transmit = { _, _ ->
                if (transmitted.isEmpty()) {
                    transmitted.add(1)
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                } else {
                    transmitted.add(2)
                }
                Result.success(Unit)
            },
            persist = { id, st -> persisted.add(id to st.tempC) },
            onSuccess = { id, _, _, _ -> if (id == "other") done.complete(Unit) },
        )
        try {
            val s24 = AcState(power = true, mode = AcMode.COOL, tempC = 24)
            val s25 = s24.copy(tempC = 25)
            serializer.enqueue("deleted", AcProtocolFamily.DAIKIN, null, s24)
            serializer.enqueue("deleted", AcProtocolFamily.DAIKIN, s24, s25)
            assertTrue(serializer.hasInFlight("deleted"))
            firstStarted.await()

            // Invalidate while first command is mid-transmit and second is queued.
            serializer.invalidateRemote("deleted")
            serializer.enqueue("other", AcProtocolFamily.DAIKIN, null, s24)
            releaseFirst.complete(Unit)
            done.await()

            assertFalse(serializer.hasInFlight("deleted"))
            assertTrue("Deleted remote must never persist after invalidation: $persisted", persisted.none { it.first == "deleted" })
            assertEquals(listOf("other" to 24), persisted.toList())
        } finally {
            serializer.close()
        }
    }

    @Test
    fun externalIrRouterInitializesUsbPermissionActionBeforeInitBlock() {
        val src = java.io.File("src/main/java/com/ez/flipperremote/ir/external/ExternalIrRouter.kt").readText()
        val declIdx = src.indexOf("private val actionUsbIrPermission")
        val initIdx = src.indexOf("init {")
        assertTrue("actionUsbIrPermission property must exist", declIdx >= 0)
        assertTrue("init block must exist", initIdx >= 0)
        assertTrue(
            "actionUsbIrPermission must be initialized before init { registerUsbReceiver() } to avoid null IntentFilter.addAction NPE",
            declIdx < initIdx,
        )
    }
}
