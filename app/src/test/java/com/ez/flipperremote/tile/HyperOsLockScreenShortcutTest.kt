package com.ez.flipperremote.tile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperOsLockScreenShortcutTest {
    private val stockList =
        "com.android.contacts/com.android.contacts.activities.PeopleActivity," +
            "com.miui.calculator/com.miui.calculator.cal.CalculatorActivity," +
            "com.miui.notes/com.miui.notes.ui.NotesListActivity"

    @Test
    fun formatEntryExpandsLeadingDotToFullClassName() {
        assertEquals(
            "com.ez.flipperremote/com.ez.flipperremote.LauncherFlipper",
            HyperOsLockScreenShortcut.formatEntry("com.ez.flipperremote", ".LauncherFlipper"),
        )
        assertEquals(
            "com.ez.flipperremote/com.ez.flipperremote.LauncherRemote",
            HyperOsLockScreenShortcut.formatEntry("com.ez.flipperremote", "com.ez.flipperremote.LauncherRemote"),
        )
    }

    @Test
    fun upsertPrependsWhenAbsentAndReplacesInPlaceWhenIconChanges() {
        val pinned = HyperOsLockScreenShortcut.upsertPackageEntry(
            raw = stockList,
            packageName = "com.ez.flipperremote",
            className = ".LauncherFlipper",
        )
        assertTrue(HyperOsLockScreenShortcut.isPackagePinned(pinned, "com.ez.flipperremote"))
        assertEquals(
            "com.ez.flipperremote/com.ez.flipperremote.LauncherFlipper",
            HyperOsLockScreenShortcut.parseEntries(pinned).first(),
        )

        // Simulate entry in the middle and verify switching app icon preserves position.
        val middle = "com.android.contacts/com.android.contacts.activities.PeopleActivity," +
            "com.ez.flipperremote/com.ez.flipperremote.LauncherFlipper," +
            "com.miui.notes/com.miui.notes.ui.NotesListActivity"
        val updated = HyperOsLockScreenShortcut.upsertPackageEntry(
            raw = middle,
            packageName = "com.ez.flipperremote",
            className = ".LauncherTv",
        )
        assertEquals(
            listOf(
                "com.android.contacts/com.android.contacts.activities.PeopleActivity",
                "com.ez.flipperremote/com.ez.flipperremote.LauncherTv",
                "com.miui.notes/com.miui.notes.ui.NotesListActivity",
            ),
            HyperOsLockScreenShortcut.parseEntries(updated),
        )
    }

    @Test
    fun removeRestoresExactStockEntries() {
        val pinned = HyperOsLockScreenShortcut.upsertPackageEntry(
            raw = stockList,
            packageName = "com.ez.flipperremote",
            className = ".LauncherRemote",
        )
        val restored = HyperOsLockScreenShortcut.removePackageEntry(pinned, "com.ez.flipperremote")
        assertEquals(stockList, restored)
        assertFalse(HyperOsLockScreenShortcut.isPackagePinned(restored, "com.ez.flipperremote"))
        assertNull(HyperOsLockScreenShortcut.findPackageEntry(restored, "com.ez.flipperremote"))
    }

    @Test
    fun emptySettingWriteUsesEmptyPutInsteadOfDeleteSoDeviceStaysSupported() {
        val emptyCmd = HyperOsLockScreenShortcut.buildSetSettingShellCommand("")
        assertEquals("settings put system ${HyperOsLockScreenShortcut.SETTING_KEY} ''", emptyCmd)
        assertFalse(emptyCmd.contains("settings delete"))
    }

    @Test
    fun buildAdbRemoveCommandStripsPackageAndPreservesStockEntries() {
        val pinned = HyperOsLockScreenShortcut.upsertPackageEntry(
            raw = stockList,
            packageName = "com.ez.raypad",
            className = ".LauncherRemote",
        )
        val cmd = HyperOsLockScreenShortcut.buildAdbRemoveCommand(pinned, "com.ez.raypad")
        assertTrue(cmd.startsWith("adb shell settings put system ${HyperOsLockScreenShortcut.SETTING_KEY} "))
        assertFalse(cmd.contains("com.ez.raypad"))
        assertTrue(cmd.contains("com.android.contacts"))
    }
}
