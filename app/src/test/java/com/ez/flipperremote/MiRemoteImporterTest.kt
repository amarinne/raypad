package com.ez.flipperremote

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.flipper.FlipperCliIrParser
import com.ez.flipperremote.flipper.MiRemoteImporter
import com.ez.flipperremote.flipper.OfficialFlipperBridge
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class MiRemoteImporterTest {
    @Test
    fun parsesPlaintextMiRemoteAcAndNonAcRecords() {
        val acJson = """
            {
              "typeIds": 3,
              "brandName": "Funiki",
              "matchId": "kk_3_2271_11272",
              "irData": {"ac": {"frequency": 37900, "exts": {"1002": "064DB2FD0200FF"}}}
            }
        """.trimIndent()
        val acRec = MiRemoteImporter.parseDeviceInfoJson(10, "Funiki AC", 101, acJson)
        assertNotNull(acRec)
        assertTrue(acRec!!.isAc)
        assertFalse(acRec.isWifiOnly)
        assertEquals(DeviceCategory.AC, acRec.toDeviceCategory())
        assertEquals(
            AcProtocolFamily.COOLIX,
            StatefulAcEncoder.detectFamilyFromBaseHex(acRec.acBaseHex, acRec.brandName),
        )

        val fanJson = """
            {"typeIds": 6, "brandName": "KDK", "matchId": "kk_6_2253_11357"}
        """.trimIndent()
        val fanRec = MiRemoteImporter.parseDeviceInfoJson(12, "KDK Fan", 101, fanJson)
        assertNotNull(fanRec)
        assertFalse(fanRec!!.isAc)
        assertEquals(DeviceCategory.FAN, fanRec.toDeviceCategory())
        assertEquals("kk_6_2253_11357", fanRec.matchId)

        val wifiJson = """
            {"typeIds": 10001, "brandName": "Mi"}
        """.trimIndent()
        val wifiRec = MiRemoteImporter.parseDeviceInfoJson(1, "Mi TV", 99, wifiJson)
        assertNotNull(wifiRec)
        assertTrue(wifiRec!!.isWifiOnly)
    }

    @Test
    fun parseDeviceInfoJsonHandlesJsonNullWithoutStringifyingNull() {
        val nullFieldsJson = """
            {
              "typeIds": 3,
              "brandName": null,
              "matchId": null,
              "irData": {"ac": {"exts": {"1002": null}}}
            }
        """.trimIndent()
        val rec = MiRemoteImporter.parseDeviceInfoJson(7, "Null Brand AC", 101, nullFieldsJson)
        assertNotNull(rec)
        assertEquals("", rec!!.brandName)
        assertEquals("", rec.matchId)
        assertNull(rec.acBaseHex)

        // Malformed JSON returns null cleanly without throwing.
        assertNull(MiRemoteImporter.parseDeviceInfoJson(8, "Broken", 101, "{not valid json"))
    }

    @Test
    fun rootCopyScriptsPreserveSelinuxContextUserIdAndPruneKeysfiles() {
        val miScript = MiRemoteImporter.buildRootCopyScript("/cache/stage_1", uid = 1010234)
        assertTrue(miScript.contains("exec nsenter -t 1 -m -- sh"))
        assertTrue(miScript.contains("set -e"))
        assertTrue(miScript.contains("""SRC="/data/user/10/${MiRemoteImporter.MI_REMOTE_PACKAGE}/databases/ir_data""""))
        assertTrue(miScript.contains("""SRC="/data_mirror/data_ce/null/10/${MiRemoteImporter.MI_REMOTE_PACKAGE}/databases/ir_data""""))
        assertFalse("Multi-user script must not fall back to user-0 /data/data", miScript.contains("/data/data/"))
        assertTrue(miScript.contains("stat -c %C"))
        assertFalse("Script must not run restorecon -R on app cache dir", miScript.contains("restorecon -R"))
        assertTrue(miScript.contains("for ext in -wal -journal"))
        assertFalse("Script must omit live -shm copy", miScript.contains("-shm"))

        val flipperScript = OfficialFlipperBridge.buildRootPullScript(
            pkg = "com.flipperdevices.app",
            stageDirPath = "/cache/flipper_1",
            uid = 1010234,
        )
        assertTrue(flipperScript.contains("exec nsenter -t 1 -m -- sh"))
        assertTrue(flipperScript.contains("set -e"))
        assertTrue(flipperScript.contains("""BASE="/data/user/10/com.flipperdevices.app""""))
        assertTrue(flipperScript.contains("""BASE="/data_mirror/data_ce/null/10/com.flipperdevices.app""""))
        assertFalse("Multi-user Flipper script must not fall back to user-0 /data/data", flipperScript.contains("/data/data/"))
        assertTrue(flipperScript.contains("flipper.db-journal"))
        assertFalse("Flipper script must omit live -shm copy", flipperScript.contains("flipper.db-shm"))
        assertTrue(flipperScript.contains("""-path "${'$'}BASE/files/keysfiles" -prune"""))
        assertTrue(flipperScript.contains("stat -c %C"))
        assertFalse("Flipper script must not run restorecon -R on app cache dir", flipperScript.contains("restorecon -R"))
        assertTrue("Mi Remote script must watch for cancellation marker", miScript.contains(".cancelled"))
        assertTrue("Mi Remote script must clean up stage dir on failure/cancel", miScript.contains("trap cleanup_stage EXIT"))
        assertTrue("Flipper script must watch for cancellation marker", flipperScript.contains(".cancelled"))
        assertTrue("Flipper script must clean up stage dir on failure/cancel", flipperScript.contains("trap cleanup_stage EXIT"))
    }

    @Test
    fun bridgeHelpersBoundStreamsPreserveNestedKeysfilesAndRejectDotNames() {
        val tmp = Files.createTempDirectory("flipper-keysfiles-").toFile()
        try {
            val nested = File(tmp, "sub/dir/abc123").apply {
                parentFile?.mkdirs()
                writeText("nested")
            }
            val resolved = OfficialFlipperBridge.resolveKeyContentFile(
                tmp,
                "/data/user/0/com.flipperdevices.app/files/keysfiles/sub/dir/abc123",
            )
            assertEquals(nested.canonicalPath, resolved?.canonicalPath)
        } finally {
            tmp.deleteRecursively()
        }

        // Bounded stream read rejects payloads exceeding limit.
        val ok = OfficialFlipperBridge.readStreamUtf8Bounded(ByteArrayInputStream("hello".toByteArray()), maxBytes = 10)
        assertEquals("hello", ok)
        val tooLarge = runCatching {
            OfficialFlipperBridge.readStreamUtf8Bounded(ByteArrayInputStream(ByteArray(32)), maxBytes = 16)
        }
        assertTrue(tooLarge.isFailure)

        // Extensionless dotted names stay intact while known Flipper extensions are stripped.
        assertEquals("AC.v2", OfficialFlipperBridge.deriveImportRawName("AC.v2", ItemKind.IR))
        assertEquals("Samsung", OfficialFlipperBridge.deriveImportRawName("Samsung.ir", ItemKind.IR))
        assertEquals("My.TV", OfficialFlipperBridge.deriveImportRawName("My.TV.IR", ItemKind.IR))

        // Shared file name sanitizer rejects dot traversal names.
        assertNull(OfficialFlipperBridge.sanitizeSharedFileName("."))
        assertNull(OfficialFlipperBridge.sanitizeSharedFileName(".."))
        assertNull(OfficialFlipperBridge.sanitizeSharedFileName("..."))
        assertEquals("remote_map.txt", OfficialFlipperBridge.sanitizeSharedFileName("   "))
        assertEquals("map.txt", OfficialFlipperBridge.sanitizeSharedFileName("..map.txt"))
    }

    @Test
    fun cliIrParserClearsStaleStateFiltersPositiveTimingsAndUnifiesEndianness() {
        val parser = FlipperCliIrParser()

        // New Protocol: clears stale pendingAddr so an incomplete protocol cannot pair with an old address.
        assertNull(parser.feedLine("Protocol: NEC"))
        assertNull(parser.feedLine("Address: 01 02 03 04"))
        assertNull(parser.feedLine("Protocol: Samsung32"))
        assertNull(parser.feedLine("Command: 05 00 00 00"))

        // Unspaced hex without 0x uses the same little-endian scalar conversion as 0x-prefixed hex.
        val unspaced = parser.feedLine("NECext, A:0400, C:08") as IrSignal.Parsed
        assertEquals("00 04 00 00", unspaced.address)
        assertEquals("08 00 00 00", unspaced.command)

        // RAW filters non-positive timings and resets freq/duty after emit.
        assertNull(parser.feedLine("Frequency: 40000"))
        assertNull(parser.feedLine("Duty_cycle: 0.50"))
        val raw1 = parser.feedLine("Data: 9000 -100 0 4500 560 560 560 1690 560 560 560 560 560 1690") as IrSignal.Raw
        assertEquals("40000", raw1.frequency)
        assertEquals("0.500000", raw1.dutyCycle)
        assertFalse(raw1.data.contains("-100"))
        assertFalse(raw1.data.split(' ').contains("0"))

        // Next RAW signal gets default 38000 / 0.330000 rather than leaking 40000 / 0.500000.
        val raw2 = parser.feedLine(
            "9000 4500 560 560 560 1690 560 560 560 560 560 1690 560 560 560 1690"
        ) as IrSignal.Raw
        assertEquals("38000", raw2.frequency)
        assertEquals("0.330000", raw2.dutyCycle)
    }
}
