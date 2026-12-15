package com.ez.flipperremote.widget

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickIrWidgetSelectorTest {
    @Test
    fun resolvesCompactWideStackedAndTallGridModes() {
        assertEquals(WidgetLayoutMode(columns = 1, rows = 1), QuickWidgetSelector.resolveLayoutMode(120, 56))
        assertEquals(WidgetLayoutMode(columns = 2, rows = 1), QuickWidgetSelector.resolveLayoutMode(250, 56))
        assertEquals(WidgetLayoutMode(columns = 1, rows = 2), QuickWidgetSelector.resolveLayoutMode(120, 110))
        assertEquals(WidgetLayoutMode(columns = 2, rows = 2), QuickWidgetSelector.resolveLayoutMode(250, 110))
        assertEquals(WidgetLayoutMode(columns = 1, rows = 3), QuickWidgetSelector.resolveLayoutMode(120, 175))
        assertEquals(WidgetLayoutMode(columns = 2, rows = 3), QuickWidgetSelector.resolveLayoutMode(250, 175))
    }

    @Test
    fun selectsPinnedIrNfcAndRfidItemsSortedByDisplayTitle() {
        val items = listOf(
            SavedItem("nfc/office.nfc", ItemKind.NFC, "Office", "office.nfc", "/tmp/office.nfc", isPinned = true, category = DeviceCategory.NFC),
            SavedItem("nfc/unpinned.nfc", ItemKind.NFC, "Lobby", "unpinned.nfc", "/tmp/lobby.nfc", isPinned = false, category = DeviceCategory.NFC),
            SavedItem("lfrfid/badge.rfid", ItemKind.RFID, "Badge", "badge.rfid", "/tmp/badge.rfid", isPinned = true, category = DeviceCategory.FLIPPER_KEYS),
            SavedItem("subghz/gate.sub", ItemKind.SUB_GHZ, "Garage", "gate.sub", "/tmp/gate.sub", isPinned = true, category = DeviceCategory.FLIPPER_KEYS),
            SavedItem("infrared/TCL_TV.ir", ItemKind.IR, "TCL_TV", "TCL_TV.ir", "/tmp/tcl.ir", isPinned = false, category = DeviceCategory.TV, hasPowerSignal = true),
            SavedItem("infrared/Samsung.ir", ItemKind.IR, "Samsung", "Samsung.ir", "/tmp/s.ir", isPinned = true, category = DeviceCategory.TV, hasPowerSignal = true),
            SavedItem("infrared/Daikin_AC.ir", ItemKind.IR, "Daikin_AC", "Daikin_AC.ir", "/tmp/d.ir", isPinned = true, category = DeviceCategory.AC, hasPowerSignal = true, acFamily = AcProtocolFamily.DAIKIN),
        )
        val picked = QuickWidgetSelector.selectPinnedTargets(items, 6)
        assertEquals(listOf("Badge", "Daikin_AC", "Office", "Samsung"), picked.map { it.title })
    }

    @Test
    fun selectsPinnedWidgetTargetsIncludingMergedSubGhzFobs() {
        val items = listOf(
            SavedItem("nfc/office.nfc", ItemKind.NFC, "Office", "office.nfc", "/tmp/office.nfc", isPinned = true, category = DeviceCategory.NFC),
            SavedItem("lfrfid/badge.rfid", ItemKind.RFID, "Badge", "badge.rfid", "/tmp/badge.rfid", isPinned = true, category = DeviceCategory.FLIPPER_KEYS),
            SavedItem("subghz/Garage_up.sub", ItemKind.SUB_GHZ, "Garage_up", "Garage_up.sub", "/tmp/u.sub", isPinned = true, category = DeviceCategory.FLIPPER_KEYS),
            SavedItem("subghz/Garage_down.sub", ItemKind.SUB_GHZ, "Garage_down", "Garage_down.sub", "/tmp/d.sub", isPinned = true, category = DeviceCategory.FLIPPER_KEYS),
            SavedItem("infrared/Daikin_AC.ir", ItemKind.IR, "Daikin_AC", "Daikin_AC.ir", "/tmp/ac.ir", isPinned = true, category = DeviceCategory.AC, hasPowerSignal = true, acFamily = AcProtocolFamily.DAIKIN),
        )
        val picked = QuickWidgetSelector.selectPinnedWidgetTargets(items = items, maxCount = 6)
        assertEquals(listOf("Badge", "Daikin", "Garage", "Office"), picked.map { it.sortTitle })
        assertEquals(true, picked[2] is QuickWidgetTarget.SubGhzFob)
    }

    @Test
    fun pendingIntentRequestCodesArePartitionedBetweenQuickAndPadWidgets() {
        val quickOpenCodes = (0..50).flatMap { wid ->
            (0..5).map { slot -> QuickIrWidgetProvider.openSlotRequestCode(wid, slot) }
        }.toSet()
        val padOpenCodes = (0..50).map { wid ->
            RemotePadWidgetProvider.openRemoteRequestCode(wid)
        }.toSet()
        val padPinCodes = (0..50).map { idx ->
            RemotePadWidgetProvider.pinCallbackRequestCode("token-$idx")
        }.toSet()
        assertEquals(0, quickOpenCodes.intersect(padOpenCodes).size)
        assertEquals(0, quickOpenCodes.intersect(padPinCodes).size)
        assertEquals(0, padOpenCodes.intersect(padPinCodes).size)
        assertEquals("flipper_remote_ui_prefs", QuickIrWidgetProvider.UI_PREFS_NAME)
        assertEquals("nfc_keep_iso_dep_sak", QuickIrWidgetProvider.KEY_NFC_KEEP_ISO_DEP_SAK)
    }
}
