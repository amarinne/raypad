package com.ez.flipperremote.flipper

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.storage.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class OfficialFlipperStatus(
    val installedPackage: String? = null,
    val appLabel: String = "Flipper",
    val hasSuBinary: Boolean = false,
) {
    val isInstalled: Boolean get() = installedPackage != null
}

/**
 * Bridges RayPad with the official Flipper Zero Android app (`com.flipperdevices.app`).
 *
 * Uses official app exported intents and deeplinks:
 * - FileProvider `ACTION_VIEW` for `.ir`, `.nfc`, `.sub`, `.rfid`, `.ibtn` (opens Save/Emulate key flow)
 * - Verified deeplinks (`flpr.app/o/mfkey32`, `flpr.app/o/update`, `lab.flipper.net/apps/`)
 * - Inbound `ACTION_VIEW` / `ACTION_SEND` reception when sharing keys back from Flipper
 * - Optional opt-in Root read-only archive sync from the official Flipper app's local key store
 */
class OfficialFlipperBridge(private val context: Context) {
    private val authority = "${context.packageName}.fileprovider"
    private val rootPullMutex = Mutex()

    fun getStatus(): OfficialFlipperStatus {
        val pm = context.packageManager
        for (pkg in OFFICIAL_PACKAGES) {
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            if (info != null) {
                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault("Flipper")
                return OfficialFlipperStatus(
                    installedPackage = pkg,
                    appLabel = label,
                    hasSuBinary = hasSuBinary(),
                )
            }
        }
        return OfficialFlipperStatus(installedPackage = null, hasSuBinary = hasSuBinary())
    }

    fun hasSuBinary(): Boolean = RootNfcUidController.hasSuBinary()

