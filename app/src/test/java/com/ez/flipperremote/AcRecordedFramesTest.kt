package com.ez.flipperremote

import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compares transmitted pulses with frames recorded from real remotes. Vectors are the decoded bytes of labelled
 * captures in Flipper-IRDB (CC0-1.0) and SmartIR (MIT, `codes/climate/<id>.json`).
 */
class AcRecordedFramesTest {
    private fun state(mode: AcMode, temp: Int, fan: AcFanSpeed, swing: Boolean = false) =
        AcState(power = true, mode = mode, tempC = temp, fan = fan, swing = swing)

    /** Splits pulses at headers (long mark, long space) and reads each frame's bits from its spaces. */
    private fun frames(pulses: IntArray, msbFirst: Boolean): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i + 1 < pulses.size) {
            if (pulses[i] < 2_200 || pulses[i + 1] < 1_200) {
                i += 2
                continue
            }
            i += 2
            val bits = ArrayList<Int>()
            while (i + 1 < pulses.size && pulses[i] < 1_100 && pulses[i + 1] < 2_600) {
                bits.add(if (pulses[i + 1] > 900) 1 else 0)
                i += 2
            }
            out.add(
                bits.chunked(8).joinToString("") { b ->
                    val v = b.foldIndexed(0) { k, acc, bit -> acc or (bit shl if (msbFirst) 7 - k else k) }
                    "%02X".format(v)
                },
            )
        }
        return out
    }

    private fun lsb(family: AcProtocolFamily, s: AcState) = frames(StatefulAcEncoder.encode(family, s).patternUs, false)
    private fun msb(family: AcProtocolFamily, s: AcState) = frames(StatefulAcEncoder.encode(family, s).patternUs, true)

    @Test
    fun mideaMatchesRecordedFrames() {
        // SmartIR 1392 (24 °C), 1163 and 1262 (mode and fan fields). The second frame is the inverse of the first.
        assertEquals(listOf("A18847FFFF51", "5E77B80000AE"), msb(AcProtocolFamily.MIDEA, state(AcMode.COOL, 24, AcFanSpeed.LOW)))
        fun byte1(mode: AcMode, fan: AcFanSpeed) = msb(AcProtocolFamily.MIDEA, state(mode, 24, fan))[0].substring(2, 4)
        assertEquals("A0", byte1(AcMode.COOL, AcFanSpeed.AUTO))
        assertEquals("90", byte1(AcMode.COOL, AcFanSpeed.MEDIUM))
        assertEquals("98", byte1(AcMode.COOL, AcFanSpeed.HIGH))
        assertEquals("8B", byte1(AcMode.HEAT, AcFanSpeed.LOW))
        assertEquals("81", byte1(AcMode.DRY, AcFanSpeed.HIGH))
        assertEquals("82", byte1(AcMode.AUTO, AcFanSpeed.LOW))
        assertEquals("A4", byte1(AcMode.FAN, AcFanSpeed.AUTO))
        assertEquals("5E", msb(AcProtocolFamily.MIDEA, state(AcMode.FAN, 24, AcFanSpeed.AUTO))[0].substring(4, 6))
    }

    @Test
    fun mideaAndToshibaSwingSendTheRecordedCommandFrames() {
        val still = state(AcMode.COOL, 24, AcFanSpeed.AUTO)
        val swinging = still.copy(swing = true)
        // Flipper-IRDB Comfort_Aire_RG57A6.ir and Lennox_AC.ir "Swing".
        val midea = StatefulAcEncoder.encodeTransition(AcProtocolFamily.MIDEA, still, swinging).patternUs
        assertEquals("A202FFFFFF7E", frames(midea, true)[0])
        // Flipper-IRDB Toshiba_RASB10BKVG-E.ir "Swing".
        val toshiba = StatefulAcEncoder.encodeTransition(AcProtocolFamily.TOSHIBA, still, swinging).patternUs
        assertEquals(listOf("F20D01FE210425", "F20D01FE210425"), frames(toshiba, true))
        // State frames never carry swing for either family.
        assertEquals(msb(AcProtocolFamily.MIDEA, still), msb(AcProtocolFamily.MIDEA, swinging))
        assertEquals(msb(AcProtocolFamily.TOSHIBA, still), msb(AcProtocolFamily.TOSHIBA, swinging))
    }

    @Test
    fun coolixAutoAndDryIgnoreTheFanSpeed() {
        // SmartIR 1160.
        for (fan in AcFanSpeed.entries) {
            assertEquals("B24D1FE044BB", msb(AcProtocolFamily.COOLIX, state(AcMode.DRY, 24, fan))[0])
            assertEquals("B24D1FE048B7", msb(AcProtocolFamily.COOLIX, state(AcMode.AUTO, 24, fan))[0])
        }
        assertEquals("B24D9F6040BF", msb(AcProtocolFamily.COOLIX, state(AcMode.COOL, 24, AcFanSpeed.LOW))[0])
        assertEquals("B24D9F60E41B", msb(AcProtocolFamily.COOLIX, state(AcMode.FAN, 24, AcFanSpeed.LOW))[0])
    }

    @Test
    fun mitsubishiSendsThe18ByteFrameTwice() {
        // SmartIR 1122.
        fun twice(hex: String) = listOf(hex, hex)
        assertEquals(
            twice("23CB260100201805364000000000000000C8"),
            lsb(AcProtocolFamily.MITSUBISHI, state(AcMode.COOL, 21, AcFanSpeed.AUTO)),
        )
        assertEquals(
            twice("23CB260100201805364400000000000000CC"),
            lsb(AcProtocolFamily.MITSUBISHI, state(AcMode.COOL, 21, AcFanSpeed.TURBO)),
        )
        assertEquals(
            twice("23CB260100200805304100000000000000B3"),
            lsb(AcProtocolFamily.MITSUBISHI, state(AcMode.HEAT, 21, AcFanSpeed.LOW)),
        )
        // SmartIR 1121 sets louver 0x78 for swing.
        assertEquals("78", lsb(AcProtocolFamily.MITSUBISHI, state(AcMode.COOL, 24, AcFanSpeed.AUTO, swing = true))[0].substring(18, 20))
        assertEquals("00", lsb(AcProtocolFamily.MITSUBISHI, state(AcMode.COOL, 24, AcFanSpeed.AUTO).copy(power = false))[0].substring(10, 12))
    }

    @Test
    fun samsungMatchesRecordedFanSwingAndOffFrames() {
        // SmartIR 1401 (swing and still) and 1403 (off).
        fun last(s: AcState) = lsb(AcProtocolFamily.SAMSUNG, s).last()
        assertEquals(
            listOf("02920F000000F0", "01C2FE717011F0"),
            lsb(AcProtocolFamily.SAMSUNG, state(AcMode.COOL, 23, AcFanSpeed.AUTO)),
        )
        assertEquals("01B2FE717015F0", last(state(AcMode.COOL, 23, AcFanSpeed.LOW)))
        assertEquals("0192FE71701FF0", last(state(AcMode.COOL, 23, AcFanSpeed.TURBO)))
        assertEquals("01E2AE717011F0", last(state(AcMode.COOL, 23, AcFanSpeed.AUTO, swing = true)))
        assertEquals("0D", last(state(AcMode.AUTO, 23, AcFanSpeed.LOW)).substring(10, 12))
        assertEquals(
            listOf("02B20F000000C0", "01D20F00000000"),
            lsb(AcProtocolFamily.SAMSUNG, state(AcMode.COOL, 23, AcFanSpeed.AUTO).copy(power = false)).take(2),
        )
    }

    @Test
    fun toshibaDaikinPanasonicAndGreeMatchRecordedFrames() {
        // SmartIR 1260.
        assertEquals("F20D03FC0170410030", msb(AcProtocolFamily.TOSHIBA, state(AcMode.COOL, 24, AcFanSpeed.LOW))[0])
        assertEquals("F20D03FC0170020073", msb(AcProtocolFamily.TOSHIBA, state(AcMode.DRY, 24, AcFanSpeed.HIGH))[0])
        // Daikin 0xB is the night speed (SmartIR 1100 "quiet", 1101 "night"). Dry always sends C0 and automatic fan.
        fun daikin(mode: AcMode, fan: AcFanSpeed) = StatefulAcEncoder.buildDaikinBytes(state(mode, 24, fan))
        assertEquals(0x70, daikin(AcMode.COOL, AcFanSpeed.TURBO)[8])
        assertEquals(0xC0, daikin(AcMode.DRY, AcFanSpeed.HIGH)[6])
        assertEquals(0xA0, daikin(AcMode.DRY, AcFanSpeed.HIGH)[8])
        assertEquals(0x32, daikin(AcMode.FAN, AcFanSpeed.LOW)[6])
        // SmartIR 1021, with the louver swinging.
        assertEquals(
            "0220E00400312E80AF00000660000080000680",
            lsb(AcProtocolFamily.PANASONIC, state(AcMode.COOL, 23, AcFanSpeed.AUTO, swing = true))[1],
        )
        val still = StatefulAcEncoder.buildPanasonicFrames(state(AcMode.COOL, 23, AcFanSpeed.TURBO)).second
        assertEquals(0x73, still[8])
        // Gree dry runs at the low fan speed (SmartIR 1002).
        assertEquals(0x1A, StatefulAcEncoder.buildGreeBytes(state(AcMode.DRY, 23, AcFanSpeed.HIGH))[0])
    }

    @Test
    fun sharpMatchesTheRecordedAhXFrame() {
        // Flipper-IRDB Sharp_AH_X9VEW_AC.ir "POWER_ON": 26 °C cool, high fan, louver swinging.
        assertEquals(
            listOf("AA5ACF10CB1152000F8000E051"),
            lsb(AcProtocolFamily.SHARP, state(AcMode.COOL, 26, AcFanSpeed.HIGH, swing = true)),
        )
        // Every recorded Sharp remote keeps bit 3 of the louver byte set, and 7 is its top fan speed.
        val still = StatefulAcEncoder.buildSharpBytes(state(AcMode.COOL, 26, AcFanSpeed.TURBO))
        assertEquals(0x08, still[8])
        assertEquals(0x72, still[6])
    }

    @Test
    fun fourteenByte23Cb26FramesAreNotTreatedAsMitsubishi() {
        val tclFrame = "23CB2601002403070300008000C6"
        assertNull(StatefulAcEncoder.detectFamilyFromBaseHex("0E$tclFrame", "TCL"))
        assertNull(StatefulAcEncoder.detectFamilyFromBaseHex("0E$tclFrame", "Mitsubishi"))
        assertEquals(
            AcProtocolFamily.MITSUBISHI,
            StatefulAcEncoder.detectFamilyFromBaseHex("1223CB260100201805364000000000000000C8", "Mitsubishi"),
        )
    }

    @Test
    fun everyFrameEndsWithASpaceAndStaysUnderTheAndroidLimit() {
        for (family in AcProtocolFamily.entries) for (power in listOf(true, false)) {
            val p = StatefulAcEncoder.encode(family, AcState(power = power)).patternUs
            assertEquals(family.name, 0, p.size % 2)
            assertTrue(family.name, p.all { it > 0 } && p.sum() < 2_000_000)
        }
    }
}
