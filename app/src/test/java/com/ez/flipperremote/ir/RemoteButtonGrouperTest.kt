package com.ez.flipperremote.ir

import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.ui.fanOrderedKeys
import com.ez.flipperremote.ui.formatRemoteKeyLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteButtonGrouperTest {
    private fun sig(name: String) = IrSignal.Parsed(name, "NEC", "00 00 00 00", "01 00 00 00")

    @Test
    fun samsungTvGroupsRockersDpadAndNumpadCleanly() {
        val signals = listOf(
            "POWER", "Source", "MUTE",
            "Up", "Down", "Left", "Right", "OK",
            "Menu", "Return", "Exit",
            "VOL+", "VOL-", "CH+", "CH-",
            "Smarthub", "Info",
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
        ).map(::sig)

        val grouped = RemoteButtonGrouper.group(signals, DeviceCategory.TV)

        assertEquals("POWER", grouped.power?.name)
        assertEquals("Source", grouped.source?.name)
        assertEquals("Menu", grouped.menu?.name)
        assertEquals("Smarthub", grouped.home?.name)
        assertEquals("Return", grouped.back?.name)
        assertEquals("Exit", grouped.exit?.name)
        assertEquals("MUTE", grouped.mute?.name)
        assertEquals("Info", grouped.info?.name)
        assertTrue(grouped.hasNavPad)
        assertEquals("OK", grouped.ok?.name)
        assertTrue("VOL+/VOL- must form a rocker", grouped.hasVolRocker)
        assertEquals("VOL+", grouped.volUp?.name)
        assertEquals("VOL-", grouped.volDown?.name)
        assertTrue("CH+/CH- must form a rocker", grouped.hasChRocker)
        assertEquals("CH+", grouped.chUp?.name)
        assertEquals("CH-", grouped.chDown?.name)
        assertTrue(grouped.hasNumpad)
        assertEquals(10, grouped.digits.size)
        assertTrue(grouped.remaining.isEmpty())
    }

    @Test
    fun fanKeepsPowerHeroAndSixFunctionKeysTogether() {
        val signals = listOf("Power", "Mode", "Timer", "Speed", "Cool", "Swing", "Ion").map(::sig)
        val grouped = RemoteButtonGrouper.group(signals, DeviceCategory.FAN)

        assertEquals("Power", grouped.power?.name)
        assertNull(grouped.source)
        assertNull(grouped.menu)
        assertFalse(grouped.hasNumpad)
        assertEquals(listOf("Mode", "Timer", "Speed", "Cool", "Swing", "Ion"), grouped.remaining.map { it.name })
    }

    @Test
    fun lightRemoteGroupsOnOffAndBrightnessRocker() {
        val signals = listOf("On", "Off", "Bright+", "Bright-", "Red", "Green", "Blue", "Warm").map(::sig)
        val grouped = RemoteButtonGrouper.group(signals, DeviceCategory.LIGHT)

        assertEquals("On", grouped.power?.name)
        assertEquals("Off", grouped.powerOff?.name)
        assertTrue(grouped.hasBrightRocker)
        assertNotNull(grouped.brightUp)
        assertNotNull(grouped.brightDown)
        assertEquals(listOf("Red", "Green", "Blue", "Warm"), grouped.remaining.map { it.name })
    }

    @Test
    fun igenixFanWithOffAndOnSpeedPreservesOffAndSelectsPowerSignal() {
        val signals = listOf("Off", "On_speed", "Timer", "Mode", "Osc").map(::sig)
        val grouped = RemoteButtonGrouper.group(signals, DeviceCategory.FAN)

        assertNull(grouped.power)
        assertEquals("Off", grouped.powerOff?.name)
        assertEquals("On_speed", IrPrimarySignalSelector.selectPowerSignal(signals)?.name)

        val ordered = fanOrderedKeys(grouped)
        assertEquals(listOf("On_speed", "Osc", "Mode", "Timer"), ordered.map { it.name })
        val renderedNames = (listOfNotNull(grouped.power ?: grouped.powerOff) + ordered).map { it.name }.toSet()
        assertEquals(signals.map { it.name }.toSet(), renderedNames)
    }

    @Test
    fun fanWithSpeedRockerAndSeparateOffKeepsOffReachableInKeypad() {
        val signals = listOf("Power", "Off", "Speed+", "Speed-", "Swing", "Timer").map(::sig)
        val grouped = RemoteButtonGrouper.group(signals, DeviceCategory.FAN)

        assertEquals("Power", grouped.power?.name)
        assertEquals("Off", grouped.powerOff?.name)
        assertTrue(grouped.hasSpeedRocker)

        val ordered = fanOrderedKeys(grouped)
        assertTrue("Off must remain reachable when speed rocker occupies the hero row", ordered.any { it.name == "Off" })
        val renderedNames = (
            listOfNotNull(grouped.power, grouped.speedUp, grouped.speedDown) + ordered
            ).map { it.name }.toSet()
        assertEquals(signals.map { it.name }.toSet(), renderedNames)
    }

    @Test
    fun selectPowerSignalFallsBackToOffWhenNoOnOrPowerExists() {
        val signals = listOf("Power_off", "Speed_Low", "Speed_Medium", "Speed_High").map(::sig)
        assertEquals("Power_off", IrPrimarySignalSelector.selectPowerSignal(signals)?.name)
    }

    @Test
    fun formatRemoteKeyLabelNormalizesUppercaseOffVariants() {
        assertEquals("Off", formatRemoteKeyLabel("OFF"))
        assertEquals("Off", formatRemoteKeyLabel("off"))
        assertEquals("Off", formatRemoteKeyLabel("Power_Off"))
        assertEquals("Off", formatRemoteKeyLabel("PWR_OFF"))
    }

    @Test
    fun normalizeKeyHandlesSpacedAndStandaloneMinusAndMediaBarIncludesSeekKeys() {
        assertEquals("vol_minus", IrPrimarySignalSelector.normalizeKey("VOL -"))
        assertEquals("vol_minus", IrPrimarySignalSelector.normalizeKey("VOL-"))
        assertEquals("minus", IrPrimarySignalSelector.normalizeKey("-"))
        assertEquals("power_off", IrPrimarySignalSelector.normalizeKey("Power-Off"))

        val groupedVol = RemoteButtonGrouper.group(listOf(sig("VOL +"), sig("VOL -")), DeviceCategory.TV)
        assertTrue(groupedVol.hasVolRocker)
        assertEquals("VOL +", groupedVol.volUp?.name)
        assertEquals("VOL -", groupedVol.volDown?.name)

        val seekOnly = RemoteButtonGrouper.group(listOf(sig("Rewind"), sig("Fast_Forward")), DeviceCategory.TV)
        assertTrue(seekOnly.hasMediaBar)
        assertEquals("Rewind", seekOnly.rewind?.name)
        assertEquals("Fast_Forward", seekOnly.fastForward?.name)

        val whitespacePower = listOf(sig("Menu"), sig("\n\u00A0Power"))
        assertEquals("\n\u00A0Power", IrPrimarySignalSelector.selectPowerSignal(whitespacePower)?.name)
    }
}
