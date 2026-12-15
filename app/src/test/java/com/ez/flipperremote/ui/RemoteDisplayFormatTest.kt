package com.ez.flipperremote.ui

import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcCapabilities
import com.ez.flipperremote.nfc.PhoneNfcState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDisplayFormatTest {
    @Test
    fun cleansUnderscoresAndRedundantCategorySuffix() {
        assertEquals("TCL", RemoteDisplayFormat.displayTitle("TCL_TV", DeviceCategory.TV))
        assertEquals("Aikibi Tower", RemoteDisplayFormat.displayTitle("Aikibi_Tower_AC", DeviceCategory.AC))
        assertEquals("Daikin", RemoteDisplayFormat.displayTitle("Daikin_AC", DeviceCategory.AC))
        assertEquals("Samsung", RemoteDisplayFormat.displayTitle("Samsung", DeviceCategory.TV))
        assertEquals("AC", RemoteDisplayFormat.displayTitle("AC", DeviceCategory.AC))
    }

    @Test
    fun deduplicatesAcMetaAndSurfacesLiveState() {
        val daikin = SavedItem(
            id = "infrared/Daikin_AC.ir",
            kind = ItemKind.IR,
            title = "Daikin_AC",
            fileName = "Daikin_AC.ir",
            absolutePath = "/tmp/Daikin_AC.ir",
            room = "Bedroom",
            category = DeviceCategory.AC,
            subtitleDetail = "Stateful AC · Daikin",
            hasPowerSignal = true,
            acFamily = AcProtocolFamily.DAIKIN,
            lastAcState = PersistedAcState(power = true, tempC = 24, mode = AcMode.COOL.name),
        )
        val meta = RemoteDisplayFormat.buildItemMeta(daikin)
        assertEquals("Bedroom · Cool 24°", meta.plainText())
        assertTrue(meta.liveIsOrange)

        val aikibi = daikin.copy(
            title = "Aikibi_Tower_AC",
            room = null,
            acFamily = AcProtocolFamily.AUX,
            lastAcState = PersistedAcState(power = false, tempC = 24),
        )
        val aikibiMeta = RemoteDisplayFormat.buildItemMeta(aikibi)
        assertEquals("Off", aikibiMeta.plainText())
        assertFalse(aikibiMeta.liveIsOrange)

        val untouchedAc = aikibi.copy(lastAcState = null)
        val untouchedMeta = RemoteDisplayFormat.buildItemMeta(untouchedAc)
        assertEquals("Off", untouchedMeta.plainText())
        assertFalse(untouchedMeta.liveIsOrange)
    }

    @Test
    fun omitsButtonCountNoiseForPlainTvWithoutRoom() {
        val tv = SavedItem(
            id = "infrared/TCL_TV.ir",
            kind = ItemKind.IR,
            title = "TCL_TV",
            fileName = "TCL_TV.ir",
            absolutePath = "/tmp/TCL_TV.ir",
            category = DeviceCategory.TV,
            subtitleDetail = "93 buttons",
            buttonCount = 93,
            hasPowerSignal = true,
        )
        val meta = RemoteDisplayFormat.buildItemMeta(tv)
        assertTrue(meta.isEmpty)
    }

    @Test
    fun buildsCategoryAndAlphaScrollAnchors() {
        val (catAnchors, catTotal) = SectionScrollMath.buildCategoryAnchors(
            pinnedEntryCount = 3,
            pinnedRowCount = 2,
            categorySections = listOf(
                DeviceCategory.TV to 2,
                DeviceCategory.AC to 7,
                DeviceCategory.NFC to 1,
                DeviceCategory.FLIPPER_KEYS to 3,
            ),
        )
        // Pinned: 0..2 (3), TV: 3..5 (3), AC: 6..13 (8), NFC: 14..15 (2), Flipper: 16..19 (4) => 20
        assertEquals(20, catTotal)
        assertEquals(listOf("Pinned", "TV", "AC", "NFC", "Flipper"), catAnchors.map { it.label })
        assertEquals(listOf(0, 3, 6, 14, 16), catAnchors.map { it.startIndex })
        assertEquals("AC", SectionScrollMath.sectionForItemIndex(catAnchors, 13)?.label)
        assertEquals("Flipper", SectionScrollMath.sectionForItemIndex(catAnchors, 19)?.label)

        assertEquals("A", SectionScrollMath.alphaBucket("Aikibi Tower"))
        assertEquals("D", SectionScrollMath.alphaBucket(" daikin"))
        assertEquals("#", SectionScrollMath.alphaBucket("3M Fan"))
        assertEquals("#", SectionScrollMath.alphaBucket(""))

        val (alphaAnchors, alphaTotal) = SectionScrollMath.buildAlphaAnchors(
            pinnedEntryCount = 2,
            pinnedRowCount = 1,
            letterSections = listOf("A" to 2, "M" to 3, "#" to 1),
        )
        // Pinned: 0..1 (2), A: 2..4 (3), M: 5..8 (4), #: 9..10 (2) => 11
        assertEquals(11, alphaTotal)
        assertEquals(listOf("★", "A", "M", "#"), alphaAnchors.map { it.railKey })
        assertEquals(listOf(0, 2, 5, 9), alphaAnchors.map { it.startIndex })

        assertEquals(0, SectionScrollMath.slotIndexForOffset(-10f, 200f, 5))
        assertEquals(2, SectionScrollMath.slotIndexForOffset(100f, 200f, 5))
        assertEquals(4, SectionScrollMath.slotIndexForOffset(250f, 200f, 5))

        // Short trailing sections keep the tapped slot instead of snapping back when scroll clamps.
        assertEquals(
            4,
            SectionScrollMath.activeSlotIndex(
                anchors = catAnchors,
                firstVisibleItemIndex = 12,
                canScrollForward = false,
                pinnedSelectionIndex = 4,
            ),
        )
        assertEquals(
            3,
            SectionScrollMath.activeSlotIndex(
                anchors = catAnchors,
                firstVisibleItemIndex = 12,
                canScrollForward = false,
                pinnedSelectionIndex = 3,
            ),
        )
        assertEquals(
            4,
            SectionScrollMath.activeSlotIndex(
                anchors = catAnchors,
                firstVisibleItemIndex = 12,
                canScrollForward = false,
                pinnedSelectionIndex = null,
            ),
        )
        assertEquals(
            2,
            SectionScrollMath.activeSlotIndex(
                anchors = catAnchors,
                firstVisibleItemIndex = 12,
                canScrollForward = true,
                pinnedSelectionIndex = null,
            ),
        )

        assertEquals(DeviceListNavMode.ICON_RAIL, DeviceListNavMode.fromStored(null))
        assertEquals(DeviceListNavMode.AZ_INDEX, DeviceListNavMode.fromStored("AZ_INDEX"))
        assertEquals(DeviceListNavMode.ICON_RAIL, DeviceListNavMode.fromStored("HEADER_JUMP"))
        assertEquals(DeviceListNavMode.OFF, DeviceListNavMode.fromStored("OFF"))
        assertEquals(DeviceListNavMode.ICON_RAIL, DeviceListNavMode.fromStored("UNKNOWN"))

        assertEquals(listOf("Top", "Bottom"), DeviceDockPosition.entries.map { it.label })
        assertEquals(listOf("Top", "Bottom"), DeviceListAnchor.entries.map { it.label })
        assertEquals(DeviceDockPosition.BOTTOM, DeviceDockPosition.fromStored(null))
        assertEquals(DeviceDockPosition.TOP, DeviceDockPosition.fromStored("TOP"))
        assertEquals(DeviceDockPosition.BOTTOM, DeviceDockPosition.fromStored("UNKNOWN"))

        assertEquals(DeviceListAnchor.TOP, DeviceListAnchor.fromStored(null))
        assertEquals(DeviceListAnchor.BOTTOM, DeviceListAnchor.fromStored("BOTTOM"))
        assertEquals(DeviceListAnchor.TOP, DeviceListAnchor.fromStored("UNKNOWN"))
    }

    @Test
    fun keepsPinnedItemsInNormalCategoryAndAlphaSections() {
        val entries = listOf(
            RemoteListEntry.Single(
                SavedItem(
                    id = "infrared/Samsung_TV.ir",
                    kind = ItemKind.IR,
                    title = "Samsung_TV",
                    fileName = "Samsung_TV.ir",
                    absolutePath = "/tmp/Samsung_TV.ir",
                    category = DeviceCategory.TV,
                    isPinned = true,
                ),
            ),
            RemoteListEntry.Single(
                SavedItem(
                    id = "infrared/LG_TV.ir",
                    kind = ItemKind.IR,
                    title = "LG_TV",
                    fileName = "LG_TV.ir",
                    absolutePath = "/tmp/LG_TV.ir",
                    category = DeviceCategory.TV,
                    isPinned = false,
                ),
            ),
            RemoteListEntry.Single(
                SavedItem(
                    id = "infrared/Daikin_AC.ir",
                    kind = ItemKind.IR,
                    title = "Daikin_AC",
                    fileName = "Daikin_AC.ir",
                    absolutePath = "/tmp/Daikin_AC.ir",
                    category = DeviceCategory.AC,
                    isPinned = true,
                ),
            ),
        )

        val catLayout = buildRemoteListLayout(
            filtered = entries,
            isUnfilteredHome = true,
            navMode = DeviceListNavMode.ICON_RAIL,
        )
        assertEquals(listOf("Daikin", "Samsung"), catLayout.pinnedEntries.map { it.sortTitle })
        assertEquals(1, catLayout.pinnedRows.size)
        assertEquals(listOf("TV", "AC"), catLayout.groupedSections.map { it.title })
        assertEquals(listOf("LG", "Samsung"), catLayout.groupedSections[0].entries.map { it.sortTitle })
        assertEquals(listOf("Daikin"), catLayout.groupedSections[1].entries.map { it.sortTitle })
        assertEquals(listOf("Pinned", "TV", "AC"), catLayout.scrollAnchors.map { it.label })
        assertEquals(listOf(2, 2, 1), catLayout.scrollAnchors.map { it.itemCount })
        assertEquals(listOf(0, 2, 5), catLayout.scrollAnchors.map { it.startIndex })

        val alphaLayout = buildRemoteListLayout(
            filtered = entries,
            isUnfilteredHome = true,
            navMode = DeviceListNavMode.AZ_INDEX,
        )
        assertEquals(listOf("Daikin", "Samsung"), alphaLayout.pinnedEntries.map { it.sortTitle })
        assertEquals(listOf("D", "L", "S"), alphaLayout.groupedSections.map { it.title })
        assertEquals(listOf("Daikin"), alphaLayout.groupedSections[0].entries.map { it.sortTitle })
        assertEquals(listOf("Samsung"), alphaLayout.groupedSections[2].entries.map { it.sortTitle })
        assertEquals(listOf("★", "D", "L", "S"), alphaLayout.scrollAnchors.map { it.railKey })

        val searchLayout = buildRemoteListLayout(
            filtered = entries,
            isUnfilteredHome = false,
            navMode = DeviceListNavMode.ICON_RAIL,
        )
        assertTrue(searchLayout.pinnedEntries.isEmpty())
        assertEquals(listOf("TV", "AC"), searchLayout.groupedSections.map { it.title })
        assertEquals(listOf("Samsung", "LG"), searchLayout.groupedSections[0].entries.map { it.sortTitle })
    }
}
