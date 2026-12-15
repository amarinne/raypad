package com.ez.flipperremote.storage

import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LibraryBackupTest {

    @Test
    fun exportAndRestoreRoundTripsFilesMetadataAndImagesWithoutClobberingExisting() = runBlocking {
        val srcRoot = Files.createTempDirectory("raypad-backup-src-").toFile()
        val dstRoot = Files.createTempDirectory("raypad-backup-dst-").toFile()
        try {
            val srcRepo = LibraryRepository.createForDirectory(srcRoot)
            val saved = srcRepo.saveFile(
                kind = ItemKind.IR,
                rawName = "Living_TV",
                content = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n",
                room = "Living Room",
                category = DeviceCategory.TV,
            )
            srcRepo.togglePin(saved.id)
            srcRepo.imagesDir.mkdirs()
            val imgBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            File(srcRepo.imagesDir, "tv_photo.png").writeBytes(imgBytes)
            srcRepo.updateItemDetails(
                id = saved.id,
                displayName = "Main TV",
                room = "Living Room",
                category = DeviceCategory.TV,
                note = "Point slightly up",
                imageFileName = "tv_photo.png",
                updateCategory = true,
                updateImage = true,
            )

            val out = ByteArrayOutputStream()
            val exported = srcRepo.exportBackupZip(out).getOrThrow()
            assertEquals(1, exported.filesCount)
            assertEquals(1, exported.imagesCount)

            val dstRepo = LibraryRepository.createForDirectory(dstRoot)
            // Pre-populate an existing item that must not be clobbered on restore.
            dstRepo.saveFile(
                kind = ItemKind.IR,
                rawName = "Bedroom_Fan",
                content = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 00 00 00 00\ncommand: 01 00 00 00\n",
                room = "Bedroom",
                category = DeviceCategory.FAN,
            )

            val restored = dstRepo.restoreBackupZip(ByteArrayInputStream(out.toByteArray())).getOrThrow()
            assertEquals(1, restored.filesCount)
            assertEquals(1, restored.imagesCount)

            val items = dstRepo.items.value
            assertEquals(2, items.size)
            val tv = items.first { it.title == "Main TV" }
            assertTrue(tv.isPinned)
            assertEquals("Living Room", tv.room)
            assertEquals("Point slightly up", tv.note)
            assertTrue(tv.imagePath != null && File(tv.imagePath).readBytes().contentEquals(imgBytes))
            assertTrue(items.any { it.title == "Bedroom_Fan" })
        } finally {
            srcRoot.deleteRecursively()
            dstRoot.deleteRecursively()
        }
    }

    @Test
    fun restoreRejectsZipSlipPathTraversal() = runBlocking {
        val dstRoot = Files.createTempDirectory("raypad-backup-slip-").toFile()
        try {
            val badZip = ByteArrayOutputStream()
            ZipOutputStream(badZip).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.ir"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            val repo = LibraryRepository.createForDirectory(dstRoot)
            val result = repo.restoreBackupZip(ByteArrayInputStream(badZip.toByteArray()))
            assertTrue("Expected zip-slip archive to fail", result.isFailure)
        } finally {
            dstRoot.deleteRecursively()
        }
    }

    @Test
    fun exportFailsClosedOnCorruptLocalMetadata() = runBlocking {
        val root = Files.createTempDirectory("raypad-backup-corrupt-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            repo.saveFile(
                kind = ItemKind.IR,
                rawName = "TV",
                content = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n",
            )
            File(root, "library_meta.json").writeText("{not valid json")
            val result = repo.exportBackupZip(ByteArrayOutputStream())
            assertTrue("Expected export to fail when local metadata is corrupt", result.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun restoreSkipsUnreferencedMetaAndDoesNotLeakOrphanImages() = runBlocking {
        val srcRoot = Files.createTempDirectory("raypad-backup-orphan-src-").toFile()
        val dstRoot = Files.createTempDirectory("raypad-backup-orphan-dst-").toFile()
        try {
            val irContent = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n"
            val srcRepo = LibraryRepository.createForDirectory(srcRoot)
            val saved = srcRepo.saveFile(ItemKind.IR, "Desk_TV", irContent)
            srcRepo.imagesDir.mkdirs()
            File(srcRepo.imagesDir, "desk_tv.png").writeBytes(byteArrayOf(1, 2, 3, 4))
            srcRepo.updateItemDetails(
                id = saved.id,
                displayName = "Desk TV",
                room = null,
                category = DeviceCategory.TV,
                note = null,
                imageFileName = "desk_tv.png",
                updateCategory = true,
                updateImage = true,
            )

            // Craft a zip containing a colliding file + an unreferenced orphan image + an unreferenced ItemMeta entry.
            val zipBytes = ByteArrayOutputStream()
            ZipOutputStream(zipBytes).use { zos ->
                zos.putNextEntry(ZipEntry("library/infrared/Desk_TV.ir"))
                zos.write(irContent.toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("images/orphan_unused.png"))
                zos.write(byteArrayOf(9, 8, 7, 6))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("images/desk_tv.png"))
                zos.write(byteArrayOf(1, 2, 3, 4))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("library_meta.json"))
                zos.write(
                    """
                    {
                      "items": {
                        "infrared/Desk_TV.ir": { "displayName": "Backup TV", "imageFileName": "desk_tv.png" },
                        "infrared/Ghost.ir": { "displayName": "Ghost" }
                      }
                    }
                    """.trimIndent().toByteArray(),
                )
                zos.closeEntry()
            }

            val dstRepo = LibraryRepository.createForDirectory(dstRoot)
            // Identical file already exists locally -> colliding entry is skipped, so desk_tv.png must NOT leak!
            dstRepo.saveFile(ItemKind.IR, "Desk_TV", irContent)
            val restored = dstRepo.restoreBackupZip(ByteArrayInputStream(zipBytes.toByteArray())).getOrThrow()
            assertEquals(0, restored.filesCount)
            assertEquals(0, restored.imagesCount)
            val committedImages = dstRepo.imagesDir.listFiles()?.map { it.name }.orEmpty()
            assertTrue("Expected zero orphan images, found $committedImages", committedImages.isEmpty())
            assertTrue(dstRepo.items.value.none { it.id == "infrared/Ghost.ir" })
        } finally {
            srcRoot.deleteRecursively()
            dstRoot.deleteRecursively()
        }
    }

    @Test
    fun saveFileCapsLongNamesAndCoercesUnknownEnumValuesInMeta() = runBlocking {
        val root = Files.createTempDirectory("raypad-backup-cap-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val hugeName = "VeryLongRemoteName_".repeat(20)
            val saved = repo.saveFile(
                kind = ItemKind.IR,
                rawName = hugeName,
                content = "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n",
            )
            assertTrue("Expected file stem <= 120 chars, got ${saved.fileName.length}", saved.fileName.removeSuffix(".ir").length <= 120)

            // Write an unknown enum value in library_meta.json and ensure reload coerces cleanly instead of failing.
            File(root, "library_meta.json").writeText(
                """{"items":{"${saved.id}":{"displayName":"Safe","category":"FUTURE_UNKNOWN_CAT"}}}""",
            )
            repo.reload()
            val reloaded = repo.items.value.first { it.id == saved.id }
            assertEquals("Safe", reloaded.title)
        } finally {
            root.deleteRecursively()
        }
    }
}
