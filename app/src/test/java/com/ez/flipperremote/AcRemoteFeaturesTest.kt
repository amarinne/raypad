package com.ez.flipperremote

import com.ez.flipperremote.ac.AcCapabilities
import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.model.ItemMeta
import com.ez.flipperremote.model.PersistedAcState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class AcRemoteFeaturesTest {
    private val cool24 = AcState(power = true, mode = AcMode.COOL, tempC = 24, fan = AcFanSpeed.MEDIUM)

    /**
     * CRC32 of every basic state per family, so an accidental frame change fails here.
     * [AcRecordedFramesTest] ties the frames to recordings; update a digest only together with a vector there.
     */
    private val legacyDigests = mapOf(
        AcProtocolFamily.AUX to "1e756450",
        AcProtocolFamily.COOLIX to "9308e80a",
        AcProtocolFamily.DAIKIN to "3b3a00d5",
        AcProtocolFamily.GREE to "e40b862a",
        AcProtocolFamily.LG to "4b7f277",
        AcProtocolFamily.MIDEA to "9c213624",
        AcProtocolFamily.MITSUBISHI to "a4f2c2f1",
        AcProtocolFamily.PANASONIC to "e9532d2",
        AcProtocolFamily.SAMSUNG to "6bbe4ed6",
        AcProtocolFamily.SHARP to "4367aeac",
        AcProtocolFamily.TOSHIBA to "75e161a3",
    )

    @Test
    fun defaultFeatureFieldsKeepEveryLegacyFrameByteIdentical() {
        for (family in AcProtocolFamily.entries) {
            val crc = CRC32()
            for (power in listOf(true, false)) for (mode in AcMode.entries) for (fan in AcFanSpeed.entries)
                for (swing in listOf(false, true)) for (t in (family.minTempC - 1)..(family.maxTempC + 1)) {
                    val p = StatefulAcEncoder.encode(family, AcState(power, mode, t, fan, swing)).patternUs
                    for (v in p) {
                        crc.update(v ushr 8 and 0xFF)
                        crc.update(v and 0xFF)
                    }
                    crc.update(0xFE)
                }
            assertEquals(family.name, legacyDigests.getValue(family), java.lang.Long.toHexString(crc.value))
        }
    }

    @Test
    fun capabilityMatrixMatchesWhatEachFamilyEncodes() {
        val features: List<Pair<String, Pair<(AcCapabilities) -> Boolean, (AcState) -> AcState>>> = listOf(
            "halfDegree" to ({ c: AcCapabilities -> c.halfDegree } to { s: AcState -> s.copy(tempHalf = true) }),
            "swingV" to ({ c: AcCapabilities -> c.swingV } to { s: AcState -> s.copy(swing = true) }),
            "swingH" to ({ c: AcCapabilities -> c.swingH } to { s: AcState -> s.copy(swingH = true) }),
            "powerful" to ({ c: AcCapabilities -> c.powerful } to { s: AcState -> s.copy(powerful = true) }),
            "eco" to ({ c: AcCapabilities -> c.eco } to { s: AcState -> s.copy(eco = true) }),
            "quiet" to ({ c: AcCapabilities -> c.quiet } to { s: AcState -> s.copy(quiet = true) }),
            "comfort" to ({ c: AcCapabilities -> c.comfort } to { s: AcState -> s.copy(comfort = true) }),
            "sensor" to ({ c: AcCapabilities -> c.sensor } to { s: AcState -> s.copy(sensor = true) }),
            "sleep" to ({ c: AcCapabilities -> c.sleep } to { s: AcState -> s.copy(sleep = true) }),
            "light" to ({ c: AcCapabilities -> c.light } to { s: AcState -> s.copy(light = false) }),
            "onTimer" to ({ c: AcCapabilities -> c.onTimer } to { s: AcState -> s.copy(onTimerHours = 2) }),
            "offTimer" to ({ c: AcCapabilities -> c.offTimer } to { s: AcState -> s.copy(offTimerHours = 2) }),
            "fanSpeed" to ({ c: AcCapabilities -> c.fanSpeed } to { s: AcState -> s.copy(fan = AcFanSpeed.HIGH) }),
        )
        for (family in AcProtocolFamily.entries) {
            val base = StatefulAcEncoder.encode(family, cool24).patternUs
            for ((name, spec) in features) {
                val (supported, apply) = spec
                val next = apply(cool24)
                val frameChanged = !StatefulAcEncoder.encode(family, next).patternUs.contentEquals(base)
                val toggle = StatefulAcEncoder.toggleCommandCode(family, cool24, next)
                val sendsSomething = frameChanged || toggle != null
                assertEquals("${family.name}.$name", supported(family.capabilities), sendsSomething)
            }
        }
    }

    @Test
    fun daikinFeatureBitsLandInArcFrames() {
        val frame1Off = StatefulAcEncoder.buildDaikinFrame1(cool24)
        assertEquals(listOf(0x11, 0xDA, 0x27, 0x00, 0xC5, 0x00, 0x00, 0xD7), frame1Off.toList())
        val frame1Comfort = StatefulAcEncoder.buildDaikinFrame1(cool24.copy(comfort = true))
        assertEquals(listOf(0x11, 0xDA, 0x27, 0x00, 0xC5, 0x00, 0x10, 0xE7), frame1Comfort.toList())

        val base = StatefulAcEncoder.buildDaikinBytes(cool24)
        assertEquals(0x30, base[6])
        assertEquals(0x00, base[9])
        assertEquals(0x00, base[13])
        assertEquals(0xC1, base[15])
        assertEquals(0x80, base[16])

        assertEquals(0x31, StatefulAcEncoder.buildDaikinBytes(cool24.copy(tempHalf = true))[6])
        assertEquals(0x0F, StatefulAcEncoder.buildDaikinBytes(cool24.copy(swingH = true))[9])
        assertEquals(0x01, StatefulAcEncoder.buildDaikinBytes(cool24.copy(powerful = true))[13])
        assertEquals(0x20, StatefulAcEncoder.buildDaikinBytes(cool24.copy(quiet = true))[13])
        assertEquals(0x82, StatefulAcEncoder.buildDaikinBytes(cool24.copy(sensor = true))[16])
        assertEquals(0x84, StatefulAcEncoder.buildDaikinBytes(cool24.copy(eco = true))[16])
        assertEquals(0x86, StatefulAcEncoder.buildDaikinBytes(cool24.copy(sensor = true, eco = true))[16])

        // On timer 2h = 120 min = 0x078: enable bit 0x02 in byte 5, minutes in byte 10 + byte 11 low nibble.
        val onTimer = StatefulAcEncoder.buildDaikinBytes(cool24.copy(onTimerHours = 2))
        assertEquals(0x3B, onTimer[5])
        assertEquals(0x78, onTimer[10])
        assertEquals(0x00, onTimer[11])
        assertEquals(0x60, onTimer[12])
        assertEquals(onTimer.take(18).sum() and 0xFF, onTimer[18])

        // Off timer 2h = 120 min = 0x078: enable bit 0x04 in byte 5, 12-bit minutes in byte 11 high nibble + byte 12.
        val offTimer = StatefulAcEncoder.buildDaikinBytes(cool24.copy(offTimerHours = 2))
        assertEquals(0x3D, offTimer[5])
        assertEquals(0x00, offTimer[10])
        assertEquals(0x86, offTimer[11])
        assertEquals(0x07, offTimer[12])
        assertEquals(offTimer.take(18).sum() and 0xFF, offTimer[18])

        // Half-degree stepping and clamping.
        val steppedUp = cool24.stepTemp(1, 18, 30, halfDegree = true)
        assertEquals(24, steppedUp.tempC)
        assertTrue(steppedUp.tempHalf)
        val steppedAgain = steppedUp.stepTemp(1, 18, 30, halfDegree = true)
        assertEquals(25, steppedAgain.tempC)
        assertFalse(steppedAgain.tempHalf)
        val atMax = AcState(tempC = 30, tempHalf = true).clampedFor(AcProtocolFamily.DAIKIN)
        assertEquals(30, atMax.tempC)
        assertFalse(atMax.tempHalf)
    }

    @Test
    fun auxGreePanasonicSamsungFeatureBits() {
        val aux = StatefulAcEncoder.buildAuxBytes(cool24.copy(swingH = true, powerful = true))
        assertEquals(0x00, aux[2])
        assertEquals(0x40, aux[5])
        assertEquals(aux.take(12).sum() and 0xFF, aux[12])

        val gree = StatefulAcEncoder.buildGreeBytes(cool24.copy(sleep = true, powerful = true, offTimerHours = 4, swing = true))
        assertEquals(0x80, gree[0] and 0x80)
        assertEquals(0x80 or (24 - 16), gree[1])
        assertEquals(0x04 or 0x10 or 0x20, gree[2])
        assertEquals(0x01, gree[4])
        assertEquals(0x00, StatefulAcEncoder.buildGreeBytes(cool24.copy(light = false))[2] and 0x20)

        val (_, pana) = StatefulAcEncoder.buildPanasonicFrames(cool24.copy(swingH = true, powerful = true))
        assertEquals(0x0D, pana[9])
        assertEquals(0x20, pana[13])
        assertEquals(pana.take(18).sum() and 0xFF, pana[18])
        val (_, panaQuiet) = StatefulAcEncoder.buildPanasonicFrames(cool24.copy(quiet = true))
        assertEquals(0x01, panaQuiet[13])

        val samsungDark = StatefulAcEncoder.buildSamsungSections(cool24.copy(light = false))[1]
        assertEquals(0x61, samsungDark[3])
    }

    @Test
    fun coolixAndLgFeatureKeysSendToggleCommands() {
        assertEquals(0xB26BE0, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(swing = true)))
        assertEquals(0xB5F5A2, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(powerful = true)))
        assertEquals(0xB2E003, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(sleep = true)))
        assertEquals(0xB5F5A5, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(light = false)))
        assertEquals(0x8810001, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.LG, cool24, cool24.copy(swing = true)))
        assertEquals(0x881316B, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.LG, cool24, cool24.copy(swingH = true)))
        assertEquals(
            0x881317C,
            StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.LG, cool24.copy(swingH = true), cool24),
        )
        assertEquals(0x88C00A6, StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.LG, cool24, cool24.copy(light = false)))

        // Temperature, mode, power, and multi-feature transitions always send the full state frame.
        assertNull(StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(tempC = 25)))
        assertNull(StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(power = false)))
        assertNull(StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.COOLIX, cool24, cool24.copy(swing = true, light = false)))
        assertNull(StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.LG, cool24, cool24.copy(swing = true, swingH = true)))
        assertNull(StatefulAcEncoder.toggleCommandCode(AcProtocolFamily.DAIKIN, cool24, cool24.copy(swing = true)))
        assertArrayEquals(
            StatefulAcEncoder.encode(AcProtocolFamily.COOLIX, cool24.copy(tempC = 25)).patternUs,
            StatefulAcEncoder.encodeTransition(AcProtocolFamily.COOLIX, cool24, cool24.copy(tempC = 25)).patternUs,
        )
        val swingBurst = StatefulAcEncoder.encodeTransition(AcProtocolFamily.COOLIX, cool24, cool24.copy(swing = true))
        assertFalse(swingBurst.patternUs.contentEquals(StatefulAcEncoder.encode(AcProtocolFamily.COOLIX, cool24).patternUs))
        assertTrue(swingBurst.patternUs.all { it > 0 })
    }

    @Test
    fun powerToggleAndFamilySwitchDropTransientFeatures() {
        val busy = cool24.copy(powerful = true, onTimerHours = 2, offTimerHours = 4, sleep = true)
        val off = busy.withPowerToggled()
        assertFalse(off.power)
        assertFalse(off.powerful)
        assertEquals(0, off.onTimerHours)
        assertEquals(0, off.offTimerHours)
        assertTrue(off.sleep)

        val limited = cool24.copy(tempHalf = true, swingH = true, eco = true, comfort = true, sensor = true, onTimerHours = 2, offTimerHours = 2, light = false)
            .limitedTo(AcProtocolFamily.MIDEA.capabilities)
        assertEquals(cool24, limited)

        val catalogLimited = cool24.copy(fan = AcFanSpeed.HIGH, swing = true).limitedTo(AcCapabilities.CATALOG)
        assertEquals(AcFanSpeed.AUTO, catalogLimited.fan)
        assertFalse(catalogLimited.swing)

        // Daikin timer hours are clamped to 0..24
        val clampedHigh = StatefulAcEncoder.buildDaikinBytes(cool24.copy(onTimerHours = 99, offTimerHours = 50))
        // 24h = 1440 min = 0x5A0
        assertEquals(0xA0, clampedHigh[10])
        assertEquals(0x05, clampedHigh[11])
        assertEquals(0x5A, clampedHigh[12])
        val clampedNeg = StatefulAcEncoder.buildDaikinBytes(cool24.copy(onTimerHours = -3, offTimerHours = -1))
        assertEquals(0x00, clampedNeg[5] and 0x06)
        assertEquals(0x00, clampedNeg[10])
        assertEquals(0x06, clampedNeg[11])
        assertEquals(0x60, clampedNeg[12])
    }

    @Test
    fun persistedAcStateReadsOldLibraryMetaAndRoundTrips() {
        val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = false
            encodeDefaults = false
        }
        val legacy = """{"lastAcState":{"power":true,"tempC":21,"mode":"COOL","fan":"MEDIUM","swing":true}}"""
        val restored = json.decodeFromString(ItemMeta.serializer(), legacy).lastAcState
        assertNotNull(restored)
        assertEquals(
            AcState(power = true, mode = AcMode.COOL, tempC = 21, fan = AcFanSpeed.MEDIUM, swing = true),
            restored!!.toAcState(),
        )

        val full = cool24.copy(
            tempHalf = true, swing = true, swingH = true, eco = true, quiet = true,
            comfort = true, sensor = true, sleep = true, light = false, onTimerHours = 2, offTimerHours = 6,
        )
        val encoded = json.encodeToString(PersistedAcState.serializer(), PersistedAcState.from(full))
        assertTrue(encoded.contains("\"swing\":true"))
        assertEquals(full, json.decodeFromString(PersistedAcState.serializer(), encoded).toAcState())
    }
}
