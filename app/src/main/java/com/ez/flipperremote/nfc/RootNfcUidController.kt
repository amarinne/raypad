package com.ez.flipperremote.nfc

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.ez.flipperremote.interruptingOnCancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TAG = "RootNfcUidController"
private const val ROOT_CMD_TIMEOUT_SEC = 45L
private const val CANCEL_GRACE_MS = 150L
private const val MAX_ROOT_OUTPUT_CHARS = 65_536
private const val WORLD_READABLE_OCTAL = "0644"
private const val RUNTIME_STAGE_DIR = "/dev/.flipper_nfc_uid"
private const val NXP_CONFIG_STATE_CACHE = "/data/vendor/nfc/libnfc-nxpConfigState.bin"
private const val MARKER_BOOT_COUNT_PREFIX = "boot_count="
private const val MARKER_BOOT_ID_PREFIX = "boot_id="
private const val MAX_UMOUNT_ITERATIONS = 5
/** Exit codes of a script ended by a signal, which skips its own rollback trap. */
private val SIGNAL_EXIT_CODES = 129..192
internal const val MOUNT_STARTED_SENTINEL = "__FLIPPER_MOUNT_STARTED__"

class RootNfcUidController private constructor(
    private val workDir: File,
    private val bootCountProvider: () -> Int?,
    private val bootIdProvider: () -> String?,
    private val nxpCandidates: List<String>,
    private val nciCandidates: List<String>,
    private val scriptRunnerOverride: ((String) -> Result<String>)?,
) {
    constructor(context: Context) : this(
        workDir = resolveWorkDir(context.applicationContext),
        bootCountProvider = {
            runCatching {
                Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT)
            }.getOrNull()?.takeIf { it >= 0 }
        },
        bootIdProvider = { readKernelBootId() },
        nxpCandidates = NXP_CONFIG_CANDIDATES,
        nciCandidates = NCI_CONFIG_CANDIDATES,
        scriptRunnerOverride = null,
    )

    private val stateMutex = Mutex()
    private val markerFile = File(workDir, "active.marker")
    private val activeCardFile = File(workDir, "active_card.txt")
    private val stockNxpFile = File(workDir, "stock_libnfc-nxp.conf")
    private val stockNciFile = File(workDir, "stock_libnfc-nci.conf")

    @Volatile
    private var cachedOverrideInitialized: Boolean = false

    @Volatile
    private var cachedOverrideActive: Boolean = false

    @Volatile
    private var cachedActiveCard: PersistedOverrideCard? = null

    fun hasSuBinary(): Boolean = Companion.hasSuBinary()

    fun peekActiveOverrideCard(): PersistedOverrideCard? {
        if (cachedOverrideInitialized) return if (cachedOverrideActive) cachedActiveCard else null
        return readActiveOverrideCard()
    }

    suspend fun requestRootAccess(): Result<Unit> = withContext(Dispatchers.IO) {
        executeSuCommand(
            command = "id",
            timeoutSec = ROOT_CMD_TIMEOUT_SEC,
            failurePrefix = "Root access denied",
            timeoutMessage = "Root request timed out",
        ).map { Unit }
    }

    fun isOverrideActive(): Boolean {
        if (!markerFile.exists()) {
            updateCache(active = false, card = null)
            return false
        }
        // A damaged marker still means a mount may be live, so keep offering rollback until it is verified or expires.
        val parsed = runCatching { parseMarker(markerFile.readText()) }
            .getOrDefault(ParsedMarker(targets = emptyList(), bootCount = null))
        val currentBootCount = bootCountProvider()
        if (currentBootCount != null && parsed.bootCount != null && parsed.bootCount != currentBootCount) {
            clearLocalStateFiles()
            return false
        }
        val currentBootId = bootIdProvider()
        if (!currentBootId.isNullOrBlank() && !parsed.bootId.isNullOrBlank() && parsed.bootId != currentBootId) {
            clearLocalStateFiles()
            return false
        }
        // Do NOT delete the marker based on the app's own /proc/mounts view: bind-mounts live
        // in init's global mount namespace (PID 1), which may differ from the app namespace.
        // Only a verified restoreStockConfig() or a reboot (BOOT_COUNT / boot_id change) removes the marker.
        val card = if (activeCardFile.exists()) {
            runCatching { decodeActiveOverrideCard(activeCardFile.readText()) }.getOrNull()
        } else {
            null
        }
        updateCache(active = true, card = card)
        return true
    }

    fun readActiveOverrideCard(): PersistedOverrideCard? {
        if (!isOverrideActive()) return null
        return cachedActiveCard
    }

    suspend fun applyStaticUid(
        card: NfcCardProfile,
        keepIsoDepSak: Boolean,
    ): Result<String> = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val hadActiveOverride = isOverrideActive()
            val prevParsedTargets = if (hadActiveOverride && markerFile.exists()) {
                runCatching { parseMarker(markerFile.readText()).targets }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val nxpTarget = findNxpConfigTarget()
                ?: return@withLock Result.failure(
                    IllegalStateException("No compatible NXP libnfc-nxp.conf found on this device"),
                )
            val nxpTargetPath = canonicalizePath(nxpTarget)
            val originalNxp = readOrCacheStockConfig(
                liveTarget = nxpTarget,
                stockCache = stockNxpFile,
                overrideAlreadyActive = hadActiveOverride,
            ).getOrElse { err ->
                return@withLock Result.failure(err)
            }
            val request = NxpNciConfigPatcher.PatchRequest(
                uidBytes = FlipperNfcCardParser.hexToBytes(card.uidHex),
                atqaBytes = card.atqaHex?.let(FlipperNfcCardParser::hexToBytes),
                sakByte = card.sakHex?.let(FlipperNfcCardParser::hexToBytes)?.firstOrNull(),
                keepIsoDepSak = keepIsoDepSak,
                atqaIsMsbFirst = true,
            )
            val patchedNxpText = NxpNciConfigPatcher.patchNxpConf(originalNxp, request)
                .getOrElse { return@withLock Result.failure(it) }

            workDir.mkdirs()
            val stagedNxp = File(workDir, "libnfc-nxp.conf").apply { writeText(patchedNxpText) }
            val mountedTargets = linkedSetOf(nxpTargetPath)
            val nciTarget = findNciConfigTarget()
            val nciTargetPath = nciTarget?.let(::canonicalizePath)
            val stagedNci = if (nciTarget != null && nciTargetPath != null) {
                readOrCacheStockConfig(
                    liveTarget = nciTarget,
                    stockCache = stockNciFile,
                    overrideAlreadyActive = hadActiveOverride,
                ).getOrNull()?.let { text ->
                    mountedTargets.add(nciTargetPath)
                    File(workDir, "libnfc-nci.conf").apply {
                        writeText(NxpNciConfigPatcher.patchNciConf(text))
                    }
                }
            } else {
                null
            }
            // Preserve any previously mounted target (e.g. nciTarget) if re-reading it failed on switch.
            if (hadActiveOverride) {
                prevParsedTargets.forEach { mountedTargets.add(it) }
            }
            val script = buildMountScript(
                stagedNxp = stagedNxp.absolutePath,
                nxpTarget = nxpTargetPath,
                stagedNci = stagedNci?.absolutePath,
                nciTarget = nciTargetPath,
            )
            val newPersistedCard = PersistedOverrideCard(
                id = card.id,
                title = card.title,
                keepIsoDepSak = keepIsoDepSak,
                targetConfigPath = nxpTargetPath,
            )
            val newMarkerText = encodeMarker(mountedTargets.toList(), bootCountProvider(), bootIdProvider())
            val newActiveCardText = encodeActiveOverrideCard(newPersistedCard)

            // Record the override before mounting: if the app dies or the script is cancelled mid-way,
            // the next launch still knows that the stock config must be restored.
            val prevCard = cachedActiveCard
            val prevMarkerText = if (hadActiveOverride) runCatching { markerFile.readText() }.getOrNull() else null
            val prevActiveCardText = if (hadActiveOverride) runCatching { activeCardFile.readText() }.getOrNull() else null
            runCatching {
                replaceFileText(activeCardFile, newActiveCardText)
                replaceFileText(markerFile, newMarkerText)
            }.onFailure { err ->
                if (hadActiveOverride) {
                    restoreActiveCardText(prevActiveCardText)
                } else {
                    clearLocalStateFiles()
                }
                return@withLock Result.failure(IllegalStateException("Could not save NFC rollback state", err))
            }
            updateCache(active = true, card = newPersistedCard)

            runRootScript(script).fold(
                onSuccess = {
                    runCatching { Log.i(TAG, "Applied ${card.uidHex} to $nxpTargetPath") }
                    Result.success(nxpTargetPath)
                },
                onFailure = { err ->
                    // When a bind-mount may be live, the marker stays so restoreStockConfig can unmount it.
                    if (!shouldRetainMarkerOnFailure(err)) {
                        if (hadActiveOverride) {
                            prevMarkerText?.let { runCatching { replaceFileText(markerFile, it) } }
                            restoreActiveCardText(prevActiveCardText)
                            updateCache(active = true, card = prevCard)
                        } else {
                            clearLocalStateFiles()
                        }
                    }
                    Result.failure(err)
                },
            )
        }
    }

    suspend fun restoreStockConfig(): Result<Unit> = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val markerTargets = if (markerFile.exists()) {
                runCatching { parseMarker(markerFile.readText()).targets }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val targets = if (markerTargets.isNotEmpty()) {
                markerTargets
            } else {
                DEFAULT_RESTORE_TARGETS.filter { File(it).exists() }.map { canonicalizePath(File(it)) }.distinct()
            }
            runRootScript(buildRestoreScript(targets)).map {
                clearLocalStateFiles()
                runCatching { Log.i(TAG, "Restored stock NFC config") }
                Unit
            }
        }
    }

    private fun updateCache(active: Boolean, card: PersistedOverrideCard?) {
        cachedOverrideActive = active
        cachedActiveCard = if (active) card else null
        cachedOverrideInitialized = true
    }

    private fun readOrCacheStockConfig(
        liveTarget: File,
        stockCache: File,
        overrideAlreadyActive: Boolean,
    ): Result<String> = runCatching {
        if (overrideAlreadyActive && stockCache.isFile) {
            stockCache.readText()
        } else {
            val stockText = liveTarget.readText()
            workDir.mkdirs()
            stockCache.writeText(stockText)
            stockText
        }
    }

    /** Replaces [target] by rename, so a killed process never leaves a half-written file. */
    private fun replaceFileText(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) throw java.io.IOException("Could not replace ${target.name}")
    }

    private fun restoreActiveCardText(previous: String?) {
        runCatching { if (previous != null) replaceFileText(activeCardFile, previous) else activeCardFile.delete() }
    }

    private fun clearLocalStateFiles() {
        runCatching { if (markerFile.exists()) markerFile.delete() }
        runCatching { if (activeCardFile.exists()) activeCardFile.delete() }
        runCatching { if (stockNxpFile.exists()) stockNxpFile.delete() }
        runCatching { if (stockNciFile.exists()) stockNciFile.delete() }
        updateCache(active = false, card = null)
    }

    private fun canonicalizePath(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun findNxpConfigTarget(): File? =
        nxpCandidates.map(::File).firstOrNull { it.exists() && it.canRead() }

    private fun findNciConfigTarget(): File? =
        nciCandidates.map(::File).firstOrNull { it.exists() && it.canRead() }

    internal fun buildMountScript(
        stagedNxp: String,
        nxpTarget: String,
        stagedNci: String?,
        nciTarget: String?,
    ): String = buildString {
        appendLine("set -e")
        appendGlobalMountNamespacePrelude(this)
        appendLine("MOUNTED_PATHS=''")
        appendLine("rollback_mounts() {")
        appendLine("  rc=\$?")
        appendLine("  if [ \"\$rc\" -ne 0 ] && [ -n \"\$MOUNTED_PATHS\" ]; then")
        appendLine("    for p in \$MOUNTED_PATHS; do")
        appendLine("      umount \"\$p\" 2>/dev/null || true")
        appendLine("    done")
        appendLine("  fi")
        appendLine("  exit \"\$rc\"")
        appendLine("}")
        appendLine("trap rollback_mounts EXIT")
        appendLine("mkdir -p '$RUNTIME_STAGE_DIR'")
        appendLine("chmod 0755 '$RUNTIME_STAGE_DIR'")
        val runtimeNxp = "$RUNTIME_STAGE_DIR/libnfc-nxp.conf"
        appendBindMountCommands(
            this,
            sourcePath = stagedNxp,
            runtimePath = runtimeNxp,
            targetPath = nxpTarget,
            emitStartedSentinel = true,
        )
        if (stagedNci != null && nciTarget != null) {
            val runtimeNci = "$RUNTIME_STAGE_DIR/libnfc-nci.conf"
            appendBindMountCommands(
                this,
                sourcePath = stagedNci,
                runtimePath = runtimeNci,
                targetPath = nciTarget,
                emitStartedSentinel = false,
            )
        }
        appendLine("trap - EXIT")
        appendRestartNfcCommands(this)
    }

    private fun appendBindMountCommands(
        sb: StringBuilder,
        sourcePath: String,
        runtimePath: String,
        targetPath: String,
        emitStartedSentinel: Boolean,
    ) {
        sb.appendLine("RESOLVED_TARGET=\"\$(readlink -f '$targetPath' 2>/dev/null || printf '%s' '$targetPath')\"")
        sb.appendLine("TRIES=0")
        sb.appendLine("while grep -Fq \" \$RESOLVED_TARGET \" /proc/mounts 2>/dev/null && [ \"\$TRIES\" -lt $MAX_UMOUNT_ITERATIONS ]; do")
        sb.appendLine("  umount \"\$RESOLVED_TARGET\" 2>/dev/null || break")
        sb.appendLine("  TRIES=\$((TRIES + 1))")
        sb.appendLine("done")
        sb.appendLine("cp '$sourcePath' '$runtimePath'")
        sb.appendLine("chmod $WORLD_READABLE_OCTAL '$runtimePath'")
        sb.appendLine(
            "CTX=\"\$(stat -c %C \"\$RESOLVED_TARGET\" 2>/dev/null || ls -Zd \"\$RESOLVED_TARGET\" 2>/dev/null | awk '{print \$1}')\""
        )
        sb.appendLine("if [ -n \"\$CTX\" ] && [ \"\$CTX\" != '?' ]; then")
        sb.appendLine("  chcon \"\$CTX\" '$runtimePath' 2>/dev/null || true")
        sb.appendLine("else")
        sb.appendLine("  case \"\$RESOLVED_TARGET\" in")
        sb.appendLine("    /vendor/*|/odm/*) chcon u:object_r:vendor_configs_file:s0 '$runtimePath' 2>/dev/null || true ;;")
        sb.appendLine("    /system/*) chcon u:object_r:system_file:s0 '$runtimePath' 2>/dev/null || true ;;")
        sb.appendLine("  esac")
        sb.appendLine("fi")
        sb.appendLine("mount -o bind '$runtimePath' \"\$RESOLVED_TARGET\"")
        sb.appendLine("MOUNTED_PATHS=\"\$MOUNTED_PATHS \$RESOLVED_TARGET\"")
        if (emitStartedSentinel) {
            sb.appendLine("echo '$MOUNT_STARTED_SENTINEL'")
        }
    }

    private suspend fun runRootScript(scriptBody: String): Result<String> {
        scriptRunnerOverride?.let { runner ->
            return runner(scriptBody).onSuccess { markRootAccessConfirmed() }
        }
        return executeSuScript(
            scriptDir = workDir,
            scriptPrefix = "apply_nfc_",
            scriptBody = scriptBody,
            timeoutSec = ROOT_CMD_TIMEOUT_SEC,
            failurePrefix = "Root NFC failed",
            timeoutMessage = "Root NFC timed out",
            trackMountSentinel = true,
        ).onFailure { err ->
            runCatching { Log.e(TAG, "Root NFC script failed", err) }
        }
    }

    internal data class ParsedMarker(
        val targets: List<String>,
        val bootCount: Int?,
        val bootId: String? = null,
    )

    internal class RootCommandException(
        message: String,
        val mountStarted: Boolean,
        cause: Throwable? = null,
    ) : IllegalStateException(message, cause)

    companion object {
        @Volatile
        private var rootConfirmed: Boolean = false

        fun isRootAccessConfirmed(): Boolean = rootConfirmed

        fun markRootAccessConfirmed() {
            rootConfirmed = true
        }

        val SU_PATHS = listOf(
            "/product/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/vendor/bin/su",
            "/sbin/su",
            "/su/bin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
        )
        private val NXP_CONFIG_CANDIDATES = listOf(
            "/odm/etc/libnfc-nxp.conf",
            "/vendor/etc/libnfc-nxp.conf",
            "/vendor/etc/libnfc-SN220.conf",
            "/vendor/etc/libnfc-SN220_38_4MHZ.conf",
            "/vendor/etc/libnfc-SN220_19_2MHZ.conf",
        )
        private val NCI_CONFIG_CANDIDATES = listOf(
            "/odm/etc/libnfc-nci.conf",
            "/vendor/etc/libnfc-nci.conf",
            "/system/etc/libnfc-nci.conf",
        )
        internal val DEFAULT_RESTORE_TARGETS = listOf(
            "/odm/etc/libnfc-nxp.conf",
            "/odm/etc/libnfc-nci.conf",
            "/vendor/etc/libnfc-nxp.conf",
            "/vendor/etc/libnfc-nci.conf",
            "/system/etc/libnfc-nci.conf",
            "/vendor/etc/libnfc-SN220.conf",
            "/vendor/etc/libnfc-SN220_38_4MHZ.conf",
            "/vendor/etc/libnfc-SN220_19_2MHZ.conf",
        )

        private fun resolveWorkDir(appContext: Context): File {
            val targetDir = File(appContext.noBackupFilesDir, "nfc_root_uid")
            val legacyDir = File(appContext.filesDir, "nfc_root_uid")
            if (legacyDir.isDirectory && !File(targetDir, "active.marker").exists()) {
                runCatching {
                    targetDir.mkdirs()
                    for (name in listOf("active.marker", "active_card.txt", "stock_libnfc-nxp.conf", "stock_libnfc-nci.conf")) {
                        val src = File(legacyDir, name)
                        val dst = File(targetDir, name)
                        if (src.isFile && !dst.exists()) {
                            src.copyTo(dst, overwrite = true)
                        }
                    }
                    legacyDir.deleteRecursively()
                }
            }
            return targetDir
        }

        private fun readKernelBootId(): String? = runCatching {
            File("/proc/sys/kernel/random/boot_id").takeIf { it.isFile && it.canRead() }
                ?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()

        fun hasSuBinary(): Boolean {
            if (isRootAccessConfirmed()) return true
            if (SU_PATHS.any { File(it).exists() }) return true
            val pathEnv = System.getenv("PATH").orEmpty()
            return pathEnv.split(File.pathSeparatorChar)
                .filter { it.isNotBlank() }
                .any { dir -> File(dir, "su").exists() }
        }

        internal fun createForTesting(
            workDir: File,
            bootCountProvider: () -> Int? = { null },
            bootIdProvider: () -> String? = { null },
            nxpCandidates: List<String> = emptyList(),
            nciCandidates: List<String> = emptyList(),
            scriptRunner: (String) -> Result<String>,
        ): RootNfcUidController = RootNfcUidController(
            workDir = workDir,
            bootCountProvider = bootCountProvider,
            bootIdProvider = bootIdProvider,
            nxpCandidates = nxpCandidates,
            nciCandidates = nciCandidates,
            scriptRunnerOverride = scriptRunner,
        )

        internal fun encodeMarker(
            targets: List<String>,
            bootCount: Int?,
            bootId: String? = null,
        ): String = buildString {
            if (bootCount != null) {
                appendLine("$MARKER_BOOT_COUNT_PREFIX$bootCount")
            }
            if (!bootId.isNullOrBlank()) {
                appendLine("$MARKER_BOOT_ID_PREFIX${bootId.trim()}")
            }
            for (target in targets) {
                appendLine(target)
            }
        }.trimEnd()

        internal fun parseMarker(raw: String): ParsedMarker {
            var bootCount: Int? = null
            var bootId: String? = null
            val targets = mutableListOf<String>()
            for (rawLine in raw.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                when {
                    line.startsWith(MARKER_BOOT_COUNT_PREFIX) -> {
                        bootCount = line.removePrefix(MARKER_BOOT_COUNT_PREFIX).trim().toIntOrNull()
                    }
                    line.startsWith(MARKER_BOOT_ID_PREFIX) -> {
                        bootId = line.removePrefix(MARKER_BOOT_ID_PREFIX).trim().takeIf { it.isNotEmpty() }
                    }
                    line.startsWith("/") -> targets.add(line)
                }
            }
            return ParsedMarker(targets = targets, bootCount = bootCount, bootId = bootId)
        }

        internal fun buildRestoreScript(targets: List<String>): String = buildString {
            appendGlobalMountNamespacePrelude(this)
            appendLine("RESTORE_FAIL=0")
            for (target in targets) {
                appendLine("RESOLVED=\"\$(readlink -f '$target' 2>/dev/null || printf '%s' '$target')\"")
                appendLine("TRIES=0")
                appendLine("while grep -Fq \" \$RESOLVED \" /proc/mounts 2>/dev/null && [ \"\$TRIES\" -lt $MAX_UMOUNT_ITERATIONS ]; do")
                appendLine("  umount \"\$RESOLVED\" || break")
                appendLine("  TRIES=\$((TRIES + 1))")
                appendLine("done")
                appendLine("if grep -Fq \" \$RESOLVED \" /proc/mounts 2>/dev/null; then")
                appendLine("  RESTORE_FAIL=1")
                appendLine("fi")
            }
            appendLine("if [ \"\$RESTORE_FAIL\" -ne 0 ]; then")
            appendLine("  echo 'Failed to unmount stock NFC config target' >&2")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("rm -r -- '$RUNTIME_STAGE_DIR' 2>/dev/null || true")
            appendRestartNfcCommands(this)
        }

        internal fun appendGlobalMountNamespacePrelude(sb: StringBuilder) {
            // Re-exec in init's mount namespace so bind-mounts and cross-app /data/user paths
            // are visible regardless of Android 11+ per-app mount-namespace isolation.
            sb.appendLine("if [ \"\$(readlink /proc/self/ns/mnt 2>/dev/null)\" != \"\$(readlink /proc/1/ns/mnt 2>/dev/null)\" ]; then")
            sb.appendLine("  if command -v nsenter >/dev/null 2>&1; then")
            sb.appendLine("    exec nsenter -t 1 -m -- sh \"\$0\"")
            sb.appendLine("  elif [ -x /system/bin/nsenter ]; then")
            sb.appendLine("    exec /system/bin/nsenter -t 1 -m -- sh \"\$0\"")
            sb.appendLine("  elif command -v toybox >/dev/null 2>&1 && toybox nsenter --help >/dev/null 2>&1; then")
            sb.appendLine("    exec toybox nsenter -t 1 -m -- sh \"\$0\"")
            sb.appendLine("  else")
            sb.appendLine("    echo 'Cannot enter global mount namespace (nsenter unavailable)' >&2")
            sb.appendLine("    exit 1")
            sb.appendLine("  fi")
            sb.appendLine("fi")
        }

        internal fun appendPreserveSelinuxContext(sb: StringBuilder, refVar: String, targetVar: String) {
            sb.appendLine(
                "CTX=\"\$(stat -c %C \"$refVar\" 2>/dev/null || ls -Zd \"$refVar\" 2>/dev/null | awk '{print \$1}')\""
            )
            sb.appendLine("if [ -n \"\$CTX\" ] && [ \"\$CTX\" != '?' ]; then")
            sb.appendLine("  chcon -R \"\$CTX\" \"$targetVar\" 2>/dev/null || true")
            sb.appendLine("fi")
        }

        internal const val STAGE_CANCEL_MARKER = ".cancelled"
        internal const val STALE_STAGE_MAX_AGE_MS = 120_000L

        /**
         * Guards a root staging directory against mid-run cancellation or failure: refuses to start if
         * already cancelled/missing, and registers an EXIT trap that removes `$DST` as root whenever
         * the script exits non-zero or the app has written `$DST/.cancelled`.
         */
        internal fun appendStageCancelGuard(sb: StringBuilder, stageDirPath: String) {
            sb.appendLine("""DST="$stageDirPath"""")
            sb.appendLine("""CANCEL="${'$'}DST/$STAGE_CANCEL_MARKER"""")
            sb.appendLine("""if [ ! -d "${'$'}DST" ]; then""")
            sb.appendLine("  exit 130")
            sb.appendLine("fi")
            sb.appendLine("cleanup_stage() {")
            sb.appendLine("  rc=${'$'}?")
            sb.appendLine("  trap - EXIT HUP INT TERM")
            sb.appendLine("""  if [ "${'$'}rc" -ne 0 ] || [ -f "${'$'}CANCEL" ]; then""")
            sb.appendLine("""    chmod -R u+w "${'$'}DST" 2>/dev/null || true""")
            sb.appendLine("""    rm -r -- "${'$'}DST" 2>/dev/null || true""")
            sb.appendLine("  fi")
            sb.appendLine("""  exit "${'$'}rc"""")
            sb.appendLine("}")
            sb.appendLine("trap cleanup_stage EXIT")
            sb.appendLine("trap 'exit 130' HUP INT TERM")
            sb.appendLine("""if [ -f "${'$'}CANCEL" ]; then""")
            sb.appendLine("  exit 130")
            sb.appendLine("fi")
        }

        internal fun cleanupStaleStageDirs(
            cacheDir: File,
            prefix: String,
            maxAgeMs: Long = STALE_STAGE_MAX_AGE_MS,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            val dirs = cacheDir.listFiles { file -> file.isDirectory && file.name.startsWith(prefix) } ?: return
            for (dir in dirs) {
                val cancelMarker = File(dir, STAGE_CANCEL_MARKER)
                val referenceTime = if (cancelMarker.isFile) {
                    maxOf(dir.lastModified(), cancelMarker.lastModified())
                } else {
                    dir.lastModified()
                }
                if (nowMs - referenceTime >= maxAgeMs) {
                    runCatching { dir.deleteRecursively() }
                }
            }
        }

        internal val suExecLock = Any()
        private val suExecMutex = Mutex()

        private class SuCancelState(
            private val onAbandoned: (() -> Unit)? = null,
        ) {
            private val lock = Any()
            private val abandonedLock = Any()
            private var abandoned: Boolean = false
            private var cancelled: Boolean = false
            private var completed: Boolean = false
            private var activeProcess: Process? = null
            private var waitingThread: Thread? = null

            fun isCancelled(): Boolean = synchronized(lock) { cancelled }

            fun notifyAbandonedOnce() {
                synchronized(abandonedLock) {
                    if (!abandoned) {
                        abandoned = true
                        runCatching { onAbandoned?.invoke() }
                    }
                }
            }

            /** Returns false if already cancelled before the process could be registered. */
            fun registerProcess(proc: Process): Boolean = synchronized(lock) {
                if (cancelled) {
                    false
                } else {
                    activeProcess = proc
                    true
                }
            }

            fun beginWait(thread: Thread) {
                synchronized(lock) {
                    if (cancelled) throw CancellationException("Root command cancelled")
                    waitingThread = thread
                }
            }

            fun endWait(finishedNormally: Boolean) {
                synchronized(lock) {
                    waitingThread = null
                    if (cancelled) {
                        Thread.interrupted()
                    } else if (finishedNormally) {
                        completed = true
                        activeProcess = null
                    }
                }
            }

            fun cancelNow() {
                val procToStop = synchronized(lock) {
                    if (completed) return
                    cancelled = true
                    activeProcess
                }
                if (procToStop != null) {
                    notifyAbandonedOnce()
                    terminateProcess(procToStop)
                }
                synchronized(lock) {
                    waitingThread?.interrupt()
                }
            }
        }

        private fun terminateProcess(proc: Process) {
            runCatching { proc.outputStream.close() }
            runCatching { proc.destroy() }
            runCatching { proc.waitFor(CANCEL_GRACE_MS, TimeUnit.MILLISECONDS) }
            if (runCatching { proc.isAlive }.getOrDefault(false)) {
                runCatching { proc.destroyForcibly() }
            }
            runCatching { proc.inputStream.close() }
        }

        internal fun resolveSuBinary(): String {
            SU_PATHS.firstOrNull { File(it).canExecute() }?.let { return it }
            val pathEnv = System.getenv("PATH").orEmpty()
            pathEnv.split(File.pathSeparatorChar)
                .filter { it.isNotBlank() }
                .map { File(it, "su") }
                .firstOrNull { it.canExecute() }
                ?.let { return it.absolutePath }
            return "su"
        }

        internal suspend fun executeSuScript(
            scriptDir: File,
            scriptPrefix: String,
            scriptBody: String,
            timeoutSec: Long,
            failurePrefix: String,
            timeoutMessage: String,
            trackMountSentinel: Boolean = false,
            onAbandoned: (() -> Unit)? = null,
            processFactory: (String) -> Process = ::startSuProcess,
        ): Result<String> = suExecMutex.withLock {
            scriptDir.mkdirs()
            val scriptFile = File(scriptDir, "${scriptPrefix}${UUID.randomUUID()}.sh")
            try {
                scriptFile.writeText(scriptBody)
                runSuCancellable(
                    command = "sh '${scriptFile.absolutePath}'",
                    timeoutSec = timeoutSec,
                    failurePrefix = failurePrefix,
                    timeoutMessage = timeoutMessage,
                    trackMountSentinel = trackMountSentinel,
                    onAbandoned = onAbandoned,
                    processFactory = processFactory,
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                runCatching { scriptFile.delete() }
            }
        }

        private fun startSuProcess(command: String): Process =
            ProcessBuilder(resolveSuBinary(), "-c", command)
                .redirectErrorStream(true)
                .start()

        internal suspend fun executeSuCommand(
            command: String,
            timeoutSec: Long,
            failurePrefix: String,
            timeoutMessage: String,
            processFactory: (String) -> Process = ::startSuProcess,
        ): Result<String> = suExecMutex.withLock {
            runSuCancellable(
                command = command,
                timeoutSec = timeoutSec,
                failurePrefix = failurePrefix,
                timeoutMessage = timeoutMessage,
                trackMountSentinel = false,
                onAbandoned = null,
                processFactory = processFactory,
            )
        }

        internal fun executeSuCommandBlocking(
            command: String,
            timeoutSec: Long,
            failurePrefix: String,
            timeoutMessage: String,
        ): Result<String> = runSuBlocking(
            command = command,
            timeoutSec = timeoutSec,
            failurePrefix = failurePrefix,
            timeoutMessage = timeoutMessage,
            trackMountSentinel = false,
            cancelState = null,
        )

        private suspend fun runSuCancellable(
            command: String,
            timeoutSec: Long,
            failurePrefix: String,
            timeoutMessage: String,
            trackMountSentinel: Boolean,
            onAbandoned: (() -> Unit)?,
            processFactory: (String) -> Process,
        ): Result<String> {
            val cancelState = SuCancelState(onAbandoned)
            return interruptingOnCancel(interrupt = cancelState::cancelNow) {
                withContext(Dispatchers.IO) {
                    runSuBlocking(
                        command = command,
                        timeoutSec = timeoutSec,
                        failurePrefix = failurePrefix,
                        timeoutMessage = timeoutMessage,
                        trackMountSentinel = trackMountSentinel,
                        cancelState = cancelState,
                        processFactory = processFactory,
                    )
                }
            }
        }

        private fun runSuBlocking(
            command: String,
            timeoutSec: Long,
            failurePrefix: String,
            timeoutMessage: String,
            trackMountSentinel: Boolean,
            cancelState: SuCancelState?,
            processFactory: (String) -> Process = ::startSuProcess,
        ): Result<String> = synchronized(suExecLock) {
            var proc: Process? = null
            try {
                if (cancelState?.isCancelled() == true) {
                    throw CancellationException("Root command cancelled")
                }
                val started = try {
                    processFactory(command)
                } catch (err: java.io.IOException) {
                    val ex = if (trackMountSentinel) {
                        RootCommandException("Root access unavailable", mountStarted = false, cause = err)
                    } else {
                        IllegalStateException("Root access unavailable", err)
                    }
                    return@synchronized Result.failure(ex)
                }
                proc = started
                if (cancelState != null && !cancelState.registerProcess(started)) {
                    cancelState.notifyAbandonedOnce()
                    terminateProcess(started)
                    throw CancellationException("Root command cancelled")
                }
                runCatching { started.outputStream.close() }
                val outBuf = StringBuffer()
                val reader = Thread {
                    runCatching {
                        started.inputStream.bufferedReader().use { r ->
                            val buf = CharArray(1024)
                            while (true) {
                                val n = r.read(buf)
                                if (n < 0) break
                                val remaining = MAX_ROOT_OUTPUT_CHARS - outBuf.length
                                if (remaining > 0) {
                                    outBuf.append(buf, 0, minOf(n, remaining))
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                var finished = false
                cancelState?.beginWait(Thread.currentThread())
                try {
                    finished = started.waitFor(timeoutSec, TimeUnit.SECONDS)
                } finally {
                    cancelState?.endWait(finishedNormally = finished)
                }
                if (cancelState?.isCancelled() == true) {
                    throw CancellationException("Root command cancelled")
                }
                if (!finished) {
                    cancelState?.notifyAbandonedOnce()
                    terminateProcess(started)
                    reader.join(1_000L)
                    if (cancelState?.isCancelled() == true) {
                        throw CancellationException("Root command cancelled")
                    }
                    val ex = if (trackMountSentinel) {
                        // Killing the su client does not stop the root shell, so the mount can still happen.
                        RootCommandException(message = timeoutMessage, mountStarted = true)
                    } else {
                        IllegalStateException(timeoutMessage)
                    }
                    return@synchronized Result.failure(ex)
                }
                reader.join(2_000L)
                if (cancelState?.isCancelled() == true) {
                    throw CancellationException("Root command cancelled")
                }
                val rawOutput = outBuf.toString()
                val code = started.exitValue()
                val mountStarted = trackMountSentinel &&
                    (rawOutput.contains(MOUNT_STARTED_SENTINEL) || code in SIGNAL_EXIT_CODES)
                val output = if (trackMountSentinel) {
                    rawOutput.replace(MOUNT_STARTED_SENTINEL, "").trim()
                } else {
                    rawOutput.trim()
                }
                if (code != 0) {
                    val msg = formatRootFailure(failurePrefix, output, code)
                    val ex = if (trackMountSentinel) {
                        RootCommandException(message = msg, mountStarted = mountStarted)
                    } else {
                        IllegalStateException(msg)
                    }
                    return@synchronized Result.failure(ex)
                }
                markRootAccessConfirmed()
                Result.success(output)
            } catch (e: CancellationException) {
                if (proc != null) {
                    if (cancelState != null) {
                        cancelState.notifyAbandonedOnce()
                    } else {
                        terminateProcess(proc)
                    }
                }
                throw e
            } catch (e: InterruptedException) {
                if (cancelState?.isCancelled() == true) {
                    if (proc != null) cancelState.notifyAbandonedOnce()
                    throw CancellationException("Root command cancelled")
                }
                if (proc != null) {
                    cancelState?.notifyAbandonedOnce()
                    terminateProcess(proc)
                }
                Thread.currentThread().interrupt()
                throw CancellationException("Root command interrupted")
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

        internal fun formatRootFailure(
            prefix: String,
            output: String,
            exitCode: Int? = null,
        ): String {
            val trimmed = output.trim()
            if (trimmed.equals("Permission denied", ignoreCase = true) ||
                trimmed.contains("permission denied", ignoreCase = true) ||
                trimmed.contains("not allowed to su", ignoreCase = true)
            ) {
                return "Root access denied"
            }
            if (trimmed.isEmpty()) {
                return if (exitCode == null || exitCode == 13 || exitCode == 126 || exitCode == 255) {
                    "Root access denied"
                } else {
                    "$prefix (exit $exitCode)"
                }
            }
            return "$prefix: $trimmed"
        }

        internal fun shouldRetainMarkerOnFailure(err: Throwable): Boolean =
            (err as? RootCommandException)?.mountStarted ?: true

        internal fun encodeActiveOverrideCard(card: PersistedOverrideCard): String = buildString {
            appendLine(card.id.replace('\n', ' '))
            appendLine(card.title.replace('\n', ' '))
            appendLine("keepIsoDepSak=${card.keepIsoDepSak}")
            append("targetConfigPath=${card.targetConfigPath.replace('\n', ' ')}")
        }

        internal fun decodeActiveOverrideCard(raw: String): PersistedOverrideCard? {
            val lines = raw.lines()
            val id = lines.getOrNull(0)?.trim().orEmpty()
            val title = lines.getOrNull(1)?.trim().orEmpty()
            if (id.isEmpty() && title.isEmpty()) return null
            var keepIsoDepSak = false
            var targetConfigPath = ""
            for (line in lines.drop(2)) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("keepIsoDepSak=") -> {
                        keepIsoDepSak = trimmed.removePrefix("keepIsoDepSak=").equals("true", ignoreCase = true)
                    }
                    trimmed.startsWith("targetConfigPath=") -> {
                        targetConfigPath = trimmed.removePrefix("targetConfigPath=")
                    }
                }
            }
            return PersistedOverrideCard(
                id = id,
                title = title,
                keepIsoDepSak = keepIsoDepSak,
                targetConfigPath = targetConfigPath,
            )
        }

        private fun appendRestartNfcCommands(sb: StringBuilder) {
            sb.appendLine("rm -- '$NXP_CONFIG_STATE_CACHE' 2>/dev/null || true")
            sb.appendLine(
                "killall android.hardware.nqnfc-service.nxp android.hardware.nfc-service.nxp " +
                    "android.hardware.nfc-service.nxp_aidl vendor.nxp.hardware.nfc@2.0-service " +
                    "android.hardware.nfc@1.2-service nxp.android.hardware.nfc@1.2-service " +
                    "android.hardware.nfc@1.1-service android.hardware.nfc@1.0-service " +
                    "nxp.android.hardware.nfc-service com.android.nfc 2>/dev/null || true"
            )
            sb.appendLine("sleep 1")
        }
    }
}
