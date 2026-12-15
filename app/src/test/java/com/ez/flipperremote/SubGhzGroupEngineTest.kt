package com.ez.flipperremote

import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzButtonRole
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteButton
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzTemplateSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubGhzGroupEngineTest {
    @Test
    fun parsesPrincetonAndRawSubGhzHeaders() {
        val princeton = """
            Filetype: Flipper SubGhz Key File
            Version: 1
            Frequency: 433920000
            Preset: FuriHalSubGhzPresetOok650Async
            Protocol: Princeton
            Bit: 24
            Key: 00 00 00 00 00 12 34 56
            TE: 278
        """.trimIndent()
        val info = SubGhzGroupEngine.parseKeyInfo(princeton)
        assertEquals(433920000L, info.frequencyHz)
        assertEquals("Princeton", info.protocol)
        assertEquals(24, info.bits)
        assertEquals(278, info.teUs)
        assertEquals("433.92 MHz · Princeton · 24-bit", info.shortSummary())

        val raw = """
            Filetype: Flipper SubGhz RAW File
            Version: 1
            Frequency: 433920000
            Protocol: RAW
        """.trimIndent()
        val rawInfo = SubGhzGroupEngine.parseKeyInfo(raw)
        assertTrue(rawInfo.isRaw)
        assertEquals("433.92 MHz · RAW", rawInfo.shortSummary())
    }

    @Test
    fun autoGroupsTwentyGarageCapturesIntoFiveCleanRemotesAndHandlesTrailingUnderscore() {
        val names = listOf(
            "Home_garage_door_up", "Home_garage_door_down", "Home_garage_door_lock", "Home_garage_door_unlock",
            "Gate1_up", "Gate1_down", "Gate1_lock", "Gate1_unlock",
            "Gate2_up", "Gate2_down", "Gate2_lock", "Gate2_unlock",
            "ShopGate_up", "ShopGate_down", "ShopGate_lock", "ShopGate_unlock",
            "Shutter_main_up", "Shutter_main_down", "Shutter_main_lock_", "Shutter_main_unlock",
        )
        val info = SubGhzGroupEngine.parseKeyInfo(
            "Filetype: Flipper SubGhz Key File\nFrequency: 433920000\nProtocol: Princeton\nBit: 24"
        )
        val items = names.map { name ->
            SavedItem(
                id = "subghz/$name.sub",
                kind = ItemKind.SUB_GHZ,
                title = name,
                fileName = "$name.sub",
                absolutePath = "/tmp/$name.sub",
                category = DeviceCategory.FLIPPER_KEYS,
                subGhzInfo = info,
            )
        }

        val (groups, standalone) = SubGhzGroupEngine.buildGroups(items)
        assertEquals(5, groups.size)
        assertTrue(standalone.isEmpty())
        assertEquals(
            listOf("Gate1", "Gate2", "Home garage door", "ShopGate", "Shutter main"),
            groups.map { it.displayName },
        )

        val shutterMain = groups.first { it.displayName == "Shutter main" }
        assertEquals(listOf("Up", "Down", "Unlock", "Lock"), shutterMain.buttons.map { it.label })
        assertEquals(
            listOf(SubGhzButtonRole.UP, SubGhzButtonRole.DOWN, SubGhzButtonRole.UNLOCK, SubGhzButtonRole.LOCK),
            shutterMain.buttons.map { it.role },
        )
        assertTrue(shutterMain.hasShutterLayout())

        val subRemMap = SubGhzGroupEngine.exportFlipperSubRemMap(shutterMain)
        assertTrue(subRemMap.contains("Filetype: Flipper SubRem Map file"))
        assertTrue(subRemMap.contains("UP: /ext/subghz/Shutter_main_up.sub"))
        assertTrue(subRemMap.contains("DOWN: /ext/subghz/Shutter_main_down.sub"))
        assertTrue(subRemMap.contains("LEFT: /ext/subghz/Shutter_main_unlock.sub"))
        assertTrue(subRemMap.contains("RIGHT: /ext/subghz/Shutter_main_lock_.sub"))
    }

    @Test
    fun respectsExplicitMergeAndUngroupOverrides() {
        val items = listOf(
            SavedItem(
                id = "subghz/Gate_A.sub",
                kind = ItemKind.SUB_GHZ,
                title = "Gate_A",
                fileName = "Gate_A.sub",
                absolutePath = "/tmp/Gate_A.sub",
                subGhzGroup = "Main Gate",
                buttonLabel = "Open",
            ),
            SavedItem(
                id = "subghz/Gate_B.sub",
                kind = ItemKind.SUB_GHZ,
                title = "Gate_B",
                fileName = "Gate_B.sub",
                absolutePath = "/tmp/Gate_B.sub",
                subGhzGroup = "Main Gate",
                buttonLabel = "Close",
            ),
            SavedItem(
                id = "subghz/Gate1_up.sub",
                kind = ItemKind.SUB_GHZ,
                title = "Gate1_up",
                fileName = "Gate1_up.sub",
                absolutePath = "/tmp/Gate1_up.sub",
                subGhzGroup = SubGhzGroupEngine.UNGROUPED_SENTINEL,
            ),
        )
        val (groups, standalone) = SubGhzGroupEngine.buildGroups(items)
        assertEquals(1, groups.size)
        assertEquals("Main Gate", groups.first().displayName)
        assertEquals(listOf("Open", "Close"), groups.first().buttons.map { it.label })
        assertEquals(1, standalone.size)
        assertEquals("Gate1_up", standalone.first().title)
    }

    @Test
    fun supportsBuiltInFourButtonTemplatesShellsAutoSnappingAndSubRemExport() {
        val garageTpl = SubGhzGroupEngine.resolveTemplate(SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID)!!
        assertEquals(4, garageTpl.slots.size)
        assertEquals(listOf("Up", "Down", "Unlock", "Lock"), garageTpl.slots.map { it.label })

        // Blank template shell exports a complete ready-to-use Momentum SubRem map
        val blankMap = SubGhzGroupEngine.exportTemplateSubRemMap("Garage Home", garageTpl.slots)
        assertTrue(blankMap.contains("UP: /ext/subghz/Garage_Home_up.sub"))
        assertTrue(blankMap.contains("DOWN: /ext/subghz/Garage_Home_down.sub"))
        assertTrue(blankMap.contains("LEFT: /ext/subghz/Garage_Home_unlock.sub"))
        assertTrue(blankMap.contains("RIGHT: /ext/subghz/Garage_Home_lock.sub"))
        assertTrue(blankMap.contains("ULABEL: Up"))
        assertTrue(blankMap.contains("RLABEL: Lock"))

        // Empty shell appears as a group with 0/4 assigned and shutter layout active
        val shell = SubGhzRemoteShell(name = "Garage Home", templateId = garageTpl.id, room = "Garage")
        val (emptyGroups, _) = SubGhzGroupEngine.buildGroups(emptyList(), shells = listOf(shell))
        assertEquals(1, emptyGroups.size)
        assertTrue(emptyGroups.first().hasShutterLayout())
        assertTrue(emptyGroups.first().isShell)
        assertEquals(4, emptyGroups.first().templateSlots.size)
        assertTrue(emptyGroups.first().summary.contains("0/4"))

        // Capturing a single matching key snaps straight into the shell even before all 4 exist
        val capturedUp = SavedItem(
            id = "subghz/Garage_Home_up.sub",
            kind = ItemKind.SUB_GHZ,
            title = "Garage_Home_up",
            fileName = "Garage_Home_up.sub",
            absolutePath = "/tmp/Garage_Home_up.sub",
        )
        val (partialGroups, partialStandalone) = SubGhzGroupEngine.buildGroups(
            listOf(capturedUp),
            shells = listOf(shell),
        )
        assertEquals(1, partialGroups.size)
        assertTrue(partialStandalone.isEmpty())
        assertEquals(1, partialGroups.first().buttons.size)
        assertTrue(partialGroups.first().summary.contains("1/4"))
        assertEquals("Garage_Home_up.sub", partialGroups.first().buttonForSlot(garageTpl.slots[0])?.item?.fileName)

        // Custom template creation from a group preserves labels and SubRem keys
        val customTpl = SubGhzGroupEngine.createTemplateFromGroup(partialGroups.first(), "My Shutter 4")
        assertEquals(4, customTpl.slots.size)
        assertEquals(listOf("Up", "Down", "Unlock", "Lock"), customTpl.slots.map { it.label })

        // Auto-match maps standalone keys by suffix into the 4 template slots
        val standaloneKeys = listOf("NewGate_up", "NewGate_down", "NewGate_lock_", "NewGate_unlock").map { stem ->
            SavedItem(
                id = "subghz/$stem.sub",
                kind = ItemKind.SUB_GHZ,
                title = stem,
                fileName = "$stem.sub",
                absolutePath = "/tmp/$stem.sub",
            )
        }
        val matched = SubGhzGroupEngine.autoMatchCandidatesToSlots("NewGate", garageTpl.slots, standaloneKeys)
        assertEquals(4, matched.size)
        assertEquals("NewGate_up", matched["Up"]?.title)
        assertEquals("NewGate_lock_", matched["Lock"]?.title)
    }

    @Test
    fun twoPassSlotMatchingPreventsRoleStealingAndDuplicateRoleCollisions() {
        val powerSlots = listOf(
            SubGhzTemplateSlot("Power On", "power_on", SubGhzButtonRole.POWER, "UP"),
            SubGhzTemplateSlot("Power Off", "power_off", SubGhzButtonRole.POWER, "DOWN"),
        )
        // Candidate order puts power_off first; Pass 1 must assign exact suffix matches before any role fallback.
        val candidates = listOf("Fan_power_off", "Fan_power_on").map { stem ->
            SavedItem(
                id = "subghz/$stem.sub",
                kind = ItemKind.SUB_GHZ,
                title = stem,
                fileName = "$stem.sub",
                absolutePath = "/tmp/$stem.sub",
            )
        }
        val matchedBoth = SubGhzGroupEngine.autoMatchCandidatesToSlots("Fan", powerSlots, candidates)
        assertEquals("Fan_power_on", matchedBoth["Power On"]?.title)
        assertEquals("Fan_power_off", matchedBoth["Power Off"]?.title)

        // When only Power Off exists and two slots share role POWER, Power On must NOT steal Power Off via role.
        val onlyOff = listOf(candidates.first())
        val matchedOne = SubGhzGroupEngine.autoMatchCandidatesToSlots("Fan", powerSlots, onlyOff)
        assertNull(matchedOne["Power On"])
        assertEquals("Fan_power_off", matchedOne["Power Off"]?.title)

        val shell = SubGhzRemoteShell(name = "Fan", templateId = "custom", customSlots = powerSlots)
        val (groups, _) = SubGhzGroupEngine.buildGroups(
            listOf(onlyOff.first().copy(subGhzGroup = "Fan", buttonLabel = "Power Off")),
            shells = listOf(shell),
        )
        val group = groups.single()
        assertNull(group.buttonForSlot(powerSlots[0]))
        assertEquals("Fan_power_off.sub", group.buttonForSlot(powerSlots[1])?.item?.fileName)

        // Export uses the same two-pass rule: Power On stays expected filename, Power Off uses bound button.
        val map = SubGhzGroupEngine.exportTemplateSubRemMap("Fan", powerSlots, group.buttons)
        assertTrue(map.contains("UP: /ext/subghz/Fan_power_on.sub"))
        assertTrue(map.contains("DOWN: /ext/subghz/Fan_power_off.sub"))
    }

    @Test
    fun buildGroupsNormalizesExplicitBucketCaseAndSeparators() {
        val shell = SubGhzRemoteShell(name = "Main Gate", templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID)
        val items = listOf(
            SavedItem(
                id = "subghz/a.sub",
                kind = ItemKind.SUB_GHZ,
                title = "a",
                fileName = "a.sub",
                absolutePath = "/tmp/a.sub",
                subGhzGroup = "main_gate",
                buttonLabel = "Up",
            ),
            SavedItem(
                id = "subghz/b.sub",
                kind = ItemKind.SUB_GHZ,
                title = "b",
                fileName = "b.sub",
                absolutePath = "/tmp/b.sub",
                subGhzGroup = "Main-Gate",
                buttonLabel = "Down",
            ),
        )
        val (groups, _) = SubGhzGroupEngine.buildGroups(items, shells = listOf(shell))
        assertEquals(1, groups.size)
        assertEquals("Main Gate", groups.single().displayName)
        assertEquals(2, groups.single().buttons.size)
    }

    @Test
    fun sanitizesStemsSuffixesSubRemNewlinesKeyCollisionsWholeTokenRolesAndIntBounds() {
        assertEquals("Garage_Remote", SubGhzGroupEngine.sanitizeFileStem("."))
        assertEquals("Garage_Remote", SubGhzGroupEngine.sanitizeFileStem(".."))
        assertEquals("hidden", SubGhzGroupEngine.sanitizeFileStem("..hidden"))

        val dirtySlot = SubGhzTemplateSlot("Open\nDoor", "../evil/key", SubGhzButtonRole.UP, "")
        assertEquals("Gate_evil_key.sub", SubGhzGroupEngine.expectedFileName("Gate", dirtySlot))

        // Explicit subRemKey wins over empty slot, and colliding explicit keys fall back to free D-pad keys.
        val collisionSlots = listOf(
            SubGhzTemplateSlot("Auto", "auto", SubGhzButtonRole.OTHER, ""),
            SubGhzTemplateSlot("First\r\nUp", "first_up", SubGhzButtonRole.UP, "UP"),
            SubGhzTemplateSlot("Second Up", "second_up", SubGhzButtonRole.OTHER, "UP"),
        )
        val exported = SubGhzGroupEngine.exportTemplateSubRemMap("MyGate", collisionSlots)
        assertTrue(exported.contains("UP: /ext/subghz/MyGate_first_up.sub"))
        assertTrue(exported.contains("DOWN: /ext/subghz/MyGate_auto.sub"))
        assertTrue(exported.contains("LEFT: /ext/subghz/MyGate_second_up.sub"))
        assertTrue(exported.contains("ULABEL: First Up"))
        assertFalse(exported.contains("\r"))

        // Whole underscore token matching prevents false substring role hits.
        assertEquals(SubGhzButtonRole.OTHER, SubGhzGroupEngine.inferRoleFromLabel("Warm"))
        assertEquals(SubGhzButtonRole.OTHER, SubGhzGroupEngine.inferRoleFromLabel("Setup"))
        assertEquals(SubGhzButtonRole.OTHER, SubGhzGroupEngine.inferRoleFromLabel("Clock"))
        assertEquals(SubGhzButtonRole.OTHER, SubGhzGroupEngine.inferRoleFromLabel("Office"))
        assertEquals(SubGhzButtonRole.LOCK, SubGhzGroupEngine.inferRoleFromLabel("Garage Lock"))
        assertEquals(SubGhzButtonRole.UP, SubGhzGroupEngine.inferRoleFromLabel("Door Open"))

        // Integer slice parsing rejects negative and overflowing numbers.
        val badInfo = SubGhzGroupEngine.parseKeyInfo(
            """
            Frequency: -433920000
            Bit: 999999999999999999
            TE: -10
            """.trimIndent(),
        )
        assertNull(badInfo.frequencyHz)
        assertNull(badInfo.bits)
        assertNull(badInfo.teUs)
    }
}
