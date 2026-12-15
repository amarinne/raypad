package com.ez.flipperremote

import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.storage.ItemImageStore
import com.ez.flipperremote.storage.LibraryRepository
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.ui.RemoteListEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ItemNoteAndImageTest {

    @Test
    fun persistsNoteAndImageAndCleansUpOrphansOnReplaceRemoveDelete() = runBlocking {
        val root = Files.createTempDirectory("item-note-img-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val saved = repo.saveFile(
                kind = ItemKind.NFC,
                rawName = "Office_Badge",
                content = """
                    Filetype: Flipper NFC device
                    Version: 4
                    Device type: Mifare Classic
                    UID: 11 22 33 44
                """.trimIndent(),
            )

            repo.imagesDir.mkdirs()
            val img1 = File(repo.imagesDir, "img_one.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val img2 = File(repo.imagesDir, "img_two.jpg").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }

            repo.updateItemDetails(
                id = saved.id,
                displayName = "Office Badge",
                room = "Office",
                category = null,
                note = "  Tap lower reader near elevator  ",
                imageFileName = img1.name,
                updateCategory = false,
                updateImage = true,
            )

            val loaded1 = repo.items.value.first { it.id == saved.id }
            assertEquals("Office Badge", loaded1.title)
            assertEquals("Office", loaded1.room)
            assertEquals("Tap lower reader near elevator", loaded1.note)
            assertEquals(img1.absolutePath, loaded1.imagePath)

            // Search text includes the note.
            val entry = RemoteListEntry.Single(loaded1)
            assertTrue(entry.searchTextLower.contains("elevator"))

            // Replacing image deletes the unreferenced previous image file.
            repo.updateItemDetails(
                id = saved.id,
                displayName = "Office Badge",
                room = "Office",
                category = null,
                note = "Updated note",
                imageFileName = img2.name,
                updateCategory = false,
                updateImage = true,
            )
            val loaded2 = repo.items.value.first { it.id == saved.id }
            assertEquals("Updated note", loaded2.note)
            assertEquals(img2.absolutePath, loaded2.imagePath)
            assertFalse("Replaced orphan image should be deleted", img1.exists())
            assertTrue("New active image should remain", img2.exists())

            // Deleting item cleans up its image file.
            repo.deleteItem(loaded2)
            assertFalse("Deleted item's image should be deleted", img2.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun subGhzGroupNoteAndImageKeepSharedFileAliveUntilLastReferenceRemoved() = runBlocking {
        val root = Files.createTempDirectory("subghz-note-img-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val subContent = """
                Filetype: Flipper SubGhz Key File
                Version: 1
                Frequency: 433920000
                Preset: FuriHalSubGhzPresetOok650Async
                Protocol: Princeton
                Bit: 24
                Key: 00 00 00 00 00 12 34 56
            """.trimIndent()
            val up = repo.saveFile(ItemKind.SUB_GHZ, "Gate_up", subContent)
            val down = repo.saveFile(ItemKind.SUB_GHZ, "Gate_down", subContent)

            repo.imagesDir.mkdirs()
            val sharedImg = File(repo.imagesDir, "img_fob.jpg").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }

            val ok = repo.updateSubGhzGroupDetails(
                memberIds = listOf(up.id, down.id),
                oldName = "Gate",
                newName = "Front Gate",
                room = "Garage",
                note = "Blue 4-button fob",
                imageFileName = sharedImg.name,
                updateImage = true,
            )
            assertTrue(ok)

            val (groups, _) = SubGhzGroupEngine.buildGroups(repo.items.value, repo.subGhzShells.value)
            val group = groups.first { it.displayName == "Front Gate" }
            assertEquals("Garage", group.room)
            assertEquals("Blue 4-button fob", group.note)
            assertEquals(sharedImg.absolutePath, group.imagePath)
            assertTrue(RemoteListEntry.SubGhzGroup(group).searchTextLower.contains("blue 4-button"))

            // Deleting one key in the group must NOT delete the shared image still used by the other key.
            val firstBtn = group.buttons.first().item
            repo.deleteItem(firstBtn)
            assertTrue("Shared group image must remain while another member references it", sharedImg.exists())

            // Deleting the remaining key deletes the now-unreferenced image.
            val secondBtn = repo.items.value.first()
            repo.deleteItem(secondBtn)
            assertFalse("Image should be removed once no item or shell references it", sharedImg.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun emptySubGhzShellPersistsNoteAndImageAndCleansUpOnUngroup() = runBlocking {
        val root = Files.createTempDirectory("subghz-shell-img-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            repo.createSubGhzRemoteFromTemplate(
                SubGhzRemoteShell(
                    name = "Garage Shell",
                    templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID,
                ),
            )
            repo.imagesDir.mkdirs()
            val shellImg = File(repo.imagesDir, "img_shell.jpg").apply { writeBytes(byteArrayOf(4, 3, 2, 1)) }

            val ok = repo.updateSubGhzGroupDetails(
                memberIds = emptyList(),
                oldName = "Garage Shell",
                newName = "Garage Shell",
                room = "Garage",
                note = "Spare rolling door",
                imageFileName = shellImg.name,
                updateImage = true,
            )
            assertTrue(ok)

            val (groups, _) = SubGhzGroupEngine.buildGroups(repo.items.value, repo.subGhzShells.value)
            val group = groups.first { it.displayName == "Garage Shell" }
            assertEquals("Spare rolling door", group.note)
            assertEquals(shellImg.absolutePath, group.imagePath)

            repo.ungroupSubGhzShellAndItems("Garage Shell", emptyList())
            assertFalse("Removing empty shell should delete orphaned shell image", shellImg.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sanitizesImageFileNamesAndComputesInSampleSize() {
        assertEquals("img_abc.jpg", ItemImageStore.sanitizeFileName("  img_abc.jpg  "))
        assertNull(ItemImageStore.sanitizeFileName(null))
        assertNull(ItemImageStore.sanitizeFileName("   "))
        assertNull(ItemImageStore.sanitizeFileName("../secret.png"))
        assertNull(ItemImageStore.sanitizeFileName("sub/dir.jpg"))
        assertNull(ItemImageStore.sanitizeFileName("a\\b.jpg"))

        assertEquals(1, ItemImageStore.computeInSampleSize(800, 600, 1280))
        assertEquals(1, ItemImageStore.computeInSampleSize(1280, 960, 1280))
        assertEquals(2, ItemImageStore.computeInSampleSize(4000, 3000, 1280))
        assertEquals(4, ItemImageStore.computeInSampleSize(8000, 6000, 1280))
    }

    @Test
    fun nfcDedupPrefersAnnotatedCardWithNoteOrImage() = runBlocking {
        val root = Files.createTempDirectory("nfc-dedup-note-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val dump = """
                Filetype: Flipper NFC device
                Version: 4
                Device type: Mifare Classic
                UID: AA BB CC DD
            """.trimIndent()
            val plain = repo.saveFile(ItemKind.NFC, "Card_AABBCCDD", dump)
            val annotated = repo.saveFile(ItemKind.NFC, "Card_AABBCCDD_2", dump)
            repo.setNote(annotated.id, "Parking barrier card")

            val found = repo.saveOrFindNfcCard(
                rawName = "Card_AABBCCDD",
                uidHex = "AA BB CC DD",
                deviceType = "Mifare Classic",
                content = dump,
            )
            assertTrue(found.alreadyExisted)
            assertEquals(annotated.id, found.item.id)
            assertNotNull(plain)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun clearingNoteAndImageLeavesCleanMeta() = runBlocking {
        val root = Files.createTempDirectory("item-clear-meta-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val ir = repo.saveFile(
                kind = ItemKind.IR,
                rawName = "Living_TV",
                content = "Filetype: IR signals file\nVersion: 1\n",
                category = DeviceCategory.TV,
            )
            repo.imagesDir.mkdirs()
            val img = File(repo.imagesDir, "tv_photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            repo.setNote(ir.id, "HDMI 2 is Apple TV")
            repo.setImageFileName(ir.id, img.name)

            val before = repo.items.value.first { it.id == ir.id }
            assertEquals("HDMI 2 is Apple TV", before.note)
            assertEquals(img.absolutePath, before.imagePath)

            repo.updateItemDetails(
                id = ir.id,
                displayName = null,
                room = null,
                category = DeviceCategory.TV,
                note = "   ",
                imageFileName = null,
                updateCategory = true,
                updateImage = true,
            )
            val after = repo.items.value.first { it.id == ir.id }
            assertNull(after.note)
            assertNull(after.imagePath)
            assertFalse(img.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun updateItemDetailsNoOpsAfterBackingFileDeleted() = runBlocking {
        val root = Files.createTempDirectory("item-no-zombie-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val ir = repo.saveFile(
                kind = ItemKind.IR,
                rawName = "Temp_Remote",
                content = "Filetype: IR signals file\nVersion: 1\n",
            )
            repo.deleteItem(ir)
            assertTrue(repo.items.value.isEmpty())

            // Calling updateItemDetails after delete must not resurrect metadata.
            repo.updateItemDetails(
                id = ir.id,
                displayName = "Zombie",
                room = "Living Room",
                category = DeviceCategory.TV,
                note = "Should not persist",
                imageFileName = null,
                updateCategory = true,
                updateImage = false,
            )
            val metaText = File(root, "library_meta.json").takeIf { it.exists() }?.readText().orEmpty()
            assertFalse("Deleted item metadata must not be resurrected", metaText.contains(ir.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun replacingOrDeduplicatingSubGhzShellCleansUpOrphanImagesAndTrimsNames() = runBlocking {
        val root = Files.createTempDirectory("shell-orphan-img-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            repo.imagesDir.mkdirs()
            val imgOld = File(repo.imagesDir, "old_shell.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val imgNew = File(repo.imagesDir, "new_shell.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            repo.createSubGhzRemoteFromTemplate(
                SubGhzRemoteShell(
                    name = "Garage A",
                    templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID,
                    imageFileName = imgOld.name,
                ),
            )
            // Replacing shell with same name cleans up old unreferenced image.
            repo.createSubGhzRemoteFromTemplate(
                SubGhzRemoteShell(
                    name = "  Garage A  ",
                    templateId = SubGhzGroupEngine.TEMPLATE_GARAGE_4_ID,
                    imageFileName = imgNew.name,
                ),
            )
            assertFalse("Replaced shell image should be deleted", imgOld.exists())
            assertTrue("New shell image should remain", imgNew.exists())

            // Trimmed shell matcher works for pin/room/delete.
            repo.setSubGhzGroupAndShellPinned(emptyList(), "  Garage A ", pinned = true)
            assertTrue(repo.subGhzShells.value.single().pinned)
            repo.deleteSubGhzShellAndItems("  Garage A ", emptyList())
            assertTrue(repo.subGhzShells.value.isEmpty())
            assertFalse("Deleted shell image should be removed", imgNew.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun saveFileOverwriteWithoutReloadPreservesMetadataAndSanitizesLeadingDots() = runBlocking {
        val root = Files.createTempDirectory("save-overwrite-meta-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            assertEquals("Saved_IR", repo.sanitizeBaseName("..", ItemKind.IR))
            assertEquals("hidden", repo.sanitizeBaseName("..hidden", ItemKind.IR))

            val initial = repo.saveFile(
                kind = ItemKind.IR,
                rawName = "Living_TV",
                content = "Filetype: IR signals file\nVersion: 1\n",
                pin = true,
                room = "Living Room",
                category = DeviceCategory.TV,
            )
            repo.setDisplayName(initial.id, "Main TV")
            repo.setNote(initial.id, "CEC enabled")

            val overwritten = repo.saveFile(
                kind = ItemKind.IR,
                rawName = "Living_TV",
                content = "Filetype: IR signals file\nVersion: 1\n# updated\n",
                overwriteExisting = true,
                reloadAfter = false,
            )
            assertEquals("Main TV", overwritten.title)
            assertTrue(overwritten.isPinned)
            assertEquals("Living Room", overwritten.room)
            assertEquals("CEC enabled", overwritten.note)
        } finally {
            root.deleteRecursively()
        }
    }
}
