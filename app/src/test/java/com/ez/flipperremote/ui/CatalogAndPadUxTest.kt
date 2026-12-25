package com.ez.flipperremote.ui

import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.RemoteButtonGrouper
import com.ez.flipperremote.model.DeviceCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogAndPadUxTest {

    private fun parsed(name: String, cmd: String): IrSignal.Parsed = IrSignal.Parsed(
        name = name,
        protocol = "SAMSUNG32",
        address = "07 00 00 00",
        command = cmd,
    )

    private fun entry(
        brand: String,
        model: String,
        category: String = "TVs",
        sourceId: Int = 1,
    ): IrdbRemoteEntry = IrdbRemoteEntry(
        sourceId = sourceId,
        sourceName = "Mi Remote",
        category = category,
        brand = brand,
        model = model,
        path = "$category/$brand/$model.ir",
        buttons = listOf("Power"),
        totalButtonCount = 29,
        fingerprints = listOf("SAMSUNG32:07000000"),
    )

    @Test
    fun tvSlotsNeverDuplicateExitWhenHomeBackAndPlayPauseMissing() {
        val power = parsed("Power", "02 00 00 00")
        val exit = parsed("Exit", "2D 00 00 00")
        val chUp = parsed("Ch_next", "12 00 00 00")
        val chDown = parsed("Ch_prev", "10 00 00 00")
        val volUp = parsed("Vol_up", "07 00 00 00")
        val volDown = parsed("Vol_dn", "0B 00 00 00")

        val grouped = RemoteButtonGrouper.group(
            signals = listOf(power, exit, chUp, chDown, volUp, volDown),
            category = DeviceCategory.TV,
        )

        val slots = resolveTvSlots(grouped, extraCount = 0)
        val assigned = listOfNotNull(
            slots.primaryPower,
            slots.slot2,
            slots.slot3,
            slots.slot4,
            slots.slot5FallbackInfo,
            slots.slot6,
            slots.centerQuick,
            slots.bottomLeftFallbackExit,
            slots.mute,
        )
        assertEquals(assigned.size, assigned.toSet().size)
        assertEquals(exit, slots.slot4)
        assertNull(slots.slot6)
        assertNull(slots.centerQuick)
        assertNull(slots.bottomLeftFallbackExit)
    }

    @Test
    fun catalogPresetLabelCleansRawMiRemoteDumpIdsAndPreservesRealModels() {
        val dump = entry(brand = "Samsung", model = "125 xm 1 131", category = "TVs")
        assertTrue(CatalogPresetLabel.isRawDumpModel(dump.model))
        assertEquals("TV #1", CatalogPresetLabel.displayModel(dump, listOrdinal = 0))
        assertEquals("TV #131", CatalogPresetLabel.displayModel(dump))
        assertEquals("Samsung TV", CatalogPresetLabel.defaultSaveName(dump))

        val real = entry(brand = "Samsung", model = "AA00721A", category = "TVs", sourceId = 0)
        assertFalse(CatalogPresetLabel.isRawDumpModel(real.model))
        assertEquals("AA00721A", CatalogPresetLabel.displayModel(real, listOrdinal = 0))
        assertEquals("Samsung AA00721A", CatalogPresetLabel.defaultSaveName(real))
    }

    @Test
    fun iconForSignalUsesPauseIconAndAvoidsFastForwardSubstringFalsePositives() {
        assertEquals(AppIcons.Pause, iconForSignal("Pause"))
        assertEquals(AppIcons.PlayArrow, iconForSignal("Play"))
        assertEquals(AppIcons.PlayArrow, iconForSignal("Play_pause"))
        assertEquals(AppIcons.Equalizer, iconForSignal("Sound Effects"))
        assertEquals(AppIcons.FastForward, iconForSignal("FF"))
        assertEquals(AppIcons.FastForward, iconForSignal("Fast_Forward"))
        assertEquals(AppIcons.FastRewind, iconForSignal("REW"))
        assertEquals(AppIcons.RadioButtonChecked, iconForSignal("Preview"))
    }

    @Test
    fun tvMoreSheetOmitsSignalsAlreadyPlacedOnMainPad() {
        val power = parsed("Power", "02 00 00 00")
        val exit = parsed("Exit", "2D 00 00 00")
        val pause = parsed("Pause", "4A 00 00 00")
        val guide = parsed("Guide", "4F 00 00 00")
        val stop = parsed("Stop", "46 00 00 00")
        val chUp = parsed("Ch_next", "12 00 00 00")
        val chDown = parsed("Ch_prev", "10 00 00 00")
        val volUp = parsed("Vol_up", "07 00 00 00")
        val volDown = parsed("Vol_dn", "0B 00 00 00")
        val extra = parsed("Sound Effects", "99 00 00 00")

        val grouped = RemoteButtonGrouper.group(
            signals = listOf(power, exit, pause, guide, stop, chUp, chDown, volUp, volDown, extra),
            category = DeviceCategory.TV,
        )

        val extras = resolveTvExtras(grouped)
        val slots = resolveTvSlots(grouped, extraCount = extras.size)
        assertEquals(exit, slots.slot4)
        assertEquals(pause, slots.centerQuick)
        assertFalse("Exit already on main pad should not repeat in More", exit in extras)
        assertFalse("Pause already on main pad should not repeat in More", pause in extras)
        assertTrue("Unplaced Stop should appear in More", stop in extras)
        assertTrue("Unplaced Sound Effects should appear in More", extra in extras)
    }
}
