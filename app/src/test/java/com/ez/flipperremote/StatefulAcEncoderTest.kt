package com.ez.flipperremote

import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatefulAcEncoderTest {
    @Test
    fun allTenAcFamiliesProduceValidCarrierAndTimings() {
        val onState = AcState(power = true, mode = AcMode.COOL, tempC = 24, fan = AcFanSpeed.MEDIUM, swing = true)
        val offState = onState.copy(power = false)

        for (family in AcProtocolFamily.entries) {
            val onBurst = StatefulAcEncoder.encode(family, onState)
            val offBurst = StatefulAcEncoder.encode(family, offState)
            assertEquals(38_000, onBurst.frequencyHz)
            assertTrue("${family.name} pattern non-empty", onBurst.patternUs.size > 40)
            assertTrue("${family.name} all positive", onBurst.patternUs.all { it > 0 })
            assertFalse("${family.name} ON vs OFF must differ", onBurst.patternUs.contentEquals(offBurst.patternUs))
        }
    }

    @Test
    fun coolixAndLgOffCodesMatchSpec() {
        val coolixOff = StatefulAcEncoder.buildCoolixBytes(AcState(power = false))
        assertEquals(listOf(0xB2, 0x7B, 0xE0), coolixOff.toList())
        assertEquals(0x88C0051, StatefulAcEncoder.buildLgCode(AcState(power = false)))
    }

    @Test
    fun auxBytesMatchCapturedAikibiTowerAcFrames() {
        // Real Aikibi Tower AC capture (Aux 13-byte 0xC3): 25C Low Cool -> C3 8F E0 00 60 00 20 00 00 20 00 00 D2
        val cool25Low = StatefulAcEncoder.buildAuxBytes(
            AcState(power = true, mode = AcMode.COOL, tempC = 25, fan = AcFanSpeed.LOW, swing = false)
        )
        assertEquals(
            listOf(0xC3, 0x8F, 0xE0, 0x00, 0x60, 0x00, 0x20, 0x00, 0x00, 0x20, 0x00, 0x00, 0xD2),
            cool25Low.toList(),
        )
        // Real Aikibi Tower AC capture: 20C Med Cool -> C3 67 E0 00 40 00 20 00 00 20 00 00 8A
        val cool20Med = StatefulAcEncoder.buildAuxBytes(
            AcState(power = true, mode = AcMode.COOL, tempC = 20, fan = AcFanSpeed.MEDIUM, swing = false)
        )
        assertEquals(
            listOf(0xC3, 0x67, 0xE0, 0x00, 0x40, 0x00, 0x20, 0x00, 0x00, 0x20, 0x00, 0x00, 0x8A),
            cool20Med.toList(),
        )
        // Real Aikibi Tower AC capture: OFF -> C3 8F E0 00 40 00 20 00 00 00 00 05 97
        val off = StatefulAcEncoder.buildAuxBytes(
            AcState(power = false, mode = AcMode.COOL, tempC = 25, fan = AcFanSpeed.MEDIUM, swing = false)
        )
        assertEquals(
            listOf(0xC3, 0x8F, 0xE0, 0x00, 0x40, 0x00, 0x20, 0x00, 0x00, 0x00, 0x00, 0x05, 0x97),
            off.toList(),
        )
    }

    @Test
    fun daikinAndPanasonicFramesMatchRealHardwareSpecs() {
        val (hdr, body) = StatefulAcEncoder.buildPanasonicFrames(
            AcState(power = true, mode = AcMode.COOL, tempC = 16, fan = AcFanSpeed.AUTO, swing = true)
        )
        assertEquals(listOf(0x02, 0x20, 0xE0, 0x04, 0x00, 0x00, 0x00, 0x06), hdr.toList())
        assertEquals(0x31, body[5])
        assertEquals(0x20, body[6])
        assertEquals(0xAF, body[8])
        assertEquals(0x72, body[18])

        val daikin = StatefulAcEncoder.buildDaikinBytes(
            AcState(power = true, mode = AcMode.COOL, tempC = 16, fan = AcFanSpeed.AUTO, swing = false)
        )
        assertEquals(0x39, daikin[5])
        assertEquals(0xB2, daikin[18])
    }

    @Test
    fun detectFamilyFromBaseHexAndHeaderRoundTrip() {
        assertEquals(AcProtocolFamily.DAIKIN, StatefulAcEncoder.detectFamilyFromBaseHex("240011DA2700C50000D7", "DaiKin"))
        assertEquals(AcProtocolFamily.LG, StatefulAcEncoder.detectFamilyFromBaseHex("048808150E", "LG"))
        assertEquals(AcProtocolFamily.COOLIX, StatefulAcEncoder.detectFamilyFromBaseHex("064DB2FD0200FF", "Funiki"))
        assertEquals(AcProtocolFamily.COOLIX, StatefulAcEncoder.detectFamilyFromBaseHex("064DB2FD0200FF", "Toshiba"))
        assertEquals(AcProtocolFamily.SHARP, StatefulAcEncoder.detectFamilyFromBaseHex("0DAA5ACF10C1112206088000F081", "Sharp"))
        assertEquals(AcProtocolFamily.PANASONIC, StatefulAcEncoder.detectFamilyFromBaseHex("1B0220E00400000006", "Panasonic"))
        assertEquals(AcProtocolFamily.AUX, StatefulAcEncoder.detectFamilyFromBaseHex("0DC340E000A000200000200001C4", "Aux"))
        assertEquals(AcProtocolFamily.SAMSUNG, StatefulAcEncoder.detectFamilyFromBaseHex("070142AF010011F0", "Samsung"))

        // The header must survive a repaired remote being written back through IrFileCodec.
        val repaired = IrFileCodec.serialize(
            listOf(IrSignal.Raw("Off", "38000", "0.33", "9000 4500")),
            headerComment = "RayPad-AC-Family: DAIKIN\n# Composed by RayPad Recovery (Bedroom)",
        )
        assertEquals(AcProtocolFamily.DAIKIN, StatefulAcEncoder.parseStatefulFamily(repaired))

        val text = StatefulAcEncoder.exportSnapshotIrFile(AcProtocolFamily.AUX, AcState())
        assertTrue(text.contains("# RayPad-AC-Family: AUX"))
        assertEquals(AcProtocolFamily.AUX, StatefulAcEncoder.parseStatefulFamily(text))
        assertEquals(
            AcProtocolFamily.DAIKIN,
            StatefulAcEncoder.parseStatefulFamily("Filetype: IR signals file\nVersion: 1\n# FlipperRemote-AC-Family: DAIKIN\n"),
        )
    }

    @Test
    fun exportSnapshotRoundTripsThroughIrFileCodec() {
        val text = StatefulAcEncoder.exportSnapshotIrFile(AcProtocolFamily.DAIKIN, AcState())
        val parsed = IrFileCodec.parse(text)
        assertTrue(parsed.size >= 8)
        assertEquals("Off", parsed.first().name)
        assertEquals(AcProtocolFamily.DAIKIN, StatefulAcEncoder.parseStatefulFamily(text))
        assertTrue(parsed.all { it is IrSignal.Raw })
    }

    @Test
    fun matchesClosestIrdbAcButtonByModeAndTemp() {
        val signals = listOf(
            IrSignal.Raw("Off", "38000", "0.33", "9000 4500"),
            IrSignal.Raw("Cool_20", "38000", "0.33", "9000 4500"),
            IrSignal.Raw("Cool_25", "38000", "0.33", "9000 4500"),
            IrSignal.Raw("Heat_24", "38000", "0.33", "9000 4500"),
        )
        assertEquals(
            "Cool_25",
            StatefulAcEncoder.matchClosestIrdbButton(signals, AcState(power = true, mode = AcMode.COOL, tempC = 24))?.name,
        )
        assertEquals(
            "Off",
            StatefulAcEncoder.matchClosestIrdbButton(signals, AcState(power = false))?.name,
        )

        val modeSignals = listOf(
            IrSignal.Raw("Auto_Fan_Low", "38000", "0.33", "9000 4500"),
            IrSignal.Raw("Fan_Auto", "38000", "0.33", "9000 4500"),
            IrSignal.Raw("Fan_High", "38000", "0.33", "9000 4500"),
        )
        assertEquals(
            "Auto_Fan_Low",
            StatefulAcEncoder.matchClosestIrdbButton(modeSignals, AcState(power = true, mode = AcMode.AUTO))?.name,
        )
        assertEquals(
            "Fan_Auto",
            StatefulAcEncoder.matchClosestIrdbButton(modeSignals, AcState(power = true, mode = AcMode.FAN))?.name,
        )
    }

    @Test
    fun exportSnapshotSanitizesMultilineNote() {
        val text = StatefulAcEncoder.exportSnapshotIrFile(
            AcProtocolFamily.DAIKIN,
            AcState(),
            note = "Living room\nname: Injected\rtype: raw",
        )
        val parsed = IrFileCodec.parse(text)
        assertFalse(parsed.any { it.name == "Injected" })
    }
}
