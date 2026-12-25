package com.ez.flipperremote

import com.ez.flipperremote.ir.IrEncodeResult
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.RemoteButtonGrouper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IrProtocolEncoderTest {
    @Test
    fun encodesAll14FlipperProtocolsToValidPositivePatterns() {
        val protocols = listOf(
            "NEC", "NECext", "NEC42", "NEC42ext",
            "Samsung32", "SIRC", "SIRC15", "SIRC20",
            "RC5", "RC5X", "RC6", "Kaseikyo", "Pioneer", "RCA",
        )
        for (proto in protocols) {
            val sig = IrSignal.Parsed(
                name = "Power",
                protocol = proto,
                address = "04 01 00 00",
                command = "08 02 00 00",
            )
            val result = IrProtocolEncoder.encode(sig)
            assertTrue("Expected success for $proto, got $result", result is IrEncodeResult.Success)
            val burst = (result as IrEncodeResult.Success).burst
            assertTrue("Carrier > 0 for $proto", burst.frequencyHz in 30_000..60_000)
            assertTrue("Pattern non-empty for $proto", burst.patternUs.size >= 16)
            assertTrue("All timings positive for $proto", burst.patternUs.all { it > 0 })
        }
    }

    @Test
    fun rc5ToggleFlipsWaveform() {
        val sig = IrSignal.Parsed("Power", "RC5", "00 00 00 00", "0C 00 00 00")
        val a = (IrProtocolEncoder.encode(sig, toggle = false) as IrEncodeResult.Success).burst.patternUs
        val b = (IrProtocolEncoder.encode(sig, toggle = true) as IrEncodeResult.Success).burst.patternUs
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun necProvidesRepeatFrameAndRawPadsOddCount() {
        val nec = IrSignal.Parsed("Vol_up", "NEC", "04 00 00 00", "02 00 00 00")
        val burst = (IrProtocolEncoder.encode(nec) as IrEncodeResult.Success).burst
        assertNotNull(burst.repeatPatternUs)
        assertEquals(9000, burst.repeatPatternUs!![0])

        val raw = IrSignal.Raw("Custom", "38000", "0.330000", "9000 4500 560")
        val rawBurst = (IrProtocolEncoder.encode(raw) as IrEncodeResult.Success).burst
        assertEquals(0, rawBurst.patternUs.size % 2)
    }

    @Test
    fun codecRoundTripsAndDeduplicatesAndGroupsButtons() {
        val signals = listOf(
            IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00"),
            IrSignal.Parsed("Power", "NEC", "04 00 00 00", "09 00 00 00"),
            IrSignal.Parsed("Vol_up", "NEC", "04 00 00 00", "02 00 00 00"),
            IrSignal.Parsed("Vol_dn", "NEC", "04 00 00 00", "03 00 00 00"),
            IrSignal.Parsed("Up", "NEC", "04 00 00 00", "40 00 00 00"),
            IrSignal.Parsed("Down", "NEC", "04 00 00 00", "41 00 00 00"),
            IrSignal.Parsed("Left", "NEC", "04 00 00 00", "07 00 00 00"),
            IrSignal.Parsed("Right", "NEC", "04 00 00 00", "06 00 00 00"),
            IrSignal.Parsed("Ok", "NEC", "04 00 00 00", "44 00 00 00"),
        )
        val serialized = IrFileCodec.serialize(signals, "Test remote")
        val parsed = IrFileCodec.parse(serialized)
        assertEquals(signals.size, parsed.size)
        assertEquals("Power_2", parsed[1].name)

        assertEquals("Power", IrPrimarySignalSelector.selectPrimary(parsed)?.name)
        val layout = RemoteButtonGrouper.group(parsed)
        assertEquals("Power", layout.power?.name)
        assertTrue(layout.hasRockers)
        assertTrue(layout.hasNavPad)
        assertEquals("Ok", layout.ok?.name)
    }

    @Test
    fun rcaSendsFlipperFieldsLsbFirstAt56KhzAndSamsung32RepeatsFullFrame() {
        val rca = IrSignal.Parsed("Power", "RCA", "0F 00 00 00", "54 00 00 00")
        val rcaBurst = (IrProtocolEncoder.encode(rca) as IrEncodeResult.Success).burst
        assertEquals(56_000, rcaBurst.frequencyHz)
        // Extract 24 bit spaces starting at index 3 (after 4000, 4000 preamble and first 500 mark)
        val decodedBits = (0 until 24).map { bitIdx ->
            val space = rcaBurst.patternUs[2 + bitIdx * 2 + 1]
            if (space == 2_000) 1 else 0
        }
        // Every RCA TV in Flipper-IRDB stores Power as 0F/54. On air that is the documented RCA code F2A0D5.
        val expectedBits = "F2A0D5".flatMap { d -> d.digitToInt(16).let { v -> (3 downTo 0).map { (v shr it) and 1 } } }
        assertEquals(expectedBits, decodedBits)

        val samsung = IrSignal.Parsed("Power", "Samsung32", "07 00 00 00", "02 00 00 00")
        val samsungBurst = (IrProtocolEncoder.encode(samsung) as IrEncodeResult.Success).burst
        assertNotNull(samsungBurst.repeatPatternUs)
        assertTrue(
            "Samsung32 repeatPatternUs must send full 32-bit frame",
            samsungBurst.patternUs.contentEquals(samsungBurst.repeatPatternUs!!),
        )
    }

    @Test
    fun parsesMalformedFilesWithoutLosingValidSignalsOrRescanning() {
        val messy = "\uFEFFFiletype: IR signals file\r\nno colon here\r\n: no key\r\n# name: comment\r\n" +
            "name: A:B\r\ntype: RAW\r\nfrequency: 38000\r\ndata: 9000 4500\r\ntrailing junk\r\n" +
            "name: Last\r\n type : parsed\r\nprotocol: NEC\r\naddress: 04 00 00 00\r\ncommand: 08 00 00 00\r\nno colon at end"
        assertEquals(
            listOf(
                IrSignal.Raw("A:B", "38000", "0.330000", "9000 4500"),
                IrSignal.Parsed("Last", "NEC", "04 00 00 00", "08 00 00 00"),
            ),
            IrFileCodec.parse(messy),
        )

        // Rescanning to the far colon from each of these lines would read about 10^11 characters.
        val junk = "x\n".repeat(400_000)
        val start = System.nanoTime()
        assertEquals(1, IrFileCodec.parse(junk + "name: P\ntype: raw\nfrequency: 38000\ndata: 1 2").size)
        assertTrue("Parsing must stay linear", System.nanoTime() - start < 2_000_000_000L)
    }

    @Test
    fun encodeRawCapsPulseAndTotalDurationAndSerializeSanitizesNewlines() {
        val hugePulse = IrProtocolEncoder.encodeRaw(38_000, "150000 500")
        assertTrue("Single pulse >100ms must be rejected", hugePulse is IrEncodeResult.InvalidSignal)

        val hugeTotal = IrProtocolEncoder.encodeRaw(38_000, List(5_000) { "500" }.joinToString(" "))
        assertTrue("A >2s burst without a frame gap must be rejected", hugeTotal is IrEncodeResult.InvalidSignal)

        // 5 frames of 500 ms: only the 3 whole frames that fit under 2 s are kept.
        val frame = "9000 4500 " + List(76) { "500" }.joinToString(" ") + " 560 447940"
        val trimmed = IrProtocolEncoder.encodeRaw(38_000, List(5) { frame }.joinToString(" ")) as IrEncodeResult.Success
        val frameSize = frame.split(" ").size
        assertEquals(0, trimmed.burst.patternUs.size % frameSize)
        assertTrue(trimmed.burst.patternUs.sum() <= 2_000_000)
        assertEquals(447_940, trimmed.burst.patternUs.last())
        assertTrue(IrProtocolEncoder.encodeRaw(38_000, "$frame ".repeat(5) + "bad") is IrEncodeResult.InvalidSignal)

        val longGap = IrProtocolEncoder.encodeRaw(38_000, "9000 4500 560 130000 9000 2250 560")
        assertTrue("Gaps over 100ms between frames are valid", longGap is IrEncodeResult.Success)

        val serialized = IrFileCodec.serialize(
            signals = listOf(IrSignal.Parsed("Power\nfake: bad\r\n", "NEC", "04 00 00 00", "08 00 00 00")),
            headerComment = "Line1\nname: Injected\rtype: parsed",
        )
        val parsed = IrFileCodec.parse(serialized)
        assertEquals(1, parsed.size)
        assertFalse(parsed.first().name.contains('\n'))
        assertFalse(parsed.first().name.contains('\r'))
    }
}
