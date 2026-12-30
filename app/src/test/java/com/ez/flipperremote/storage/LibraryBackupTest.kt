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
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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

    private fun irFile(command: String) =
        "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: $command 00 00 00\n"

    @Test
    fun restoringTheSameBackupTwiceAddsNoMoreCopiesOfAnEditedRemote() = runBlocking {
        val srcRoot = Files.createTempDirectory("raypad-backup-twice-src-").toFile()
        val dstRoot = Files.createTempDirectory("raypad-backup-twice-dst-").toFile()
        try {
            val out = ByteArrayOutputStream()
            LibraryRepository.createForDirectory(srcRoot).run {
                saveFile(ItemKind.IR, "TV", irFile("08"))
                exportBackupZip(out).getOrThrow()
            }
            val dst = LibraryRepository.createForDirectory(dstRoot)
            dst.saveFile(ItemKind.IR, "TV", irFile("09"))

            assertEquals(1, dst.restoreBackupZip(ByteArrayInputStream(out.toByteArray())).getOrThrow().filesCount)
            assertEquals(0, dst.restoreBackupZip(ByteArrayInputStream(out.toByteArray())).getOrThrow().filesCount)
            assertEquals(listOf("TV.ir", "TV_2.ir"), dst.items.value.map { it.fileName }.sorted())
        } finally {
            srcRoot.deleteRecursively()
            dstRoot.deleteRecursively()
        }
    }

    @Test
    fun everyLibraryThatExportsCanBeRestored() = runBlocking {
        val srcRoot = Files.createTempDirectory("raypad-backup-large-src-").toFile()
        val dstRoot = Files.createTempDirectory("raypad-backup-large-dst-").toFile()
        try {
            val dir = File(srcRoot, "library/infrared").apply { mkdirs() }
            repeat(2_100) { File(dir, "Remote_$it.ir").writeText(irFile("08")) }
            val out = ByteArrayOutputStream()
            LibraryRepository.createForDirectory(srcRoot).exportBackupZip(out).getOrThrow()
            val restored = LibraryRepository.createForDirectory(dstRoot)
                .restoreBackupZip(ByteArrayInputStream(out.toByteArray())).getOrThrow()
            assertEquals(2_100, restored.filesCount)
        } finally {
            srcRoot.deleteRecursively()
            dstRoot.deleteRecursively()
        }
    }

    /** With unreadable metadata every write is refused, so it must be refused before files change. */
    @Test
    fun corruptMetadataRefusesDeleteAndSaveBeforeTouchingFiles() = runBlocking {
        val root = Files.createTempDirectory("raypad-meta-refuse-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val tv = repo.saveFile(ItemKind.IR, "TV", irFile("08"))
            File(root, "library_meta.json").writeText("{not valid json")
            val dir = File(root, "library/infrared")

            assertTrue(runCatching { repo.deleteItem(tv) }.isFailure)
            assertTrue("A refused delete must keep the remote", File(tv.absolutePath).isFile)

            assertTrue(runCatching { repo.saveFile(ItemKind.IR, "Fan", irFile("09"), pin = true) }.isFailure)
            assertTrue(
                runCatching {
                    repo.saveFileIfContentDistinct(ItemKind.IR, "Fan", irFile("09"), category = DeviceCategory.FAN)
                }.isFailure,
            )
            assertEquals("A refused save must leave no file behind", listOf("TV.ir"), dir.list()!!.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun overwritingLargerBackupTruncatesSoExternalZipToolsCanReadIt() = runBlocking {
        val root = Files.createTempDirectory("raypad-backup-trunc-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            repo.saveFile(ItemKind.IR, "TV", irFile("08"))

            // First confirm Android 10+ non-truncating "w" breaks external ZipFile readers when overwriting a larger file.
            val brokenTarget = File(root, "non_truncating.zip").apply { writeBytes(ByteArray(80_000) { 0x5A }) }
            RandomAccessFile(brokenTarget, "rw").use { raf ->
                val noTruncOut = object : OutputStream() {
                    override fun write(b: Int) = raf.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = raf.write(b, off, len)
                }
                repo.exportBackupZip(noTruncOut).getOrThrow()
            }
            assertEquals("Non-truncating write leaves trailing bytes behind", 80_000L, brokenTarget.length())
            assertTrue(
                "Non-truncating write over a larger file breaks ZipFile EOCD lookup",
                runCatching { ZipFile(brokenTarget).use { it.entries().toList() } }.isFailure,
            )

            // openTruncatingOutputStream requests "wt" first and produces a clean ZipFile archive.
            val wtTarget = File(root, "wt_backup.zip").apply { writeBytes(ByteArray(80_000) { 0x5A }) }
            val triedModes = mutableListOf<String>()
            openTruncatingOutputStream { mode ->
                triedModes.add(mode)
                FileOutputStream(wtTarget, false)
            }!!.use { out -> repo.exportBackupZip(out).getOrThrow() }
            assertEquals(listOf("wt"), triedModes)
            assertTrue("Truncated backup must be much smaller than old 80 KB file", wtTarget.length() < 8_192L)
            ZipFile(wtTarget).use { zf ->
                assertTrue(zf.getEntry("library/infrared/TV.ir") != null)
                assertTrue(zf.getEntry("library_meta.json") != null)
            }

            // Providers that reject "wt" fall back to "w" and truncate seekable FileOutputStream channels.
            for (rejection in listOf(
                IllegalArgumentException("Bad mode wt"),
                UnsupportedOperationException("wt unsupported"),
                FileNotFoundException("Invalid mode wt"),
            )) {
                val fallbackTarget = File(root, "fallback_${rejection.javaClass.simpleName}.zip")
                    .apply { writeBytes(ByteArray(80_000) { 0x5A }) }
                val fallbackModes = mutableListOf<String>()
                val raf = RandomAccessFile(fallbackTarget, "rw")
                try {
                    openTruncatingOutputStream { mode ->
                        fallbackModes.add(mode)
                        if (mode == "wt") throw rejection
                        // Non-truncating FileOutputStream backed by existing RW descriptor (like Android "w").
                        FileOutputStream(raf.fd)
                    }!!.use { out -> repo.exportBackupZip(out).getOrThrow() }
                } finally {
                    runCatching { raf.close() }
                }
                assertEquals(listOf("wt", "w"), fallbackModes)
                assertEquals(wtTarget.length(), fallbackTarget.length())
                ZipFile(fallbackTarget).use { zf ->
                    assertTrue(zf.getEntry("library/infrared/TV.ir") != null)
                }
            }

            // SecurityException must propagate immediately without trying fallback modes.
            val secModes = mutableListOf<String>()
            val secResult = runCatching {
                openTruncatingOutputStream { mode ->
                    secModes.add(mode)
                    throw SecurityException("No write grant")
                }
            }
            assertTrue(secResult.exceptionOrNull() is SecurityException)
            assertEquals(listOf("wt"), secModes)
        } finally {
            root.deleteRecursively()
        }
    }
}
