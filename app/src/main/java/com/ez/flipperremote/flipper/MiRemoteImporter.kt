package com.ez.flipperremote.flipper

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.compose.runtime.Immutable
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbRepository
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.storage.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class MiRemotePresetRecord(
    val id: Int,
    val name: String,
    val typeId: Int,
    val brandName: String,
    val matchId: String,
    val acBaseHex: String? = null,
) {
    val isAc: Boolean get() = typeId == TYPE_AC
    val isWifiOnly: Boolean get() = typeId >= 10_000

    fun toDeviceCategory(): DeviceCategory = when (typeId) {
        TYPE_TV, TYPE_STB, TYPE_PROJECTOR -> DeviceCategory.TV
        TYPE_AC -> DeviceCategory.AC
        TYPE_FAN -> DeviceCategory.FAN
        TYPE_DVD, TYPE_AUDIO -> DeviceCategory.AUDIO
        TYPE_LIGHT -> DeviceCategory.LIGHT
        else -> DeviceCategory.OTHER_IR
    }

    companion object {
        const val TYPE_TV = 1
        const val TYPE_STB = 2
        const val TYPE_AC = 3
        const val TYPE_DVD = 4
        const val TYPE_PROJECTOR = 5
        const val TYPE_FAN = 6
        const val TYPE_AUDIO = 7
        const val TYPE_CAMERA = 8
        const val TYPE_LIGHT = 9
        const val TYPE_PURIFIER = 10
    }
}

@Immutable
data class MiRemoteImportSummary(
    val importedAcs: Int,
    val importedRemotes: Int,
    val skippedNames: List<String>,
) {
    val totalImported: Int get() = importedAcs + importedRemotes
}

/**
 * Strictly opt-in Root convenience importer for Mi Remote (`com.duokan.phone.remotecontroller`).
 *
 * Reads only the user's own local saved remote list (`databases/ir_data`):
 * - Air Conditioners (`typeIds == 3`): inspects plaintext protocol frame header (`irData.ac.exts["1002"]`)
 *   and brand to generate clean Stateful AC `.ir` files with full interactive thermostat support.
 * - TVs / Fans / Audio (`typeIds != 3`): matches `matchId` against our clean-license MIT Mi Remote /
 *   Kukong catalog (`flipperdevices/IRDB`) without performing any proprietary decryption.
 */
class MiRemoteImporter(private val context: Context) {
    private val importMutex = Mutex()

    fun isMiRemoteInstalled(): Boolean =
        runCatching { context.packageManager.getApplicationInfo(MI_REMOTE_PACKAGE, 0) }.isSuccess

    fun hasSuBinary(): Boolean = RootNfcUidController.hasSuBinary()

    suspend fun importSavedPresetsViaRoot(
        library: LibraryRepository,
        irdb: IrdbRepository,
    ): Result<MiRemoteImportSummary> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            if (!isMiRemoteInstalled()) {
                return@withLock Result.failure(IllegalStateException("Mi Remote not installed"))
            }