    fun openOfficialFlipper(): Result<String> {
        val status = getStatus()
        val pkg = status.installedPackage
            ?: return openPlayStore().map { "Flipper app not installed" }
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Result.failure(IllegalStateException("Could not launch $pkg"))
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launch)
            "Opened ${status.appLabel}"
        }
    }

    fun sendFileToOfficialFlipper(file: File): Result<String> {
        if (file.name == "." || file.name == "..") {
            return Result.failure(IllegalArgumentException("Invalid file name: ${file.name}"))
        }
        if (!file.isFile) {
            return Result.failure(IllegalArgumentException("File not found: ${file.name}"))
        }
        return runCatching {
            val status = getStatus()
            val uri = FileProvider.getUriForFile(context, authority, file)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                status.installedPackage?.let { setPackage(it) }
            }
            val pm = context.packageManager
            if (status.installedPackage != null && viewIntent.resolveActivity(pm) != null) {
                context.startActivity(viewIntent)
                return@runCatching "Sent ${file.name} to ${status.appLabel}"
            }
            // Fallback: ACTION_SEND targeted to Official Flipper, or Android share chooser.
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                status.installedPackage?.let { setPackage(it) }
            }
            if (status.installedPackage != null && sendIntent.resolveActivity(pm) != null) {
                context.startActivity(sendIntent)
                return@runCatching "Shared ${file.name} to ${status.appLabel}"
            }
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "Open ${file.name} with Flipper",
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            if (status.isInstalled) {
                "Opened chooser for ${file.name}"
            } else {
                "Flipper app not installed — opened share sheet"
            }
        }
    }

    fun openMfKey32(): Result<String> = openDeepLink(DEEPLINK_MFKEY32, "MFKey32")

    fun openFirmwareUpdate(): Result<String> = openDeepLink(DEEPLINK_UPDATE, "Flipper Update")

    fun openFapHub(): Result<String> = openDeepLink(DEEPLINK_FAP_HUB, "Flipper Apps Hub")

    fun shareTextFile(fileName: String, content: String, chooserTitle: String): Result<String> {
        val safeName = sanitizeSharedFileName(fileName)
            ?: return Result.failure(IllegalArgumentException("Invalid file name: $fileName"))
        return runCatching {
            val sharedDir = File(context.cacheDir, "shared")
            if (!sharedDir.exists() && !sharedDir.mkdirs() && !sharedDir.isDirectory) {
                error("Could not create shared cache directory")
            }
            val file = File(sharedDir, safeName)
            if (file.canonicalFile.parentFile != sharedDir.canonicalFile) {
                throw IllegalArgumentException("Invalid file name: $fileName")
            }
            file.writeText(content)
            val uri = FileProvider.getUriForFile(context, authority, file)
            val share = Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, safeName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                chooserTitle,
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(share)
            "Exported $safeName"
        }
    }

    fun openPlayStore(): Result<String> {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PLAY_STORE_PACKAGE")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val web = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=$PLAY_STORE_PACKAGE"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            if (market.resolveActivity(context.packageManager) != null) {
                context.startActivity(market)
            } else {
                context.startActivity(web)
            }
            "Opened Play Store for Flipper Zero"
        }
    }

    private fun openDeepLink(url: String, label: String): Result<String> {
        val status = getStatus()
        val targeted = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            status.installedPackage?.let { setPackage(it) }
        }
        return runCatching {
            if (status.installedPackage != null && targeted.resolveActivity(context.packageManager) != null) {
                context.startActivity(targeted)
                "Opened $label in ${status.appLabel}"
            } else {
                val generic = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(generic)
                "Opened $label"
            }
        }
    }

    /**
     * Imports a `.ir`, `.nfc`, `.sub`, `.rfid`, or `.ibtn` file received via Android `ACTION_VIEW`,
     * `ACTION_SEND`, or the system document picker.
     */
    suspend fun importFromUri(
        uri: Uri,
        library: LibraryRepository,
    ): Result<SavedItem> = withContext(Dispatchers.IO) {
        try {
            val fileName = resolveDisplayName(uri) ?: "imported_key.ir"
            val text = context.contentResolver.openInputStream(uri)?.use { stream ->
                readStreamUtf8Bounded(stream, MAX_IMPORT_BYTES)
            } ?: error("Could not read file content")
            val kind = ItemKind.fromFileName(fileName) ?: inferKindFromContent(text)
                ?: error("Unsupported Flipper file type: $fileName")
            val saved = library.saveFile(
                kind = kind,
                rawName = deriveImportRawName(fileName, kind),
                content = text,
            )
            Result.success(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Opt-in Root convenience action: reads `.ir`, `.nfc`, `.sub`, `.rfid`, and `.ibtn` keys synced
     * inside the official Flipper app's Room DB (`databases/flipper.db` + `files/keysfiles/`) and
     * any loose key files without modifying the official app's files.
     */
    suspend fun pullSyncedKeysViaRoot(library: LibraryRepository): Result<Int> = withContext(Dispatchers.IO) {
        rootPullMutex.withLock {
            val pkg = getStatus().installedPackage
                ?: return@withLock Result.failure(
                    IllegalStateException("Flipper app not installed")
                )
            RootNfcUidController.cleanupStaleStageDirs(context.cacheDir, STAGE_DIR_PREFIX)
            val stageDir = File(context.cacheDir, "$STAGE_DIR_PREFIX${UUID.randomUUID()}")
            val scriptAbandoned = AtomicBoolean(false)
            try {
                if (!stageDir.mkdirs() && !stageDir.isDirectory) {
                    return@withLock Result.failure(IllegalStateException("Could not create root staging directory"))
                }
                // Pre-create top-level stage subdirs as app uid so cleanup stays possible even after SIGKILL.
                for (sub in listOf("db", "keysfiles", "loose")) {
                    File(stageDir, sub).mkdirs()
                }
                val uid = android.os.Process.myUid()
                val script = buildRootPullScript(pkg = pkg, stageDirPath = stageDir.absolutePath, uid = uid)

                val result = runSuScript(script) {
                    scriptAbandoned.set(true)
                    runCatching {
                        if (stageDir.isDirectory) {
                            File(stageDir, RootNfcUidController.STAGE_CANCEL_MARKER).writeText("cancelled\n")
                        }
                    }
                }
                if (result.isFailure) {
                    return@withLock Result.failure(
                        result.exceptionOrNull() ?: IllegalStateException("Root pull failed")
                    )
                }

                val importedFromDb = importFromFlipperDb(
                    dbFile = File(stageDir, "db/flipper.db"),
                    keysFilesDir = File(stageDir, "keysfiles"),
                    library = library,
                )
                var importedLoose = 0
                val looseDir = File(stageDir, "loose")
                if (looseDir.isDirectory) {
                    looseDir.walkTopDown().filter { it.isFile }.forEach { file ->
                        val kind = ItemKind.fromFileName(file.name) ?: return@forEach
                        val content = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@forEach
                        val relPath = file.relativeTo(looseDir).invariantSeparatorsPath
                        val saved = library.saveFileIfContentDistinct(
                            kind = kind,
                            rawName = buildImportRawName(relPath, kind),
                            content = content,
                            reloadAfter = false,
                        )
                        if (saved) importedLoose++
                    }
                }
                val total = importedFromDb + importedLoose
                if (total > 0) library.reload()
                Result.success(total)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                // Leave abandoned stage dirs for the root script's EXIT trap (or stale sweep) instead of deleting under it.
                if (!scriptAbandoned.get()) {
                    runCatching { stageDir.deleteRecursively() }
                }
            }
        }
    }

    /**
     * One-time migration when upgrading in-place from the legacy Flipper fork (`com.ez.flipperremote`):
     * imports synced keys from our own app's legacy `databases/flipper.db` + `files/keysfiles/` into
     * `files/library/` so no previously synced remotes, NFC cards, or garage doors are lost.
     */
    suspend fun migrateLegacyForkDatabaseIfPresent(library: LibraryRepository): Int = withContext(Dispatchers.IO) {
        val marker = File(context.filesDir, ".migrated_from_fork_v1")
        if (marker.exists()) return@withContext 0
        val legacyDb = context.getDatabasePath("flipper.db")
        val legacyKeysDir = File(context.filesDir, "keysfiles")
        if (!legacyDb.isFile || !legacyKeysDir.isDirectory) {
            runCatching { marker.writeText("none") }
            return@withContext 0
        }
        try {
            val imported = importFromFlipperDb(
                dbFile = legacyDb,
                keysFilesDir = legacyKeysDir,
                library = library,
            )
            runCatching { marker.writeText("imported=$imported") }
            imported
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Legacy fork DB migration failed; marker not written so next launch can retry", t)
            0
        }
    }

    private suspend fun importFromFlipperDb(
        dbFile: File,
        keysFilesDir: File,
        library: LibraryRepository,
    ): Int {
        if (!dbFile.isFile) return 0
        var imported = 0
        val db = try {
            SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to open Flipper SQLite database: ${dbFile.absolutePath}", t)
            throw t
        }
        try {
            db.rawQuery("SELECT path, content FROM keys WHERE deleted = 0", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val relPath = cursor.getString(0) ?: continue
                    val contentPath = cursor.getString(1) ?: continue
                    val fileName = relPath.substringAfterLast('/')
                    val kind = ItemKind.fromFileName(fileName) ?: continue
                    val sourceFile = resolveKeyContentFile(keysFilesDir, contentPath) ?: continue
                    val text = runCatching { sourceFile.readText() }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: continue
                    val saved = library.saveFileIfContentDistinct(
                        kind = kind,
                        rawName = buildImportRawName(relPath, kind),
                        content = text,
                        reloadAfter = false,
                    )
                    if (saved) imported++
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read keys from Flipper SQLite database: ${dbFile.absolutePath}", t)
            throw t
        } finally {
            runCatching { db.close() }
        }
        return imported
    }

    private suspend fun runSuScript(script: String, onAbandoned: () -> Unit): Result<String> =
        RootNfcUidController.executeSuScript(
            scriptDir = context.cacheDir,
            scriptPrefix = "pull_flipper_keys_",
            scriptBody = script,
            timeoutSec = ROOT_PULL_TIMEOUT_SEC,
            failurePrefix = "Root pull failed",
            timeoutMessage = "Root pull timed out",
            onAbandoned = onAbandoned,
        )

    private fun resolveDisplayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            val queried = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx) else null
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) return queried
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun inferKindFromContent(text: String): ItemKind? {
        val header = text.lineSequence().take(8).joinToString("\n")
        return when {
            header.contains("IR signals file", ignoreCase = true) -> ItemKind.IR
            header.contains("Flipper NFC device", ignoreCase = true) -> ItemKind.NFC
            header.contains("Flipper SubGhz", ignoreCase = true) -> ItemKind.SUB_GHZ
            header.contains("Flipper RFID key", ignoreCase = true) -> ItemKind.RFID
            header.contains("Flipper iButton key", ignoreCase = true) -> ItemKind.I_BUTTON
            else -> null
        }
    }

    companion object {
        private const val TAG = "OfficialFlipperBridge"
        private const val STAGE_DIR_PREFIX = "official_flipper_pull_"
        private const val PLAY_STORE_PACKAGE = "com.flipperdevices.app"
        private const val ROOT_PULL_TIMEOUT_SEC = 30L
        internal const val MAX_IMPORT_BYTES = 8 * 1024 * 1024
        private const val DEEPLINK_MFKEY32 = "https://flpr.app/o/mfkey32"
        private const val DEEPLINK_UPDATE = "https://flpr.app/o/update"
        private const val DEEPLINK_FAP_HUB = "https://lab.flipper.net/apps/"

        private val OFFICIAL_PACKAGES = listOf(
            "com.flipperdevices.app",
            "com.flipperdevices.app.dev",
            "com.flipperdevices.app.internal",
        )

        internal fun buildRootPullScript(
            pkg: String,
            stageDirPath: String,
            uid: Int,
        ): String {
            val userId = (uid / 100_000).coerceAtLeast(0)
            return buildString {
                appendLine("set -e")
                RootNfcUidController.appendGlobalMountNamespacePrelude(this)
                RootNfcUidController.appendStageCancelGuard(this, stageDirPath)
                appendLine("""BASE="/data/user/$userId/$pkg"""")
                appendLine("""if [ ! -d "${'$'}BASE" ]; then""")
                appendLine("""  BASE="/data_mirror/data_ce/null/$userId/$pkg"""")
                appendLine("fi")
                if (userId == 0) {
                    appendLine("""if [ ! -d "${'$'}BASE" ]; then""")
                    appendLine("""  BASE="/data/data/$pkg"""")
                    appendLine("fi")
                }
                appendLine("""if [ ! -d "${'$'}BASE" ]; then""")
                appendLine("""  echo "Flipper app data not found" >&2""")
                appendLine("  exit 1")
                appendLine("fi")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""mkdir -p "${'$'}DST/db" "${'$'}DST/keysfiles" "${'$'}DST/loose"""")
                appendLine("""if [ -f "${'$'}BASE/databases/flipper.db" ]; then""")
                appendLine("""  cp "${'$'}BASE/databases/flipper.db" "${'$'}DST/db/flipper.db"""")
                // Omit live -shm so SQLite rebuilds it cleanly from -wal.
                appendLine("  for f in flipper.db-wal flipper.db-journal; do")
                appendLine("""    if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""    if [ -f "${'$'}BASE/databases/${'$'}f" ]; then""")
                appendLine("""      cp "${'$'}BASE/databases/${'$'}f" "${'$'}DST/db/${'$'}f" 2>/dev/null || true""")
                appendLine("    fi")
                appendLine("  done")
                appendLine("fi")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""if [ -d "${'$'}BASE/files/keysfiles" ]; then""")
                appendLine("""  cp -r "${'$'}BASE/files/keysfiles/." "${'$'}DST/keysfiles/" 2>/dev/null || true""")
                appendLine("fi")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""if [ -d "${'$'}BASE/files" ]; then""")
                appendLine("  for ext in ir nfc sub rfid ibtn; do")
                appendLine("""    if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""    find "${'$'}BASE/files" -path "${'$'}BASE/files/keysfiles" -prune -o -type f -iname "*.${'$'}ext" -print 2>/dev/null | while IFS= read -r f; do""")
                appendLine("""      if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""      rel="${'$'}{f#${'$'}BASE/files/}"""")
                appendLine("""      mkdir -p "${'$'}DST/loose/${'$'}(dirname "${'$'}rel")" 2>/dev/null || true""")
                appendLine("""      cp "${'$'}f" "${'$'}DST/loose/${'$'}rel" 2>/dev/null || true""")
                appendLine("    done")
                appendLine("  done")
                appendLine("fi")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""chown -R $uid:$uid "${'$'}DST" 2>/dev/null || true""")
                appendLine("""chmod -R u+rwX "${'$'}DST" 2>/dev/null || true""")
                RootNfcUidController.appendPreserveSelinuxContext(this, refVar = "${'$'}DST", targetVar = "${'$'}DST")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
            }.trimEnd()
        }

        internal fun resolveKeyContentFile(keysFilesDir: File, contentPath: String): File? {
            val normalized = contentPath.replace('\\', '/')
            val marker = "/keysfiles/"
            val relAfterMarker = when {
                normalized.contains(marker) -> normalized.substringAfter(marker).trimStart('/')
                normalized.startsWith("keysfiles/") -> normalized.removePrefix("keysfiles/").trimStart('/')
                else -> null
            }?.takeIf { rel ->
                rel.isNotEmpty() && rel.split('/').none { it.isEmpty() || it == "." || it == ".." }
            }
            val keyHashName = normalized.substringAfterLast('/').takeIf {
                it.isNotEmpty() && it != "." && it != ".."
            }
            return buildList {
                if (relAfterMarker != null) add(File(keysFilesDir, relAfterMarker))
                if (keyHashName != null) add(File(keysFilesDir, keyHashName))
                add(File(contentPath))
            }.firstOrNull { it.isFile }
        }

        internal fun readStreamUtf8Bounded(stream: InputStream, maxBytes: Int = MAX_IMPORT_BYTES): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("File exceeds ${maxBytes / (1024 * 1024)} MB import limit")
                }
                out.write(buf, 0, n)
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }

        internal fun deriveImportRawName(fileName: String, kind: ItemKind): String {
            val trimmed = fileName.trim()
            val ext = ".${kind.extension}"
            return if (trimmed.length > ext.length && trimmed.endsWith(ext, ignoreCase = true)) {
                trimmed.dropLast(ext.length)
            } else {
                trimmed
            }
        }

        internal fun sanitizeSharedFileName(fileName: String): String? {
            val trimmed = fileName.trim()
            if (trimmed.isEmpty()) return "remote_map.txt"
            if (trimmed == "." || trimmed == "..") return null
            val cleaned = trimmed.replace(Regex("[^A-Za-z0-9._\\-]"), "_")
                .trimStart('.')
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            return cleaned
        }

        /**
         * Derives a collision-safe library name from a Flipper relative path, keeping parent
         * folder context (e.g. `TV/Samsung.ir` -> `TV_Samsung`, `Bedroom/Samsung.ir` -> `Bedroom_Samsung`)
         * while stripping standard top-level storage prefixes (`ext/`, `any/`, `${kind.folder}/`).
         */
        internal fun buildImportRawName(relPath: String, kind: ItemKind): String {
            val segments = relPath.replace('\\', '/')
                .split('/')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .toMutableList()
            while (segments.size > 1 && (
                    segments.first().equals("ext", ignoreCase = true) ||
                        segments.first().equals("any", ignoreCase = true) ||
                        segments.first().equals("int", ignoreCase = true) ||
                        segments.first().equals(kind.folder, ignoreCase = true)
                    )
            ) {
                segments.removeAt(0)
            }
            if (segments.isEmpty()) return "Imported_${kind.extension}"
            val last = segments.removeAt(segments.lastIndex)
            val stem = last.substringBeforeLast('.', last).ifBlank { last }
            segments.add(stem)
            return segments.joinToString("_")
        }
    }
}
