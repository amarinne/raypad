package com.ez.flipperremote

import android.nfc.tech.IsoDep
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.FlipperRfidKeyParser
import com.ez.flipperremote.nfc.HceProbe
import com.ez.flipperremote.nfc.HceProbeResult
import com.ez.flipperremote.nfc.MOUNT_STARTED_SENTINEL
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcRuntimeBridge
import com.ez.flipperremote.nfc.hceProbeMessage
import com.ez.flipperremote.nfc.NxpNciConfigPatcher
import com.ez.flipperremote.nfc.PhoneNfcTagScanner
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.nfc.Type4NdefApduProcessor
import com.ez.flipperremote.storage.LibraryRepository
import com.ez.flipperremote.ui.NfcCardEmulationMode
import com.ez.flipperremote.ui.resolveDefaultNfcCardMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhoneNfcEngineTest {
    @Test
    fun parsesFlipperNfcAndExtractsEmbeddedNdefTlv() {
        val content = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: NTAG/Ultralight
            UID: 04 A1 B2 C3 D4 E5 80
            ATQA: 00 44
            SAK: 00
            Page 4: 03 0C D1 01
            Page 5: 07 54 02 65
            Page 6: 6E 48 65 6C
            Page 7: 6C 6F FE 00
        """.trimIndent()

        val card = FlipperNfcCardParser.parse("nfc/demo.nfc", "Demo", content)
        assertNotNull(card)
        assertEquals("04 A1 B2 C3 D4 E5 80", card!!.uidHex)
        assertTrue(card.hasEmbeddedNdef)
        assertEquals("D101075402656E48656C6C6F", card.ndefHex)
    }

    @Test
    fun buildsFlipperNfcFileAndRoundTrips() {
        val text = FlipperNfcCardParser.buildFlipperNfcFile(
            deviceType = "Mifare Classic",
            uidBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
            atqaBytes = PhoneNfcTagScanner.normalizeAndroidAtqaToFlipperV4(byteArrayOf(0x04, 0x00)),
            sakByte = 0x08,
            mifareClassicType = "1K",
        )
        assertTrue(text.contains("ATQA: 00 04"))
        assertTrue(text.contains("Mifare Classic type: 1K"))
        val parsed = FlipperNfcCardParser.parse("nfc/badge.nfc", "Badge", text)!!
        assertEquals("DE AD BE EF", parsed.uidHex)
        assertEquals("00 04", parsed.atqaHex)
        assertEquals("08", parsed.sakHex)
        assertTrue(parsed.needsStaticUidWarning)
    }

    @Test
    fun type4NdefApduProcessorServesV2V1AndCustomAid() {
        val uid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
        val msg = Type4NdefApduProcessor.buildTextNdefMessage("Door")
        val proc = Type4NdefApduProcessor(uid, msg)

        val selectNdefV2 = FlipperNfcCardParser.hexToBytes("00 A4 04 00 07 D2 76 00 00 85 01 01 00")
        assertArrayEquals(Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectNdefV2))

        val selectCc = FlipperNfcCardParser.hexToBytes("00 A4 00 0C 02 E1 03")
        assertArrayEquals(Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectCc))
        val readCcV2 = proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 B0 00 00 0F"))
        assertEquals(17, readCcV2.size)
        assertEquals(0x20.toByte(), readCcV2[2])
        assertEquals(0x90.toByte(), readCcV2[15])

        val selectNdefV1 = FlipperNfcCardParser.hexToBytes("00 A4 04 00 07 D2 76 00 00 85 01 00 00")
        assertArrayEquals(Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectNdefV1))
        assertArrayEquals(Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectCc))
        val readCcV1 = proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 B0 00 00 0F"))
        assertEquals(17, readCcV1.size)
        assertEquals(0x10.toByte(), readCcV1[2])

        val selectNdefFile = FlipperNfcCardParser.hexToBytes("00 A4 00 0C 02 E1 04")
        assertArrayEquals(Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectNdefFile))
        val readNdef = proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 B0 00 00 20"))
        assertTrue(readNdef.size == msg.size + 4)

        val selectCustom = FlipperNfcCardParser.hexToBytes("00 A4 04 00 08 F0 46 4C 49 50 50 45 52 00")
        assertArrayEquals(uid + Type4NdefApduProcessor.SW_OK, proc.processCommandApdu(selectCustom))
    }

    @Test
    fun hceProbeReadsUidAndNdefTextFromEmulatingPhone() {
        val uid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
        val longText = "Door ".repeat(60)
        val proc = Type4NdefApduProcessor(uid, Type4NdefApduProcessor.buildTextNdefMessage("Door"))
        assertEquals(HceProbeResult("04 11 22 33", "Door"), HceProbe.run(proc::processCommandApdu))

        // Long NDEF text record (SR=0, 4-byte payload length) round-trips cleanly
        val longProc = Type4NdefApduProcessor(uid, Type4NdefApduProcessor.buildTextNdefMessage(longText))
        assertEquals(HceProbeResult("04 11 22 33", longText), HceProbe.run(longProc::processCommandApdu))

        // Phone without Flipper Remote emulation answers 6A 82
        assertNull(HceProbe.run { Type4NdefApduProcessor.SW_FILE_NOT_FOUND })

        val probe = HceProbeResult("04 11 22 33", null)
        assertEquals("HCE works · static UID 04 11 22 33", hceProbeMessage(probe, "04 11 22 33"))
        assertEquals("HCE works · reader UID 08 AA BB CC (card 04 11 22 33)", hceProbeMessage(probe, "08 AA BB CC"))
    }

    @Test
    fun patchesXiaomiSn220NxpCoreConfAtqaEndiannessAndRouting() {
        val sampleNxp = """
            # Xiaomi 14 SN220 sample
            DEFAULT_AID_ROUTE=0x01
            DEFAULT_ISODEP_ROUTE=0x01
            DEFAULT_MIFARE_CLT_ROUTE=0x01
            DEFAULT_OFFHOST_ROUTE=0x02
            HOST_LISTEN_TECH_MASK=0x07
            NXP_SET_CONFIG_ALWAYS=0x00
            NXP_CORE_CONF={ 20, 02, 0C, 04,
                    30, 01, 04,
                    31, 01, 00,
                    32, 01, 60,
                    33, 00
                    }
            NXP_ISO_DEP_MERGE_SAK=0x01
        """.trimIndent()

        // Flipper v4 MSB-first ATQA (00 04 for Mifare Classic 1K)
        val patchedV4 = NxpNciConfigPatcher.patchNxpConf(
            originalText = sampleNxp,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
                keepIsoDepSak = false,
            ),
        ).getOrThrow()

        assertTrue(patchedV4.contains("20, 02, 10, 04,"))
        assertTrue(patchedV4.contains("30, 01, 04"))
        assertTrue(patchedV4.contains("31, 01, 00"))
        assertTrue(patchedV4.contains("32, 01, 08"))
        assertTrue(patchedV4.contains("33, 04, DE, AD, BE, EF"))
        assertTrue(patchedV4.contains("NXP_ISO_DEP_MERGE_SAK=0x00"))
        assertTrue(patchedV4.contains("NXP_SET_CONFIG_ALWAYS=0x01"))
        assertTrue(patchedV4.contains("DEFAULT_AID_ROUTE=0x00"))
        assertTrue(patchedV4.contains("DEFAULT_ISODEP_ROUTE=0x00"))
        assertTrue(patchedV4.contains("DEFAULT_MIFARE_CLT_ROUTE=0x00"))
        assertTrue(patchedV4.contains("DEFAULT_OFFHOST_ROUTE=0x00"))
        assertTrue(patchedV4.contains("HOST_LISTEN_TECH_MASK=0x01"))

        // Flipper v2 LSB-first ATQA (44 00 for NTAG216) + keepIsoDepSak=true
        val patchedKeepIso = NxpNciConfigPatcher.patchNxpConf(
            originalText = sampleNxp,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66),
                atqaBytes = byteArrayOf(0x44, 0x00),
                sakByte = 0x08,
                keepIsoDepSak = true,
            ),
        ).getOrThrow()
        assertTrue(patchedKeepIso.contains("30, 01, 04"))
        assertTrue(patchedKeepIso.contains("31, 01, 00"))
        assertTrue(patchedKeepIso.contains("32, 01, 28"))
        assertTrue(patchedKeepIso.contains("33, 07, 04, 11, 22, 33, 44, 55, 66"))
        assertTrue(patchedKeepIso.contains("NXP_ISO_DEP_MERGE_SAK=0x01"))

        // DESFire v4 MSB-first ATQA (03 44) -> SDD=0x04, PLATFORM=0x03
        val patchedDesfire = NxpNciConfigPatcher.patchNxpConf(
            originalText = sampleNxp,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66),
                atqaBytes = byteArrayOf(0x03, 0x44),
                sakByte = 0x20,
                keepIsoDepSak = true,
            ),
        ).getOrThrow()
        assertTrue(patchedDesfire.contains("30, 01, 04"))
        assertTrue(patchedDesfire.contains("31, 01, 03"))

        val sampleNci = """
            UICC_LISTEN_TECH_MASK=0x07
            HOST_LISTEN_ENABLE=0x00
            P2P_LISTEN_TECH_MASK=0x05
            NFA_MAX_EE_SUPPORTED=0x03
            NCI_RESET_TYPE=0x02
        """.trimIndent()
        val nci = NxpNciConfigPatcher.patchNciConf(sampleNci)
        assertTrue(nci.contains("NCI_RESET_TYPE=0x00"))
        assertTrue(nci.contains("NFA_MAX_EE_SUPPORTED=0x00"))
        assertTrue(nci.contains("HOST_LISTEN_ENABLE=0x01"))
        assertTrue(nci.contains("UICC_LISTEN_TECH_MASK=0x00"))
        assertTrue(nci.contains("P2P_LISTEN_TECH_MASK=0x00"))
        assertEquals(nci, NxpNciConfigPatcher.patchNciConf(nci))

        val minimalNci = NxpNciConfigPatcher.patchNciConf("#HOST_LISTEN_ENABLE=0x01\n#P2P_LISTEN_TECH_MASK=0x00\n")
        assertTrue(minimalNci.contains("NCI_RESET_TYPE=0x00"))
        assertTrue(minimalNci.contains("NFA_MAX_EE_SUPPORTED=0x00"))
        assertTrue(minimalNci.contains("HOST_LISTEN_ENABLE=0x01"))
        assertTrue(minimalNci.contains("P2P_LISTEN_TECH_MASK=0x00"))

        // Samsung Fold 3 (SN100U) omits NXP_SET_CONFIG_ALWAYS and stores libnfc-nci.conf in /system/etc
        val samsungNxp = """
            DEFAULT_AID_ROUTE=0x01
            DEFAULT_ISODEP_ROUTE=0x01
            DEFAULT_MIFARE_CLT_ROUTE=0x01
            DEFAULT_OFFHOST_ROUTE=0x01
            HOST_LISTEN_TECH_MASK=0x07
            NXP_CORE_CONF={
                    20, 02, 0C, 04,
                    30, 01, 08,
                    31, 01, 03,
                    32, 01, 60,
                    33, 00
            }
            NXP_ISO_DEP_MERGE_SAK=0x01
        """.trimIndent()
        val patchedSamsung = NxpNciConfigPatcher.patchNxpConf(
            originalText = samsungNxp,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0x04, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte()),
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
                keepIsoDepSak = false,
            ),
        ).getOrThrow()
        assertTrue(patchedSamsung.contains("NXP_SET_CONFIG_ALWAYS=0x01"))
        assertTrue(patchedSamsung.contains("33, 04, 04, A1, B2, C3"))
        assertTrue(patchedSamsung.contains("HOST_LISTEN_TECH_MASK=0x01"))
        assertTrue("/system/etc/libnfc-nci.conf" in RootNfcUidController.DEFAULT_RESTORE_TARGETS)
        val restoreScript = RootNfcUidController.buildRestoreScript(listOf("/vendor/etc/libnfc-nxp.conf", "/system/etc/libnfc-nci.conf"))
        assertTrue(restoreScript.contains("nxp.android.hardware.nfc@1.2-service"))
    }

    @Test
    fun parsesAndBuildsFlipper125kHzRfidKeysWithDecimalReference() {
        val emFile = FlipperRfidKeyParser.buildFlipperRfidFile(
            keyType = "EM4100",
            dataBytes = byteArrayOf(0x01, 0x00, 0x02, 0x04, 0x05),
        )
        val em = FlipperRfidKeyParser.parse("lfrfid/gate.rfid", "Gate", emFile)
        assertNotNull(em)
        assertEquals("EM4100", em!!.keyType)
        assertEquals("01 00 02 04 05", em.dataHex)
        assertEquals("0100020405", em.compactHex)
        assertEquals("ID 0000132101 · FC 002,01029", em.decimalReference)

        val hidContent = """
            Filetype: Flipper RFID key
            Version: 1
            Key type: H10301
            Data: 2A 12 34
        """.trimIndent()
        val hid = FlipperRfidKeyParser.parse("lfrfid/office.rfid", "Office", hidContent)
        assertNotNull(hid)
        assertEquals("H10301", hid!!.keyType)
        assertEquals("2A 12 34", hid.dataHex)
        assertEquals("FC 042 · Card 04660", hid.decimalReference)
    }

    @Test
    fun rescanningSameNfcCardReturnsExistingEntryWithoutDuplicates() = runBlocking {
        val tmp = Files.createTempDirectory("nfc-scan-dedup-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val uidBytes = byteArrayOf(0x04, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte())
            val scannedContent = FlipperNfcCardParser.buildFlipperNfcFile(
                deviceType = "Mifare Classic",
                uidBytes = uidBytes,
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
                mifareClassicType = "1K",
            )

            // First scan saves a new entry.
            val first = repo.saveOrFindNfcCard(
                rawName = "Card_04A1B2C3",
                uidHex = "04 A1 B2 C3",
                deviceType = "Mifare Classic",
                content = scannedContent,
            )
            assertFalse(first.alreadyExisted)
            assertEquals("nfc/Card_04A1B2C3.nfc", first.item.id)
            assertEquals(1, repo.items.value.size)

            // Rename via metadata, then rescan with different hex formatting -> same entry returned.
            repo.setDisplayName(first.item.id, "Office Badge")
            val second = repo.saveOrFindNfcCard(
                rawName = "Card_04A1B2C3",
                uidHex = "04:a1:b2:c3",
                deviceType = "Mifare Classic",
                content = scannedContent,
            )
            assertTrue(second.alreadyExisted)
            assertEquals(first.item.id, second.item.id)
            assertEquals("Office Badge", second.item.title)
            assertEquals(1, repo.items.value.size)

            // Distinct UID still creates its own entry.
            val otherUid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
            val otherContent = FlipperNfcCardParser.buildFlipperNfcFile(
                deviceType = "NTAG/Ultralight",
                uidBytes = otherUid,
                atqaBytes = byteArrayOf(0x00, 0x44),
                sakByte = 0x00,
            )
            val other = repo.saveOrFindNfcCard(
                rawName = "Card_04112233",
                uidHex = "04 11 22 33",
                deviceType = "NTAG/Ultralight",
                content = otherContent,
            )
            assertFalse(other.alreadyExisted)
            assertEquals(2, repo.items.value.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun rescanPrefersCustomNamedAndFullerExistingCardWithoutOverwritingDump() = runBlocking {
        val tmp = Files.createTempDirectory("nfc-scan-prefer-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val uidBytes = byteArrayOf(0x04, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte())
            val phoneScan = FlipperNfcCardParser.buildFlipperNfcFile(
                deviceType = "Mifare Classic",
                uidBytes = uidBytes,
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
                mifareClassicType = "1K",
            )
            val flipperDump = phoneScan + "Block 0: 04 A1 B2 C3 D4 08 04 00 62 63 64 65 66 67 68 69\n"

            // Pre-existing duplicates matching screenshot layout.
            repo.saveFile(ItemKind.NFC, "Card_04A1B2C3", phoneScan)
            repo.saveFile(ItemKind.NFC, "Card_04A1B2C3", phoneScan)
            val named = repo.saveFile(ItemKind.NFC, "Office_Badge", flipperDump)

            val match = repo.saveOrFindNfcCard(
                rawName = "Card_04A1B2C3",
                uidHex = "04 A1 B2 C3",
                deviceType = "Mifare Classic",
                content = phoneScan,
            )
            assertTrue(match.alreadyExisted)
            assertEquals(named.id, match.item.id)
            assertEquals("Existing Flipper dump must remain intact", flipperDump, repo.readContent(named))
            assertEquals(3, repo.items.value.size)

            // Pinning an auto-named entry makes it take priority if user explicitly pinned it.
            val autoFirst = repo.items.value.first { it.fileName == "Card_04A1B2C3.nfc" }
            repo.togglePin(autoFirst.id)
            val pinnedMatch = repo.saveOrFindNfcCard(
                rawName = "Card_04A1B2C3",
                uidHex = "04 A1 B2 C3",
                deviceType = "Mifare Classic",
                content = phoneScan,
            )
            assertTrue(pinnedMatch.alreadyExisted)
            assertEquals(autoFirst.id, pinnedMatch.item.id)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun concurrentRescansOfSameCardProduceSingleFile() = runBlocking {
        val tmp = Files.createTempDirectory("nfc-scan-concurrent-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmp)
            val uidBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
            val content = FlipperNfcCardParser.buildFlipperNfcFile(
                deviceType = "Mifare Classic",
                uidBytes = uidBytes,
                atqaBytes = byteArrayOf(0x00, 0x04),
                sakByte = 0x08,
                mifareClassicType = "1K",
            )
            val results = (1..6).map {
                async(Dispatchers.IO) {
                    repo.saveOrFindNfcCard("Card_DEADBEEF", "DE AD BE EF", "Mifare Classic", content)
                }
            }.awaitAll()

            assertEquals(1, results.count { !it.alreadyExisted })
            assertEquals(5, results.count { it.alreadyExisted })
            assertEquals(1, results.map { it.item.id }.toSet().size)
            assertEquals(1, repo.items.value.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun defaultNfcCardModePrioritizesRootWhenAvailable() {
        assertEquals(NfcCardEmulationMode.Broadcast, resolveDefaultNfcCardMode(hasSu = true, hasEmbeddedNdef = false))
        assertEquals(NfcCardEmulationMode.Broadcast, resolveDefaultNfcCardMode(hasSu = true, hasEmbeddedNdef = true))
        assertEquals(NfcCardEmulationMode.Hce, resolveDefaultNfcCardMode(hasSu = false, hasEmbeddedNdef = false))
        assertEquals(NfcCardEmulationMode.Hce, resolveDefaultNfcCardMode(hasSu = false, hasEmbeddedNdef = true))
    }

    @Test
    fun rootFailureBeforeMountDropsMarkerAndAfterMountRetainsIt() {
        val beforeMount = RootNfcUidController.RootCommandException(
            message = "Root access unavailable",
            mountStarted = false,
        )
        val afterMount = RootNfcUidController.RootCommandException(
            message = "Bind-mount failed",
            mountStarted = true,
        )
        assertFalse(RootNfcUidController.shouldRetainMarkerOnFailure(beforeMount))
        assertTrue(RootNfcUidController.shouldRetainMarkerOnFailure(afterMount))
        assertTrue(MOUNT_STARTED_SENTINEL.isNotBlank())
    }

    @Test
    fun parsesV2AndV4AtqaOrderAndMifare4kLargeSectorTrailers() {
        val v2Desfire = """
            Filetype: Flipper NFC device
            Version: 2
            Device type: ISO14443-4
            UID: 04 11 22 33
            ATQA: 04 03
            SAK: 20
        """.trimIndent()
        val parsedV2 = FlipperNfcCardParser.parse("nfc/v2.nfc", "V2", v2Desfire)!!
        assertEquals("03 04", parsedV2.atqaHex)

        val v4Desfire = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: ISO14443-4
            UID: 04 11 22 33
            ATQA: 03 04
            SAK: 20
        """.trimIndent()
        val parsedV4 = FlipperNfcCardParser.parse("nfc/v4.nfc", "V4", v4Desfire)!!
        assertEquals("03 04", parsedV4.atqaHex)

        // Version 3 is already MSB-first: firmware swaps ATQA for every version above 2.
        for (version in listOf(3, 4)) {
            val classic = """
                Filetype: Flipper NFC device
                Version: $version
                Device type: Mifare Classic
                UID: 04 11 22 33
                ATQA: 00 04
                SAK: 08
            """.trimIndent()
            assertEquals("00 04", FlipperNfcCardParser.parse("nfc/c.nfc", "C", classic)!!.atqaHex)
        }

        // MIFARE Classic 4K: blocks < 128 have 4-block sectors (trailer % 4 == 3),
        // blocks >= 128 have 16-block sectors (trailer (num - 128) % 16 == 15).
        assertTrue(FlipperNfcCardParser.isMifareClassicTrailerBlock(3))
        assertTrue(FlipperNfcCardParser.isMifareClassicTrailerBlock(127))
        assertFalse(FlipperNfcCardParser.isMifareClassicTrailerBlock(131))
        assertFalse(FlipperNfcCardParser.isMifareClassicTrailerBlock(135))
        assertTrue(FlipperNfcCardParser.isMifareClassicTrailerBlock(143))
        assertTrue(FlipperNfcCardParser.isMifareClassicTrailerBlock(159))

        // NDEF payload placed in Block 131 (data block in 4K sector 32) is preserved.
        val mifare4k = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: Mifare Classic
            UID: 11 22 33 44
            Block 131: 03 0C D1 01 07 54 02 65 6E 48 65 6C 6C 6F FE 00
            Block 143: FF FF FF FF FF FF FF 07 80 69 FF FF FF FF FF FF
        """.trimIndent()
        val parsed4k = FlipperNfcCardParser.parse("nfc/4k.nfc", "4K", mifare4k)!!
        assertTrue(parsed4k.hasEmbeddedNdef)
        assertEquals("D101075402656E48656C6C6F", parsed4k.ndefHex)

        // Non-NFC-A file builder omits fake ATQA/SAK.
        val felica = FlipperNfcCardParser.buildFlipperNfcFile(
            deviceType = "FeliCa",
            uidBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04),
            atqaBytes = null,
            sakByte = null,
        )
        assertFalse(felica.contains("ATQA:"))
        assertFalse(felica.contains("SAK:"))
    }

    @Test
    fun patcherIgnoresCommentedBlocksStripsInlineCommentsAcceptsDecimalsAndHandles0304Atqa() {
        val conf = """
            # NXP_CORE_CONF={ 20, 02, 04, 01, 30, 01, 99 }
            DEFAULT_AID_ROUTE=1
            NXP_SET_CONFIG_ALWAYS=0
            NXP_ISO_DEP_MERGE_SAK=1
            HOST_LISTEN_TECH_MASK=7
            NXP_CORE_CONF={ 20, 02, 0C, 04, # header comment
                    30, 01, 04, # SDD
                    31, 01, 00,
                    32, 01, 60,
                    33, 00
                    }
        """.trimIndent()

        val patched = NxpNciConfigPatcher.patchNxpConf(
            originalText = conf,
            request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = byteArrayOf(0x04, 0x11, 0x22, 0x33),
                atqaBytes = byteArrayOf(0x03, 0x04),
                sakByte = 0x20,
                keepIsoDepSak = false,
            ),
        ).getOrThrow()

        assertTrue(patched.contains("# NXP_CORE_CONF={ 20, 02, 04, 01, 30, 01, 99 }"))
        assertTrue(patched.contains("30, 01, 04"))
        assertTrue(patched.contains("31, 01, 03"))
        assertTrue(patched.contains("NXP_SET_CONFIG_ALWAYS=0x01"))
        assertTrue(patched.contains("DEFAULT_AID_ROUTE=0x00"))
        assertTrue(patched.contains("NXP_ISO_DEP_MERGE_SAK=0x00"))
        assertTrue(patched.contains("HOST_LISTEN_TECH_MASK=0x01"))
        assertEquals(1, Regex("(?m)^\\s*NXP_SET_CONFIG_ALWAYS=").findAll(patched).count())

        // Invalid hex token inside NXP_CORE_CONF fails cleanly.
        val broken = "NXP_CORE_CONF={ 20, 02, 04, 01, 30, 01, ZZZ }"
        assertTrue(
            NxpNciConfigPatcher.patchNxpConf(
                broken,
                NxpNciConfigPatcher.PatchRequest(byteArrayOf(0x01, 0x02, 0x03, 0x04)),
            ).isFailure,
        )

        // Decimal scalar values in libnfc-nci.conf are replaced cleanly without duplicates.
        val decNci = "NCI_RESET_TYPE=2\nNFA_MAX_EE_SUPPORTED=3\nHOST_LISTEN_ENABLE=0\nP2P_LISTEN_TECH_MASK=5\n"
        val patchedNci = NxpNciConfigPatcher.patchNciConf(decNci)
        assertTrue(patchedNci.contains("NCI_RESET_TYPE=0x00"))
        assertTrue(patchedNci.contains("NFA_MAX_EE_SUPPORTED=0x00"))
        assertEquals(1, Regex("(?m)^\\s*NFA_MAX_EE_SUPPORTED=").findAll(patchedNci).count())
    }

    @Test
    fun rollbackStaysAvailableWhenApplyIsInterruptedTimesOutOrCannotSaveState() = runBlocking {
        val tmp = Files.createTempDirectory("root-nfc-rollback-").toFile()
        try {
            val workDir = File(tmp, "work")
            val nxp = File(tmp, "libnfc-nxp.conf").apply { writeText("NXP_CORE_CONF={ 20, 02, 04, 01,\n 32, 01, 60\n }\n") }
            val card = NfcCardProfile(id = "a", title = "Card A", deviceType = "Mifare Classic", uidHex = "11 22 33 44")
            var behavior: () -> Result<String> = { Result.success("ok") }
            var scripts = 0
            var lastScript = ""
            fun controller() = RootNfcUidController.createForTesting(
                workDir = workDir,
                bootCountProvider = { 7 },
                nxpCandidates = listOf(nxp.absolutePath),
                scriptRunner = { scripts++; lastScript = it; behavior() },
            )
            suspend fun assertRestorable(case: String) {
                val relaunched = controller()
                assertTrue("$case: override must be visible after relaunch", relaunched.isOverrideActive())
                behavior = { Result.success("ok") }
                assertTrue(case, relaunched.restoreStockConfig().isSuccess)
                assertTrue(case, lastScript.contains("umount") && lastScript.contains(nxp.canonicalPath))
                assertFalse(case, relaunched.isOverrideActive())
            }

            // The app dies, or the job is cancelled, while the root script is mounting.
            behavior = { throw kotlinx.coroutines.CancellationException("killed") }
            runCatching { controller().applyStaticUid(card, keepIsoDepSak = false) }
            assertRestorable("cancelled")

            // Unknown failure after the script may have mounted.
            behavior = { Result.failure(RootNfcUidController.RootCommandException("timed out", mountStarted = true)) }
            assertTrue(controller().applyStaticUid(card, keepIsoDepSak = false).isFailure)
            assertRestorable("timed out")

            // A failed restore keeps the rollback available.
            behavior = { Result.success("ok") }
            val live = controller()
            assertTrue(live.applyStaticUid(card, keepIsoDepSak = false).isSuccess)
            behavior = { Result.failure(RootNfcUidController.RootCommandException("busy", mountStarted = false)) }
            assertTrue(live.restoreStockConfig().isFailure)
            assertRestorable("restore failed")

            // A torn marker from an older build still offers rollback.
            File(workDir, "active.marker").writeText("")
            assertTrue(controller().isOverrideActive())
            // Switching cards fails before the mount: the failed card must not be shown as active.
            behavior = { Result.failure(RootNfcUidController.RootCommandException("denied", mountStarted = false)) }
            assertTrue(controller().applyStaticUid(card, keepIsoDepSak = false).isFailure)
            assertTrue(controller().isOverrideActive())
            assertEquals(null, controller().readActiveOverrideCard())
            File(workDir, "active.marker").delete()

            // Root was denied before any mount: nothing to roll back.
            behavior = { Result.failure(RootNfcUidController.RootCommandException("denied", mountStarted = false)) }
            assertTrue(controller().applyStaticUid(card, keepIsoDepSak = false).isFailure)
            assertFalse(controller().isOverrideActive())

            // Rollback state that cannot be saved blocks the mount.
            behavior = { Result.success("ok") }
            File(workDir, "active.marker.tmp").mkdirs()
            scripts = 0
            assertTrue(controller().applyStaticUid(card, keepIsoDepSak = false).isFailure)
            assertEquals(0, scripts)
            assertFalse(controller().isOverrideActive())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun rootControllerPreservesMarkerOnSwitchFailureUsesStockBaselineAndClearsOnReboot() = runBlocking {
        val tmp = Files.createTempDirectory("root-nfc-ctrl-").toFile()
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
            val nciFile = File(tmp, "libnfc-nci.conf").apply {
                writeText("NCI_RESET_TYPE=0x02\n")
            }

            var currentBoot = 10
            var failBeforeMount = false
            val controller = RootNfcUidController.createForTesting(
                workDir = workDir,
                bootCountProvider = { currentBoot },
                nxpCandidates = listOf(nxpFile.absolutePath),
                nciCandidates = listOf(nciFile.absolutePath),
                scriptRunner = { script ->
                    if (failBeforeMount) {
                        Result.failure(
                            RootNfcUidController.RootCommandException("Root denied", mountStarted = false),
                        )
                    } else {
                        // Simulate bind-mount making the staged config visible at nxpFile.
                        if (script.contains("mount -o bind")) {
                            nxpFile.writeText(File(workDir, "libnfc-nxp.conf").readText())
                        }
                        Result.success("ok")
                    }
                },
            )

            val cardA = NfcCardProfile(
                id = "nfc/a.nfc",
                title = "Card A",
                deviceType = "Mifare Classic",
                uidHex = "11 22 33 44",
                atqaHex = "03 04",
                sakHex = "08",
            )
            assertTrue(controller.applyStaticUid(cardA, keepIsoDepSak = false).isSuccess)
            assertTrue(controller.isOverrideActive())
            assertEquals("Card A", controller.readActiveOverrideCard()?.title)
            assertTrue(File(workDir, "stock_libnfc-nxp.conf").isFile)

            // Pre-mount failure when switching to Card B restores Card A's marker and active card.
            val cardB = NfcCardProfile(
                id = "nfc/b.nfc",
                title = "Card B",
                deviceType = "ISO14443-3A",
                uidHex = "AA BB CC DD",
                atqaHex = null,
                sakHex = null,
            )
            failBeforeMount = true
            assertTrue(controller.applyStaticUid(cardB, keepIsoDepSak = false).isFailure)
            assertTrue(controller.isOverrideActive())
            assertEquals("Card A", controller.readActiveOverrideCard()?.title)

            // Succeeding switch to Card B patches from clean stock baseline (SAK=60, SDD=08, PLATFORM=00),
            // NOT Card A's leaked ATQA/SAK TLVs (03/04/08).
            failBeforeMount = false
            assertTrue(controller.applyStaticUid(cardB, keepIsoDepSak = false).isSuccess)
            val stagedB = File(workDir, "libnfc-nxp.conf").readText()
            assertTrue(stagedB.contains("33, 04, AA, BB, CC, DD"))
            assertTrue("Expected stock SAK 60 from clean baseline, got:\n$stagedB", stagedB.contains("32, 01, 60"))
            assertTrue("Expected stock PLATFORM 00 from clean baseline, got:\n$stagedB", stagedB.contains("31, 01, 00"))

            // Reboot (BOOT_COUNT change) auto-clears stale marker and stock cache.
            currentBoot = 11
            assertFalse(controller.isOverrideActive())
            assertNull(controller.readActiveOverrideCard())
            assertFalse(File(workDir, "stock_libnfc-nxp.conf").exists())

            // Restore script uses readlink -f, grep -Fq, and bounded umount loop.
            val restoreScript = RootNfcUidController.buildRestoreScript(listOf("/vendor/etc/libnfc-nxp.conf"))
            assertTrue(restoreScript.contains("readlink -f"))
            assertTrue(restoreScript.contains("grep -Fq"))
            assertTrue(restoreScript.contains("while grep -Fq"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun hceSessionCountsOneTapPerSessionUntilDeactivated() {
        val uid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
        val proc = Type4NdefApduProcessor(uid, Type4NdefApduProcessor.buildTextNdefMessage("Door"))
        var taps = 0
        var totalApdus = 0
        PhoneNfcRuntimeBridge.resetSessionTap()
        PhoneNfcRuntimeBridge.activeProcessor = proc
        PhoneNfcRuntimeBridge.onApduProcessed = { _, isNewTap ->
            totalApdus++
            if (isNewTap) taps++
        }
        try {
            val selectCustom = FlipperNfcCardParser.hexToBytes("00 A4 04 00 08 F0 46 4C 49 50 50 45 52 00")
            val selectNdef = FlipperNfcCardParser.hexToBytes("00 A4 04 00 07 D2 76 00 00 85 01 01 00")
            val selectFile = FlipperNfcCardParser.hexToBytes("00 A4 00 0C 02 E1 04")
            val readBin = FlipperNfcCardParser.hexToBytes("00 B0 00 00 02")

            // Full reader exchange with 2 AID selects + file select + read binary = 1 tap.
            PhoneNfcRuntimeBridge.dispatchCommandApdu(selectCustom)
            PhoneNfcRuntimeBridge.dispatchCommandApdu(selectNdef)
            PhoneNfcRuntimeBridge.dispatchCommandApdu(selectFile)
            PhoneNfcRuntimeBridge.dispatchCommandApdu(readBin)
            assertEquals(4, totalApdus)
            assertEquals(1, taps)

            // Deactivation starts a new session -> next AID select counts tap #2.
            PhoneNfcRuntimeBridge.handleDeactivated()
            PhoneNfcRuntimeBridge.dispatchCommandApdu(selectNdef)
            assertEquals(2, taps)
        } finally {
            PhoneNfcRuntimeBridge.activeProcessor = null
            PhoneNfcRuntimeBridge.onApduProcessed = null
            PhoneNfcRuntimeBridge.resetSessionTap()
        }
    }

    @Test
    fun tagScannerCapsUltralightReadsAndDetectsNonNfcATechs() {
        // CC MLEN=0x12 (NTAG213) caps reads at 45 pages even if tag wraps around or keeps returning data.
        val ntag213Pages = List(45) { idx ->
            when (idx) {
                0 -> byteArrayOf(0x04, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
                1 -> byteArrayOf(0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte(), 0x01)
                3 -> byteArrayOf(0xE1.toByte(), 0x10, 0x12, 0x00)
                else -> byteArrayOf(idx.toByte(), 0x11, 0x22, 0x33)
            }
        }
        val readCapped = PhoneNfcTagScanner.readUltralightPages { start ->
            ByteArray(16).also { buf ->
                for (i in 0 until 4) {
                    val p = ntag213Pages[(start + i) % ntag213Pages.size]
                    p.copyInto(buf, i * 4)
                }
            }
        }
        assertEquals(45, readCapped.size)

        // Wrap-around detection stops immediately when tag wraps back to Page 0 without valid CC magic.
        val raw16Pages = List(16) { idx ->
            byteArrayOf((idx + 1).toByte(), 0x55, 0x66, 0x77)
        }
        val readWrapped = PhoneNfcTagScanner.readUltralightPages { start ->
            ByteArray(16).also { buf ->
                for (i in 0 until 4) {
                    raw16Pages[(start + i) % raw16Pages.size].copyInto(buf, i * 4)
                }
            }
        }
        assertEquals(16, readWrapped.size)

        assertEquals("ISO14443-3B", PhoneNfcTagScanner.detectDeviceTypeFromTechs(setOf(NfcB::class.java.name)))
        assertEquals(
            "ISO14443-4B",
            PhoneNfcTagScanner.detectDeviceTypeFromTechs(setOf(IsoDep::class.java.name, NfcB::class.java.name)),
        )
        assertEquals("FeliCa", PhoneNfcTagScanner.detectDeviceTypeFromTechs(setOf(NfcF::class.java.name)))
        assertEquals("ISO15693", PhoneNfcTagScanner.detectDeviceTypeFromTechs(setOf(NfcV::class.java.name)))
        assertEquals("Unknown", PhoneNfcTagScanner.detectDeviceTypeFromTechs(emptySet()))
    }

    @Test
    fun type4NdefCapsMaxLengthAndHceProbeGuardsMalformedReplies() {
        val uid = byteArrayOf(0x04, 0x11, 0x22, 0x33)
        val hugePayload = ByteArray(70_000) { 0x41 }
        val proc = Type4NdefApduProcessor(uid, hugePayload)
        assertArrayEquals(
            Type4NdefApduProcessor.SW_OK,
            proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 A4 04 00 07 D2 76 00 00 85 01 01 00")),
        )
        assertArrayEquals(
            Type4NdefApduProcessor.SW_OK,
            proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 A4 00 0C 02 E1 04")),
        )
        val nlenReply = proc.processCommandApdu(FlipperNfcCardParser.hexToBytes("00 B0 00 00 02"))
        val nlen = ((nlenReply[0].toInt() and 0xFF) shl 8) or (nlenReply[1].toInt() and 0xFF)
        assertEquals(Type4NdefApduProcessor.MAX_NDEF_MESSAGE_LEN, nlen)

        // Short NLEN reply (< 2 bytes) returns null instead of throwing AIOOBE.
        var step = 0
        val shortNlen = HceProbe.readNdef {
            step++
            when (step) {
                1, 2 -> Type4NdefApduProcessor.SW_OK
                else -> byteArrayOf(0x01, 0x90.toByte(), 0x00)
            }
        }
        assertNull(shortNlen)

        // Oversized chunk reply (> remaining) returns null instead of throwing AIOOBE.
        step = 0
        val oversizedChunk = HceProbe.readNdef {
            step++
            when (step) {
                1, 2 -> Type4NdefApduProcessor.SW_OK
                3 -> byteArrayOf(0x00, 0x04, 0x90.toByte(), 0x00)
                else -> ByteArray(10) { 0x42 } + Type4NdefApduProcessor.SW_OK
            }
        }
        assertNull(oversizedChunk)
    }
}