            RootNfcUidController.cleanupStaleStageDirs(context.cacheDir, STAGE_DIR_PREFIX)
            val stageDir = File(context.cacheDir, "$STAGE_DIR_PREFIX${UUID.randomUUID()}")
            val scriptAbandoned = AtomicBoolean(false)
            try {
                if (!stageDir.mkdirs() && !stageDir.isDirectory) {
                    return@withLock Result.failure(IllegalStateException("Could not create Mi Remote staging directory"))
                }
                val uid = android.os.Process.myUid()
                val script = buildRootCopyScript(stageDirPath = stageDir.absolutePath, uid = uid)

                val copyResult = runSuScript(script) {
                    scriptAbandoned.set(true)
                    runCatching {
                        if (stageDir.isDirectory) {
                            File(stageDir, RootNfcUidController.STAGE_CANCEL_MARKER).writeText("cancelled\n")
                        }
                    }
                }
                if (copyResult.isFailure) {
                    return@withLock Result.failure(
                        copyResult.exceptionOrNull() ?: IllegalStateException("Root copy failed")
                    )
                }

                val dbFile = File(stageDir, "ir_data.db")
                val records = readRecordsFromSqlite(dbFile)
                val entries = irdb.getEntries()
                var importedAcs = 0
                var importedRemotes = 0
                val skipped = mutableListOf<String>()

                for (rec in records) {
                    if (rec.isWifiOnly) {
                        skipped.add("${rec.name} (Wi-Fi)")
                        continue
                    }
                    if (rec.isAc) {
                        val family = StatefulAcEncoder.detectFamilyFromBaseHex(rec.acBaseHex, rec.brandName)
                        if (family != null) {
                            val content = StatefulAcEncoder.exportSnapshotIrFile(
                                family = family,
                                baseState = AcState(),
                                note = "Migrated from Mi Remote (${rec.brandName} ${rec.matchId})",
                            )
                            val saved = library.saveFileIfContentDistinct(
                                kind = ItemKind.IR,
                                rawName = rec.name,
                                content = content,
                                category = DeviceCategory.AC,
                                reloadAfter = false,
                            )
                            if (saved) importedAcs++
                        } else {
                            skipped.add("${rec.name} (unsupported AC)")
                        }
                        continue
                    }

                    val catalogHit = IrdbIndexEngine.findByMiRemoteMatchId(entries, rec.matchId, rec.brandName)
                        ?: findFallbackCatalogEntry(entries, rec)
                    if (catalogHit != null) {
                        val irText = irdb.fetchIrContent(catalogHit).getOrNull()
                        if (!irText.isNullOrBlank()) {
                            val saved = library.saveFileIfContentDistinct(
                                kind = ItemKind.IR,
                                rawName = rec.name,
                                content = irText,
                                category = rec.toDeviceCategory(),
                                reloadAfter = false,
                            )
                            if (saved) importedRemotes++
                        } else {
                            skipped.add("${rec.name} (download failed)")
                        }
                    } else {
                        skipped.add("${rec.name} (${rec.matchId.ifBlank { "unmatched" }})")
                    }
                }

                if (importedAcs + importedRemotes > 0) {
                    library.reload()
                }
                Result.success(MiRemoteImportSummary(importedAcs, importedRemotes, skipped))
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

    private fun readRecordsFromSqlite(dbFile: File): List<MiRemotePresetRecord> {
        val out = mutableListOf<MiRemotePresetRecord>()
        val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.rawQuery("SELECT id, name, type, info FROM mydevice ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    runCatching {
                        val id = c.getInt(0)
                        val name = c.getString(1)?.trim().orEmpty()
                        val rowType = c.getInt(2)
                        val infoJson = c.getString(3).orEmpty()
                        parseDeviceInfoJson(id, name, rowType, infoJson)
                    }.onFailure { err ->
                        Log.w(TAG, "Skipping malformed Mi Remote DB row", err)
                    }.getOrNull()?.let(out::add)
                }
            }
        } finally {
            runCatching { db.close() }
        }
        return out
    }

    private fun findFallbackCatalogEntry(
        entries: List<com.ez.flipperremote.catalog.IrdbRemoteEntry>,
        rec: MiRemotePresetRecord,
    ): com.ez.flipperremote.catalog.IrdbRemoteEntry? {
        // Samsung IR TVs universally share Samsung32 addr 07:00 across models
        if (rec.typeId == MiRemotePresetRecord.TYPE_TV &&
            rec.brandName.equals("Samsung", ignoreCase = true)
        ) {
            return entries.firstOrNull {
                it.category == "TVs" &&
                    it.brand.equals("Samsung", ignoreCase = true) &&
                    it.totalButtonCount >= 25 &&
                    it.fingerprints.any { fp -> fp.equals("SAMSUNG32:07000000", ignoreCase = true) }
            }
        }
        return null
    }

    private suspend fun runSuScript(script: String, onAbandoned: () -> Unit): Result<String> =
        RootNfcUidController.executeSuScript(
            scriptDir = context.cacheDir,
            scriptPrefix = "import_mi_remote_",
            scriptBody = script,
            timeoutSec = ROOT_TIMEOUT_SEC,
            failurePrefix = "Mi Remote import failed",
            timeoutMessage = "Mi Remote import timed out",
            onAbandoned = onAbandoned,
        )

    companion object {
        private const val TAG = "MiRemoteImporter"
        private const val STAGE_DIR_PREFIX = "mi_remote_import_"
        const val MI_REMOTE_PACKAGE = "com.duokan.phone.remotecontroller"
        private const val ROOT_TIMEOUT_SEC = 30L
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun buildRootCopyScript(stageDirPath: String, uid: Int): String {
            val userId = (uid / 100_000).coerceAtLeast(0)
            return buildString {
                appendLine("set -e")
                RootNfcUidController.appendGlobalMountNamespacePrelude(this)
                RootNfcUidController.appendStageCancelGuard(this, stageDirPath)
                appendLine("""SRC="/data/user/$userId/$MI_REMOTE_PACKAGE/databases/ir_data"""")
                appendLine("""DB="${'$'}DST/ir_data.db"""")
                appendLine("""if [ ! -f "${'$'}SRC" ]; then""")
                appendLine("""  SRC="/data_mirror/data_ce/null/$userId/$MI_REMOTE_PACKAGE/databases/ir_data"""")
                appendLine("fi")
                if (userId == 0) {
                    appendLine("""if [ ! -f "${'$'}SRC" ]; then""")
                    appendLine("""  SRC="/data/data/$MI_REMOTE_PACKAGE/databases/ir_data"""")
                    appendLine("fi")
                }
                appendLine("""if [ ! -f "${'$'}SRC" ]; then""")
                appendLine("""  echo "Mi Remote database not found" >&2""")
                appendLine("  exit 1")
                appendLine("fi")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""cp "${'$'}SRC" "${'$'}DB"""")
                // Copy WAL/journal sidecars, omitting live -shm (SQLite rebuilds -shm cleanly from -wal).
                appendLine("for ext in -wal -journal; do")
                appendLine("""  if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""  if [ -f "${'$'}SRC${'$'}ext" ]; then""")
                appendLine("""    cp "${'$'}SRC${'$'}ext" "${'$'}DB${'$'}ext" 2>/dev/null || true""")
                appendLine("  fi")
                appendLine("done")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("""chown -R $uid:$uid "${'$'}DST" 2>/dev/null || true""")
                appendLine("""chmod -R u+rwX "${'$'}DST" 2>/dev/null || true""")
                RootNfcUidController.appendPreserveSelinuxContext(this, refVar = "${'$'}DST", targetVar = "${'$'}DST")
                appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
            }.trimEnd()
        }

        fun parseDeviceInfoJson(
            id: Int,
            name: String,
            rowType: Int,
            infoJson: String,
        ): MiRemotePresetRecord? {
            if (name.isBlank()) return null
            val obj = runCatching { json.parseToJsonElement(infoJson).jsonObject }.getOrNull() ?: return null
            val typeId = (obj["typeIds"] as? JsonPrimitive)?.intOrNull ?: if (rowType == 99) 10001 else 0
            val brand = (obj["brandName"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val matchId = (obj["matchId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val acBaseHex = runCatching {
                val irData = obj["irData"] as? JsonObject
                val ac = irData?.get("ac") as? JsonObject
                val exts = ac?.get("exts") as? JsonObject
                (exts?.get("1002") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
            return MiRemotePresetRecord(
                id = id,
                name = name,
                typeId = typeId,
                brandName = brand,
                matchId = matchId,
                acBaseHex = acBaseHex,
            )
        }
    }
}
