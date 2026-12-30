package com.ez.flipperremote.storage

import android.content.Context
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.SmartIrConverter
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.ItemMeta
import com.ez.flipperremote.model.LibraryMetaStore
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.FlipperRfidKeyParser
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzKeyInfo
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupSummary(
    val filesCount: Int,
    val imagesCount: Int,
    val shellsCount: Int,
)

data class NfcCardSaveResult(
    val item: SavedItem,
    val alreadyExisted: Boolean,
)

class LibraryRepository private constructor(
    private val libraryRoot: File,
    private val metaFile: File,
    val imagesDir: File,
) {
    constructor(context: Context) : this(
        libraryRoot = File(context.filesDir, "library"),
        metaFile = File(context.filesDir, "library_meta.json"),
        imagesDir = File(context.filesDir, ItemImageStore.IMAGES_DIR_NAME),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        prettyPrint = false
        encodeDefaults = false
    }

    private val metaMutex = Mutex()
    private val parsedFileCache = HashMap<String, CachedFileParse>()

    private data class CachedFileParse(
        val lastModified: Long,
        val length: Long,
        val acFamily: AcProtocolFamily?,
        val subInfo: SubGhzKeyInfo?,
        val summary: FileSummary,
    )
    private val _items = MutableStateFlow<List<SavedItem>>(emptyList())
    val items: StateFlow<List<SavedItem>> = _items.asStateFlow()

    private val _subGhzTemplates = MutableStateFlow(SubGhzGroupEngine.builtInTemplates)
    val subGhzTemplates: StateFlow<List<SubGhzRemoteTemplate>> = _subGhzTemplates.asStateFlow()

    private val _subGhzShells = MutableStateFlow<List<SubGhzRemoteShell>>(emptyList())
    val subGhzShells: StateFlow<List<SubGhzRemoteShell>> = _subGhzShells.asStateFlow()

    val presetRooms: List<String> = listOf(
        "Living Room",
        "Bedroom",
        "Office",
        "Kitchen",
        "Garage",
    )

    suspend fun reload() = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            reloadLocked()
        }
    }

    private fun reloadLocked() {
        if (!libraryRoot.exists()) libraryRoot.mkdirs()
        val meta = readMetaLocked()
        val loaded = mutableListOf<SavedItem>()
        val seenIds = HashSet<String>(64)
        for (kind in ItemKind.entries) {
            val dir = File(libraryRoot, kind.folder)
            val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".${kind.extension}", ignoreCase = true) }
                ?: continue
            for (file in files) {
                val id = "${kind.folder}/${file.name}"
                seenIds.add(id)
                val itemMeta = meta.items[id]
                val mtime = file.lastModified()
                val flen = file.length()
                val cached = parsedFileCache[id]?.takeIf { it.lastModified == mtime && it.length == flen }
                val parsed = cached ?: run {
                    val rawContent = runCatching { file.readText() }.getOrDefault("")
                    val content = if (kind == ItemKind.IR) {
                        val repaired = SmartIrConverter.repairLegacyTiming(rawContent)
                        if (repaired != rawContent) {
                            runCatching { writeAtomically(file, repaired) }
                        }
                        repaired
                    } else {
                        rawContent
                    }
                    val actualMtime = file.lastModified()
                    val actualLen = file.length()
                    val acFam = if (kind == ItemKind.IR) StatefulAcEncoder.parseStatefulFamily(content) else null
                    val subInf = if (kind == ItemKind.SUB_GHZ) SubGhzGroupEngine.parseKeyInfo(content) else null
                    val sum = summarizeFile(kind, content, acFam, subInf)
                    CachedFileParse(actualMtime, actualLen, acFam, subInf, sum).also { parsedFileCache[id] = it }
                }
                val acFamily = parsed.acFamily
                val subInfo = parsed.subInfo
                val summary = parsed.summary
                val fileTitle = file.nameWithoutExtension
                val title = itemMeta?.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: fileTitle
                val resolvedCategory = itemMeta?.category
                    ?: if (acFamily != null) DeviceCategory.AC else DeviceCategory.infer(kind, fileTitle)
                val resolvedNote = itemMeta?.note?.trim()?.takeIf { it.isNotEmpty() }
                val resolvedImagePath = ItemImageStore.resolveExistingFile(imagesDir, itemMeta?.imageFileName)?.absolutePath
                loaded.add(
                    SavedItem(
                        id = id,
                        kind = kind,
                        title = title,
                        fileName = file.name,
                        absolutePath = file.absolutePath,
                        isPinned = itemMeta?.pinned == true,
                        room = itemMeta?.room,
                        category = resolvedCategory,
                        subtitleDetail = summary.detail,
                        buttonCount = summary.count,
                        hasPowerSignal = summary.hasPowerSignal,
                        acFamily = acFamily,
                        lastAcState = itemMeta?.lastAcState,
                        subGhzGroup = itemMeta?.subGhzGroup,
                        buttonLabel = itemMeta?.buttonLabel,
                        subGhzInfo = subInfo,
                        note = resolvedNote,
                        imagePath = resolvedImagePath,
                    )
                )
            }
        }
        parsedFileCache.keys.retainAll(seenIds)
        _items.value = loaded.sortedWith(ITEM_COMPARATOR)
        _subGhzTemplates.value = SubGhzGroupEngine.allTemplates(meta.subGhzTemplates)
        _subGhzShells.value = deduplicateShells(meta.subGhzShells).map { sh ->
            val resolvedPath = ItemImageStore.resolveExistingFile(imagesDir, sh.imageFileName)?.absolutePath
            if (resolvedPath != sh.resolvedImagePath) sh.copy(resolvedImagePath = resolvedPath) else sh
        }
    }

    /**
     * Saves a file only if no existing file of the same [kind] already contains byte-identical
     * content. Prevents repeated imports/pulls from creating `_2`, `_3` duplicates while still
     * preserving distinct files that collide on basename or have local user edits.
     *
     * @return `true` when a new file was written, `false` when skipped as an exact duplicate.
     */
    suspend fun saveFileIfContentDistinct(
        kind: ItemKind,
        rawName: String,
        content: String,
        category: DeviceCategory? = null,
        reloadAfter: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            if (category != null) requireWritableMetaLocked()
            val dir = File(libraryRoot, kind.folder).apply { mkdirs() }
            val existingFiles = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".${kind.extension}", ignoreCase = true) }
                .orEmpty()
            val expectedLen = content.toByteArray(Charsets.UTF_8).size.toLong()
            for (existing in existingFiles) {
                if (existing.length() == expectedLen && runCatching { existing.readText() }.getOrNull() == content) {
                    return@withLock false
                }
            }
            val existingNames = existingFiles.mapTo(HashSet(existingFiles.size * 2)) { it.name }
            val fileName = uniqueFileName(rawName, kind, existingNames)
            val target = File(dir, fileName)
            writeAtomically(target, content)
            val id = "${kind.folder}/$fileName"
            parsedFileCache.remove(id)
            if (category != null) {
                updateMetaLocked(id) { prev -> prev.copy(category = category) }
            }
            if (reloadAfter) reloadLocked()
            true
        }
    }

    /**
     * Returns an existing saved NFC card matching [uidHex] when present, or writes a new `.nfc`
     * file otherwise. Keeps existing metadata and richer Flipper dumps intact instead of creating
     * duplicate entries on repeat scans.
     */
    suspend fun saveOrFindNfcCard(
        rawName: String,
        uidHex: String,
        deviceType: String,
        content: String,
    ): NfcCardSaveResult = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val dir = File(libraryRoot, ItemKind.NFC.folder).apply { mkdirs() }
            val targetUid = FlipperNfcCardParser.normalizeSpacedHex(uidHex)
            if (targetUid.isNotEmpty()) {
                val compactUid = targetUid.replace(" ", "")
                val meta = readMetaLocked()
                val existingId = findBestExistingNfcCardLocked(
                    dir = dir,
                    meta = meta,
                    targetUid = targetUid,
                    compactUid = compactUid,
                    deviceType = deviceType,
                )
                if (existingId != null) {
                    val loaded = _items.value.firstOrNull { it.id == existingId } ?: run {
                        reloadLocked()
                        _items.value.firstOrNull { it.id == existingId }
                    }
                    if (loaded != null) {
                        return@withLock NfcCardSaveResult(item = loaded, alreadyExisted = true)
                    }
                }
            }

            val existingNames = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val fileName = uniqueFileName(rawName, ItemKind.NFC, existingNames)
            val target = File(dir, fileName)
            writeAtomically(target, content)
            val id = "${ItemKind.NFC.folder}/$fileName"
            parsedFileCache.remove(id)
            reloadLocked()
            val saved = _items.value.first { it.id == id }
            NfcCardSaveResult(item = saved, alreadyExisted = false)
        }
    }

    suspend fun saveFile(
        kind: ItemKind,
        rawName: String,
        content: String,
        pin: Boolean = false,
        room: String? = null,
        category: DeviceCategory? = null,
        overwriteExisting: Boolean = false,
        reloadAfter: Boolean = true,
    ): SavedItem = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val writesMeta = pin || !room.isNullOrBlank() || category != null
            if (writesMeta) requireWritableMetaLocked()
            val dir = File(libraryRoot, kind.folder).apply { mkdirs() }
            val existingNames = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val fileName = if (overwriteExisting) {
                sanitizeBaseName(rawName, kind) + ".${kind.extension}"
            } else {
                uniqueFileName(rawName, kind, existingNames)
            }
            val target = File(dir, fileName)
            writeAtomically(target, content)
            val id = "${kind.folder}/$fileName"
            parsedFileCache.remove(id)
            if (writesMeta) {
                updateMetaLocked(id) { prev ->
                    prev.copy(
                        pinned = pin || prev.pinned,
                        room = room?.trim()?.ifEmpty { null } ?: prev.room,
                        category = category ?: prev.category,
                    )
                }
            }
            if (reloadAfter) {
                reloadLocked()
                _items.value.first { it.id == id }
            } else {
                val itemMeta = readMetaLocked().items[id]
                val acFamily = if (kind == ItemKind.IR) StatefulAcEncoder.parseStatefulFamily(content) else null
                val subInfo = if (kind == ItemKind.SUB_GHZ) SubGhzGroupEngine.parseKeyInfo(content) else null
                val summary = summarizeFile(kind, content, acFamily, subInfo)
                val fileTitle = target.nameWithoutExtension
                val title = itemMeta?.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: fileTitle
                val resolvedCategory = itemMeta?.category
                    ?: category
                    ?: if (acFamily != null) DeviceCategory.AC else DeviceCategory.infer(kind, fileTitle)
                val resolvedNote = itemMeta?.note?.trim()?.takeIf { it.isNotEmpty() }
                val resolvedImagePath = ItemImageStore.resolveExistingFile(imagesDir, itemMeta?.imageFileName)?.absolutePath
                SavedItem(
                    id = id,
                    kind = kind,
                    title = title,
                    fileName = fileName,
                    absolutePath = target.absolutePath,
                    isPinned = itemMeta?.pinned ?: pin,
                    room = itemMeta?.room ?: room?.trim()?.ifEmpty { null },
                    category = resolvedCategory,
                    subtitleDetail = summary.detail,
                    buttonCount = summary.count,
                    hasPowerSignal = summary.hasPowerSignal,
                    acFamily = acFamily,
                    lastAcState = itemMeta?.lastAcState,
                    subGhzGroup = itemMeta?.subGhzGroup,
                    buttonLabel = itemMeta?.buttonLabel,
                    subGhzInfo = subInfo,
                    note = resolvedNote,
                    imagePath = resolvedImagePath,
                )
            }
        }
    }

    suspend fun readContent(item: SavedItem): String? = withContext(Dispatchers.IO) {
        val file = File(item.absolutePath)
        val text = runCatching { file.readText() }.getOrNull() ?: return@withContext null
        if (item.kind != ItemKind.IR) return@withContext text
        val repaired = SmartIrConverter.repairLegacyTiming(text)
        if (repaired != text) {
            metaMutex.withLock {
                if (file.isFile) {
                    val current = runCatching { file.readText() }.getOrNull()
                    if (current != null) {
                        val currentRepaired = SmartIrConverter.repairLegacyTiming(current)
                        if (currentRepaired != current) {
                            runCatching { writeAtomically(file, currentRepaired) }
                            parsedFileCache.remove(item.id)
                        }
                        return@withLock currentRepaired
                    }
                }
                repaired
            }
        } else {
            text
        }
    }

    suspend fun overwriteItemContent(item: SavedItem, content: String): SavedItem = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            writeAtomically(File(item.absolutePath), content)
            parsedFileCache.remove(item.id)
            reloadLocked()
            _items.value.firstOrNull { it.id == item.id } ?: item
        }
    }

    suspend fun setDisplayName(id: String, name: String?) = withContext(Dispatchers.IO) {
        val cleaned = name?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaLocked(id) { it.copy(displayName = cleaned) }
            patchOrReloadItemLocked(id, resort = true) { item ->
                val resolvedTitle = cleaned ?: File(item.fileName).nameWithoutExtension
                item.copy(title = resolvedTitle)
            }
        }
    }

    suspend fun togglePin(id: String) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val updated = updateMetaLocked(id) { it.copy(pinned = !it.pinned) }
            patchOrReloadItemLocked(id, resort = true) { item ->
                item.copy(isPinned = updated.pinned)
            }
        }
    }

    suspend fun setRoom(id: String, room: String?) = withContext(Dispatchers.IO) {
        val cleaned = room?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaLocked(id) { it.copy(room = cleaned) }
            patchOrReloadItemLocked(id, resort = false) { item ->
                item.copy(room = cleaned)
            }
        }
    }

    suspend fun setCategory(id: String, category: DeviceCategory?) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            updateMetaLocked(id) { it.copy(category = category) }
            patchOrReloadItemLocked(id, resort = false) { item ->
                val resolvedCategory = category
                    ?: if (item.acFamily != null) {
                        DeviceCategory.AC
                    } else {
                        DeviceCategory.infer(item.kind, File(item.fileName).nameWithoutExtension)
                    }
                item.copy(category = resolvedCategory)
            }
        }
    }

    suspend fun setNote(id: String, note: String?) = withContext(Dispatchers.IO) {
        val cleaned = note?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaLocked(id) { it.copy(note = cleaned) }
            patchOrReloadItemLocked(id, resort = false) { item ->
                item.copy(note = cleaned)
            }
        }
    }

    suspend fun setImageFileName(id: String, imageFileName: String?) = withContext(Dispatchers.IO) {
        val cleaned = ItemImageStore.sanitizeFileName(imageFileName)
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val prevFile = store.items[id]?.imageFileName
            val next = store.items.toMutableMap()
            val updated = (next[id] ?: ItemMeta()).copy(imageFileName = cleaned)
            if (isMetaEmpty(updated)) next.remove(id) else next[id] = updated
            val nextStore = store.copy(items = next)
            writeMetaLocked(nextStore)
            deleteOrphanImagesLocked(listOfNotNull(prevFile), nextStore)
            reloadLocked()
        }
    }

    suspend fun updateItemDetails(
        id: String,
        displayName: String?,
        room: String?,
        category: DeviceCategory?,
        note: String?,
        imageFileName: String?,
        updateCategory: Boolean,
        updateImage: Boolean,
    ) = withContext(Dispatchers.IO) {
        val cleanName = displayName?.trim()?.ifEmpty { null }
        val cleanRoom = room?.trim()?.ifEmpty { null }
        val cleanNote = note?.trim()?.ifEmpty { null }
        val cleanImage = ItemImageStore.sanitizeFileName(imageFileName)
        metaMutex.withLock {
            val backingFile = backingFileForId(id)
            if (backingFile == null || !backingFile.isFile) {
                if (updateImage && cleanImage != null) {
                    val currentStore = readMetaLocked()
                    deleteOrphanImagesLocked(listOf(cleanImage), currentStore)
                }
                return@withLock false
            }
            val store = readMetaForWriteLocked()
            val prev = store.items[id] ?: ItemMeta()
            val prevImage = prev.imageFileName
            val updated = prev.copy(
                displayName = cleanName,
                room = cleanRoom,
                category = if (updateCategory) category else prev.category,
                note = cleanNote,
                imageFileName = if (updateImage) cleanImage else prev.imageFileName,
            )
            val next = store.items.toMutableMap()
            if (isMetaEmpty(updated)) next.remove(id) else next[id] = updated
            val nextStore = store.copy(items = next)
            writeMetaLocked(nextStore)
            if (updateImage && prevImage != null && prevImage != cleanImage) {
                deleteOrphanImagesLocked(listOf(prevImage), nextStore)
            }
            reloadLocked()
            true
        }
    }

    suspend fun setLastAcState(id: String, state: PersistedAcState) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val backingFile = backingFileForId(id)
            if (backingFile == null || !backingFile.isFile) return@withLock
            updateMetaLocked(id) { it.copy(lastAcState = state) }
            _items.value = _items.value.map { item ->
                if (item.id == id) item.copy(lastAcState = state) else item
            }
        }
    }

    suspend fun setSubGhzGroup(ids: List<String>, groupName: String?) = withContext(Dispatchers.IO) {
        val cleaned = groupName?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaBatchLocked(ids) { it.copy(subGhzGroup = cleaned) }
            reloadLocked()
        }
    }

    suspend fun setButtonLabel(id: String, label: String?) = withContext(Dispatchers.IO) {
        val cleaned = label?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaLocked(id) { it.copy(buttonLabel = cleaned) }
            reloadLocked()
        }
    }

    suspend fun setBatchPinned(ids: List<String>, pinned: Boolean) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            updateMetaBatchLocked(ids) { it.copy(pinned = pinned) }
            reloadLocked()
        }
    }

    suspend fun setBatchRoom(ids: List<String>, room: String?) = withContext(Dispatchers.IO) {
        val cleaned = room?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            updateMetaBatchLocked(ids) { it.copy(room = cleaned) }
            reloadLocked()
        }
    }

    suspend fun createSubGhzRemoteFromTemplate(
        shell: SubGhzRemoteShell,
        slotItemIds: Map<String, String> = emptyMap(),
    ) = withContext(Dispatchers.IO) {
        val cleanName = shell.name.trim().ifEmpty { return@withContext }
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val normalizedShell = shell.copy(
                name = cleanName,
                room = shell.room?.trim()?.ifEmpty { null },
            )
            val removedImages = mutableListOf<String>()
            val nextShells = store.subGhzShells.filterNot { sh ->
                val matches = sh.name.trim().equals(cleanName, ignoreCase = true)
                if (matches) sh.imageFileName?.let(removedImages::add)
                matches
            } + normalizedShell
            val nextItems = store.items.toMutableMap()
            for ((slotLabel, itemId) in slotItemIds) {
                val prev = nextItems[itemId] ?: ItemMeta()
                nextItems[itemId] = prev.copy(
                    subGhzGroup = cleanName,
                    buttonLabel = slotLabel.trim().ifEmpty { prev.buttonLabel },
                    room = normalizedShell.room ?: prev.room,
                    pinned = normalizedShell.pinned || prev.pinned,
                )
            }
            val nextStore = store.copy(items = nextItems, subGhzShells = nextShells)
            writeMetaLocked(nextStore)
            deleteOrphanImagesLocked(removedImages, nextStore)
            reloadLocked()
        }
    }

    suspend fun assignItemToSubGhzSlot(
        itemId: String,
        groupName: String,
        slotLabel: String,
    ) = withContext(Dispatchers.IO) {
        val cleanGroup = groupName.trim().ifEmpty { return@withContext }
        val cleanLabel = slotLabel.trim().ifEmpty { return@withContext }
        metaMutex.withLock {
            updateMetaLocked(itemId) { prev ->
                prev.copy(subGhzGroup = cleanGroup, buttonLabel = cleanLabel)
            }
            reloadLocked()
        }
    }

    suspend fun renameSubGhzGroupAndShell(
        memberIds: List<String>,
        oldName: String,
        newName: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanNew = newName.trim().ifEmpty { return@withContext false }
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val hasConflictingShell = store.subGhzShells.any { sh ->
                sh.name.trim().equals(cleanNew, ignoreCase = true) &&
                    !sh.name.trim().equals(oldName.trim(), ignoreCase = true)
            }
            if (hasConflictingShell && memberIds.isEmpty()) {
                // Reject duplicate empty-shell renames that would create duplicate LazyColumn group keys.
                return@withLock false
            }
            val nextItems = store.items.toMutableMap()
            for (id in memberIds) {
                val prev = nextItems[id] ?: ItemMeta()
                nextItems[id] = prev.copy(subGhzGroup = cleanNew)
            }
            val renamedShells = store.subGhzShells.map { sh ->
                if (sh.name.trim().equals(oldName.trim(), ignoreCase = true)) sh.copy(name = cleanNew) else sh
            }
            val nextShells = deduplicateShells(renamedShells)
            val nextStore = store.copy(items = nextItems, subGhzShells = nextShells)
            writeMetaLocked(nextStore)
            if (nextShells.size < renamedShells.size) {
                deleteOrphanImagesLocked(renamedShells.mapNotNull { it.imageFileName }, nextStore)
            }
            reloadLocked()
            true
        }
    }

    suspend fun setSubGhzGroupAndShellPinned(
        memberIds: List<String>,
        groupName: String,
        pinned: Boolean,
    ) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val nextItems = store.items.toMutableMap()
            for (id in memberIds) {
                val prev = nextItems[id] ?: ItemMeta()
                nextItems[id] = prev.copy(pinned = pinned)
            }
            val nextShells = store.subGhzShells.map { sh ->
                if (sh.name.trim().equals(groupName.trim(), ignoreCase = true)) sh.copy(pinned = pinned) else sh
            }
            writeMetaLocked(store.copy(items = nextItems, subGhzShells = nextShells))
            reloadLocked()
        }
    }

    suspend fun setSubGhzGroupAndShellRoom(
        memberIds: List<String>,
        groupName: String,
        room: String?,
    ) = withContext(Dispatchers.IO) {
        val cleaned = room?.trim()?.ifEmpty { null }
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val nextItems = store.items.toMutableMap()
            for (id in memberIds) {
                val prev = nextItems[id] ?: ItemMeta()
                nextItems[id] = prev.copy(room = cleaned)
            }
            val nextShells = store.subGhzShells.map { sh ->
                if (sh.name.trim().equals(groupName.trim(), ignoreCase = true)) sh.copy(room = cleaned) else sh
            }
            writeMetaLocked(store.copy(items = nextItems, subGhzShells = nextShells))
            reloadLocked()
        }
    }

    suspend fun updateSubGhzGroupDetails(
        memberIds: List<String>,
        oldName: String,
        newName: String,
        room: String?,
        note: String?,
        imageFileName: String?,
        updateImage: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanNew = newName.trim().ifEmpty { oldName.trim() }.ifEmpty { return@withContext false }
        val cleanRoom = room?.trim()?.ifEmpty { null }
        val cleanNote = note?.trim()?.ifEmpty { null }
        val cleanImage = ItemImageStore.sanitizeFileName(imageFileName)
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val renamed = !cleanNew.equals(oldName.trim(), ignoreCase = true)
            if (renamed) {
                val hasConflictingShell = store.subGhzShells.any { sh ->
                    sh.name.trim().equals(cleanNew, ignoreCase = true) &&
                        !sh.name.trim().equals(oldName.trim(), ignoreCase = true)
                }
                if (hasConflictingShell && memberIds.isEmpty()) {
                    return@withLock false
                }
            }
            val removedImages = mutableListOf<String>()
            val nextItems = store.items.toMutableMap()
            for (id in memberIds) {
                val prev = nextItems[id] ?: ItemMeta()
                if (updateImage && prev.imageFileName != null && prev.imageFileName != cleanImage) {
                    removedImages.add(prev.imageFileName)
                }
                val updated = prev.copy(
                    subGhzGroup = if (renamed) cleanNew else prev.subGhzGroup,
                    room = cleanRoom,
                    note = cleanNote,
                    imageFileName = if (updateImage) cleanImage else prev.imageFileName,
                )
                if (isMetaEmpty(updated)) nextItems.remove(id) else nextItems[id] = updated
            }
            val updatedShells = store.subGhzShells.map { sh ->
                if (sh.name.trim().equals(oldName.trim(), ignoreCase = true)) {
                    if (updateImage && sh.imageFileName != null && sh.imageFileName != cleanImage) {
                        removedImages.add(sh.imageFileName)
                    }
                    sh.copy(
                        name = cleanNew,
                        room = cleanRoom,
                        note = cleanNote,
                        imageFileName = if (updateImage) cleanImage else sh.imageFileName,
                    )
                } else {
                    sh
                }
            }
            val dedupedShells = deduplicateShells(updatedShells)
            if (dedupedShells.size < updatedShells.size) {
                updatedShells.mapNotNullTo(removedImages) { it.imageFileName }
            }
            val nextStore = store.copy(items = nextItems, subGhzShells = dedupedShells)
            writeMetaLocked(nextStore)
            if (removedImages.isNotEmpty()) {
                deleteOrphanImagesLocked(removedImages, nextStore)
            }
            reloadLocked()
            true
        }
    }

    suspend fun deleteSubGhzShellAndItems(
        groupName: String,
        itemsToDelete: List<SavedItem>,
    ) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val nextItems = store.items.toMutableMap()
            val candidateImages = mutableListOf<String>()
            for (item in itemsToDelete) {
                runCatching { File(item.absolutePath).delete() }
                parsedFileCache.remove(item.id)
                nextItems.remove(item.id)?.imageFileName?.let(candidateImages::add)
            }
            val nextShells = store.subGhzShells.filterNot { sh ->
                val matches = sh.name.trim().equals(groupName.trim(), ignoreCase = true)
                if (matches) sh.imageFileName?.let(candidateImages::add)
                matches
            }
            val nextStore = store.copy(items = nextItems, subGhzShells = nextShells)
            writeMetaLocked(nextStore)
            deleteOrphanImagesLocked(candidateImages, nextStore)
            reloadLocked()
        }
    }

    suspend fun ungroupSubGhzShellAndItems(
        groupName: String,
        memberIds: List<String>,
    ) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val nextItems = store.items.toMutableMap()
            for (id in memberIds) {
                val prev = nextItems[id] ?: ItemMeta()
                nextItems[id] = prev.copy(subGhzGroup = SubGhzGroupEngine.UNGROUPED_SENTINEL)
            }
            val candidateImages = mutableListOf<String>()
            val nextShells = store.subGhzShells.filterNot { sh ->
                val matches = sh.name.trim().equals(groupName.trim(), ignoreCase = true)
                if (matches) sh.imageFileName?.let(candidateImages::add)
                matches
            }
            val nextStore = store.copy(items = nextItems, subGhzShells = nextShells)
            writeMetaLocked(nextStore)
            deleteOrphanImagesLocked(candidateImages, nextStore)
            reloadLocked()
        }
    }

    suspend fun saveCustomSubGhzTemplate(template: SubGhzRemoteTemplate) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val custom = template.copy(builtIn = false)
            val nextTemplates = store.subGhzTemplates.filterNot { it.id == custom.id } + custom
            writeMetaLocked(store.copy(subGhzTemplates = nextTemplates))
            reloadLocked()
        }
    }

    suspend fun deleteCustomSubGhzTemplate(templateId: String) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val nextTemplates = store.subGhzTemplates.filterNot { it.id == templateId }
            if (nextTemplates.size != store.subGhzTemplates.size) {
                writeMetaLocked(store.copy(subGhzTemplates = nextTemplates))
                reloadLocked()
            }
        }
    }

    suspend fun deleteItems(itemsToDelete: List<SavedItem>) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            val next = store.items.toMutableMap()
            val candidateImages = mutableListOf<String>()
            var metaChanged = false
            for (item in itemsToDelete) {
                runCatching { File(item.absolutePath).delete() }
                parsedFileCache.remove(item.id)
                val removed = next.remove(item.id)
                if (removed != null) {
                    metaChanged = true
                    removed.imageFileName?.let(candidateImages::add)
                }
            }
            if (metaChanged) {
                val nextStore = store.copy(items = next)
                writeMetaLocked(nextStore)
                deleteOrphanImagesLocked(candidateImages, nextStore)
            }
            reloadLocked()
        }
    }

    suspend fun deleteItem(item: SavedItem) = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val store = readMetaForWriteLocked()
            runCatching { File(item.absolutePath).delete() }
            parsedFileCache.remove(item.id)
            if (item.id in store.items) {
                val next = store.items.toMutableMap()
                val removed = next.remove(item.id)
                val nextStore = store.copy(items = next)
                writeMetaLocked(nextStore)
                removed?.imageFileName?.let { deleteOrphanImagesLocked(listOf(it), nextStore) }
            }
            reloadLocked()
        }
    }

    fun getFile(item: SavedItem): File = File(item.absolutePath)

    private data class FileSummary(
        val detail: String,
        val count: Int,
        val hasPowerSignal: Boolean = false,
    )

    private fun summarizeFile(
        kind: ItemKind,
        content: String,
        acFamily: AcProtocolFamily? = null,
        subInfo: SubGhzKeyInfo? = null,
    ): FileSummary = when (kind) {
        ItemKind.IR -> {
            val buttons = IrFileCodec.parse(content)
            val label = if (acFamily != null) {
                "Stateful AC · ${acFamily.displayName}"
            } else if (buttons.size == 1) {
                "1 button"
            } else {
                "${buttons.size} buttons"
            }
            val hasPower = acFamily != null || IrPrimarySignalSelector.selectPowerSignal(buttons) != null
            FileSummary(label, buttons.size, hasPower)
        }

        ItemKind.NFC -> {
            val card = FlipperNfcCardParser.parse("tmp", "tmp", content)
            val detail = if (card != null) "${card.deviceType} · ${card.uidHex}" else "NFC card"
            FileSummary(detail, 0)
        }

        ItemKind.SUB_GHZ -> FileSummary(subInfo?.shortSummary() ?: "Sub-GHz", 0)
        ItemKind.RFID -> {
            val rfid = FlipperRfidKeyParser.parse("tmp", "tmp", content)
            val detail = if (rfid != null) "${rfid.keyType} · ${rfid.dataHex}" else "RFID 125 kHz"
            FileSummary(detail, 0)
        }
        ItemKind.I_BUTTON -> FileSummary("iButton", 0)
    }

    private fun findBestExistingNfcCardLocked(
        dir: File,
        meta: LibraryMetaStore,
        targetUid: String,
        compactUid: String,
        deviceType: String,
    ): String? {
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".${ItemKind.NFC.extension}", ignoreCase = true) }
            .orEmpty()
        if (files.isEmpty()) return null

        data class MatchCandidate(
            val id: String,
            val isPinned: Boolean,
            val isCustomName: Boolean,
            val hasRoom: Boolean,
            val fileLength: Long,
            val matchesDeviceType: Boolean,
            val baseNameLength: Int,
        )

        var best: MatchCandidate? = null
        for (file in files) {
            val id = "${ItemKind.NFC.folder}/${file.name}"
            val itemMeta = meta.items[id]
            val title = itemMeta?.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: file.nameWithoutExtension
            val content = runCatching { file.readText() }.getOrNull() ?: continue
            val parsed = FlipperNfcCardParser.parse(id, title, content) ?: continue
            if (parsed.uidHex != targetUid) continue

            val candidate = MatchCandidate(
                id = id,
                isPinned = itemMeta?.pinned == true,
                isCustomName = !isAutoGeneratedNfcCardName(title, compactUid),
                hasRoom = !itemMeta?.room.isNullOrBlank() ||
                    !itemMeta?.note.isNullOrBlank() ||
                    !itemMeta?.imageFileName.isNullOrBlank(),
                fileLength = file.length(),
                matchesDeviceType = parsed.deviceType.equals(deviceType, ignoreCase = true),
                baseNameLength = file.nameWithoutExtension.length,
            )
            val isBetter = best == null || run {
                val cur = best
                val cmp = compareValuesBy(
                    candidate,
                    cur,
                    { !it.isPinned },
                    { !it.isCustomName },
                    { !it.hasRoom },
                    { -it.fileLength },
                    { !it.matchesDeviceType },
                    { it.baseNameLength },
                    { it.id },
                )
                cmp < 0
            }
            if (isBetter) best = candidate
        }
        return best?.id
    }

    private fun isAutoGeneratedNfcCardName(title: String, compactUid: String): Boolean {
        val trimmed = title.trim()
        if (!trimmed.startsWith("Card", ignoreCase = true)) return false
        val rest = trimmed.substring(4).trimStart('_', '-', ' ')
        if (!rest.startsWith(compactUid, ignoreCase = true)) return false
        val suffix = rest.substring(compactUid.length)
        if (suffix.isEmpty()) return true
        val digits = suffix.trimStart('_', '-', ' ')
        return digits.length < suffix.length && digits.isNotEmpty() && digits.all { it.isDigit() }
    }

    private fun backingFileForId(id: String): File? {
        val parts = id.split('/')
        if (parts.size != 2) return null
        val folder = parts[0]
        val fileName = parts[1]
        if (fileName.isEmpty() || fileName == "." || fileName == ".." || fileName.contains('\\')) return null
        if (ItemKind.entries.none { it.folder == folder }) return null
        return File(File(libraryRoot, folder), fileName)
    }

    internal fun sanitizeBaseName(raw: String, kind: ItemKind): String {
        val trimmed = raw.trim()
        val extSuffix = ".${kind.extension}"
        val stripped = if (trimmed.length > extSuffix.length && trimmed.endsWith(extSuffix, ignoreCase = true)) {
            trimmed.dropLast(extSuffix.length)
        } else {
            trimmed
        }
        val cleaned = stripped.replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim()
            .trimStart('.')
            .replace(Regex("\\.{2,}"), "_")
            .trim()
            .trimStart('.')
            .trim()
            .take(MAX_BASE_NAME_CHARS)
            .trimEnd('.', ' ')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            "Saved_${kind.extension.uppercase(Locale.ROOT)}"
        } else {
            cleaned
        }
    }

    private fun uniqueFileName(raw: String, kind: ItemKind, existing: Set<String>): String {
        val base = sanitizeBaseName(raw, kind)
        val first = "$base.${kind.extension}"
        if (first !in existing) return first
        var n = 2
        while ("${base}_$n.${kind.extension}" in existing) {
            n++
        }
        return "${base}_$n.${kind.extension}"
    }

    private fun deduplicateShells(shells: List<SubGhzRemoteShell>): List<SubGhzRemoteShell> {
        if (shells.size <= 1) return shells
        val seen = HashSet<String>(shells.size * 2)
        val out = ArrayList<SubGhzRemoteShell>(shells.size)
        for (sh in shells) {
            val key = sh.name.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty() && seen.add(key)) {
                out.add(sh)
            }
        }
        return out
    }

    private fun readMetaLocked(): LibraryMetaStore {
        if (!metaFile.isFile) return LibraryMetaStore()
        return runCatching {
            val raw = metaFile.readText().replace("\"CARDS_KEYS\"", "\"FLIPPER_KEYS\"")
            json.decodeFromString<LibraryMetaStore>(raw)
        }.getOrDefault(LibraryMetaStore())
    }

    /**
     * Reads metadata strictly for write paths: returns empty store when absent, but throws
     * on corrupt/unreadable JSON so a single pin/rename never wipes existing metadata.
     */
    private fun readMetaForWriteLocked(): LibraryMetaStore {
        if (!metaFile.isFile) return LibraryMetaStore()
        val raw = metaFile.readText().replace("\"CARDS_KEYS\"", "\"FLIPPER_KEYS\"")
        if (raw.isBlank()) return LibraryMetaStore()
        return json.decodeFromString<LibraryMetaStore>(raw)
    }

    /** Fails before a save touches any file, so a refused metadata write cannot leave an extra file behind. */
    private fun requireWritableMetaLocked() {
        readMetaForWriteLocked()
    }

    private fun writeMetaLocked(store: LibraryMetaStore) {
        writeAtomically(metaFile, json.encodeToString(store))
    }

    private fun patchOrReloadItemLocked(
        id: String,
        resort: Boolean,
        transform: (SavedItem) -> SavedItem,
    ) {
        val current = _items.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) {
            reloadLocked()
            return
        }
        val next = current.toMutableList()
        next[idx] = transform(current[idx])
        if (resort) {
            next.sortWith(ITEM_COMPARATOR)
        }
        _items.value = next
    }

    private fun updateMetaLocked(id: String, transform: (ItemMeta) -> ItemMeta): ItemMeta {
        val store = readMetaForWriteLocked()
        val next = store.items.toMutableMap()
        val updated = transform(next[id] ?: ItemMeta())
        if (isMetaEmpty(updated)) {
            next.remove(id)
        } else {
            next[id] = updated
        }
        writeMetaLocked(store.copy(items = next))
        return updated
    }

    private fun isMetaEmpty(meta: ItemMeta): Boolean =
        meta.displayName == null && !meta.pinned && meta.room == null &&
            meta.category == null && meta.lastAcState == null &&
            meta.subGhzGroup == null && meta.buttonLabel == null &&
            meta.note == null && meta.imageFileName == null

    private fun deleteOrphanImagesLocked(candidates: List<String>, activeStore: LibraryMetaStore) {
        if (candidates.isEmpty()) return
        val stillReferenced = HashSet<String>(activeStore.items.size + activeStore.subGhzShells.size)
        for (meta in activeStore.items.values) {
            meta.imageFileName?.let(stillReferenced::add)
        }
        for (shell in activeStore.subGhzShells) {
            shell.imageFileName?.let(stillReferenced::add)
        }
        for (rawName in candidates.distinct()) {
            val safe = ItemImageStore.sanitizeFileName(rawName) ?: continue
            if (safe !in stillReferenced) {
                runCatching { File(imagesDir, safe).delete() }
            }
        }
    }

    private fun updateMetaBatchLocked(ids: List<String>, transform: (ItemMeta) -> ItemMeta) {
        if (ids.isEmpty()) return
        val store = readMetaForWriteLocked()
        val next = store.items.toMutableMap()
        for (id in ids) {
            val updated = transform(next[id] ?: ItemMeta())
            if (isMetaEmpty(updated)) {
                next.remove(id)
            } else {
                next[id] = updated
            }
        }
        writeMetaLocked(store.copy(items = next))
    }

    private fun writeAtomically(target: File, text: String) {
        writeBytesAtomically(target, text.toByteArray(Charsets.UTF_8))
    }

    suspend fun exportBackupZip(outputStream: OutputStream): Result<BackupSummary> = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            runCatching {
                if (!libraryRoot.exists()) libraryRoot.mkdirs()
                val store = readMetaForWriteLocked()
                var filesCount = 0
                var imagesCount = 0
                ZipOutputStream(outputStream).use { zos ->
                    for (kind in ItemKind.entries) {
                        val dir = File(libraryRoot, kind.folder)
                        val files = dir.listFiles()
                            ?.filter { it.isFile && it.name.endsWith(".${kind.extension}", ignoreCase = true) }
                            ?.sortedBy { it.name }
                            ?: continue
                        for (file in files) {
                            zos.putNextEntry(ZipEntry("library/${kind.folder}/${file.name}"))
                            file.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                            filesCount++
                        }
                    }

                    val metaBytes = json.encodeToString(store).toByteArray(Charsets.UTF_8)
                    zos.putNextEntry(ZipEntry("library_meta.json"))
                    zos.write(metaBytes)
                    zos.closeEntry()

                    val referencedImages = LinkedHashSet<String>()
                    store.items.values.mapNotNullTo(referencedImages) { ItemImageStore.sanitizeFileName(it.imageFileName) }
                    store.subGhzShells.mapNotNullTo(referencedImages) { ItemImageStore.sanitizeFileName(it.imageFileName) }
                    for (imgName in referencedImages) {
                        val imgFile = File(imagesDir, imgName)
                        if (!imgFile.isFile || imgFile.length() <= 0L) continue
                        zos.putNextEntry(ZipEntry("${ItemImageStore.IMAGES_DIR_NAME}/$imgName"))
                        imgFile.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                        imagesCount++
                    }
                }
                BackupSummary(
                    filesCount = filesCount,
                    imagesCount = imagesCount,
                    shellsCount = store.subGhzShells.size,
                )
            }
        }
    }

    suspend fun restoreBackupZip(inputStream: InputStream): Result<BackupSummary> = withContext(Dispatchers.IO) {
        metaMutex.withLock {
            val stageRoot = File(libraryRoot.parentFile ?: libraryRoot, ".backup_stage_${UUID.randomUUID()}")
            var mutatedLive = false
            try {
                val validFolders = ItemKind.entries.associateBy { it.folder }
                val allowedImageExts = setOf("jpg", "jpeg", "png", "webp")
                val stagedFiles = LinkedHashMap<String, Pair<ItemKind, File>>()
                val stagedImages = LinkedHashMap<String, File>()
                var stagedMeta: LibraryMetaStore? = null
                var entryCount = 0
                var totalBytes = 0L

                val stageFilesDir = File(stageRoot, "files")
                val stageImagesDir = File(stageRoot, "images")
                stageFilesDir.mkdirs()
                stageImagesDir.mkdirs()

                ZipInputStream(inputStream).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        entryCount++
                        if (entryCount > MAX_BACKUP_ENTRIES) {
                            error("Backup archive has too many entries")
                        }
                        val name = entry.name.replace('\\', '/')
                        if (name.startsWith("/") || name.contains("..") || name.any { it.code < 0x20 || it.code == 0x7F }) {
                            error("Backup archive contains unsafe path: $name")
                        }
                        when {
                            name == "library_meta.json" -> {
                                val bytes = readZipEntryBounded(zis, minOf(MAX_BACKUP_TOTAL_BYTES - totalBytes, MAX_META_BYTES))
                                totalBytes += bytes.size
                                val raw = bytes.toString(Charsets.UTF_8).replace("\"CARDS_KEYS\"", "\"FLIPPER_KEYS\"")
                                if (raw.isNotBlank()) {
                                    stagedMeta = json.decodeFromString<LibraryMetaStore>(raw)
                                }
                            }
                            name.startsWith("library/") -> {
                                val parts = name.removePrefix("library/").split('/')
                                if (parts.size != 2) continue
                                val kind = validFolders[parts[0]] ?: continue
                                val fileName = ItemImageStore.sanitizeFileName(parts[1]) ?: continue
                                if (!fileName.endsWith(".${kind.extension}", ignoreCase = true)) continue
                                val stagedFile = File(stageFilesDir, "${stagedFiles.size}_${fileName.takeLast(64)}")
                                val written = copyZipEntryBounded(zis, stagedFile, MAX_BACKUP_TOTAL_BYTES - totalBytes)
                                totalBytes += written
                                stagedFiles["${kind.folder}/$fileName"] = kind to stagedFile
                            }
                            name.startsWith("${ItemImageStore.IMAGES_DIR_NAME}/") -> {
                                val rel = name.removePrefix("${ItemImageStore.IMAGES_DIR_NAME}/")
                                if (rel.contains('/')) continue
                                val safeImg = ItemImageStore.sanitizeFileName(rel) ?: continue
                                val ext = safeImg.substringAfterLast('.', "").lowercase(Locale.ROOT)
                                if (ext !in allowedImageExts) continue
                                val stagedFile = File(stageImagesDir, "${stagedImages.size}_${safeImg.takeLast(64)}")
                                val written = copyZipEntryBounded(zis, stagedFile, MAX_BACKUP_TOTAL_BYTES - totalBytes)
                                totalBytes += written
                                stagedImages[safeImg] = stagedFile
                            }
                        }
                    }
                }

                if (stagedFiles.isEmpty() && stagedMeta == null) {
                    error("No RayPad backup data found in archive")
                }

                // Validate local metadata upfront before mutating any live files on disk.
                val currentMeta = readMetaForWriteLocked()
                if (!libraryRoot.exists()) libraryRoot.mkdirs()

                val itemIdRemap = HashMap<String, String>()
                var filesRestored = 0
                mutatedLive = true
                for ((origId, pair) in stagedFiles) {
                    val (kind, stagedFile) = pair
                    val origFileName = origId.substringAfter('/')
                    val dir = File(libraryRoot, kind.folder).apply { mkdirs() }
                    val target = File(dir, origFileName)
                    val finalFileName = when {
                        !target.exists() -> {
                            copyFileAtomically(stagedFile, target)
                            filesRestored++
                            origFileName
                        }
                        target.isFile && filesHaveSameBytes(target, stagedFile) -> origFileName
                        else -> {
                            val stem = origFileName.substringBeforeLast('.').take(MAX_BASE_NAME_CHARS)
                            var suffix = 2
                            var candidate = File(dir, "${stem}_$suffix.${kind.extension}")
                            // A copy from an earlier restore of this backup is reused instead of repeated.
                            while (candidate.exists() && !(candidate.isFile && filesHaveSameBytes(candidate, stagedFile))) {
                                suffix++
                                candidate = File(dir, "${stem}_$suffix.${kind.extension}")
                            }
                            if (!candidate.exists()) {
                                copyFileAtomically(stagedFile, candidate)
                                filesRestored++
                            }
                            candidate.name
                        }
                    }
                    itemIdRemap[origId] = "${kind.folder}/$finalFileName"
                }

                val imageRemap = HashMap<String, String>()
                var imagesRestored = 0
                fun commitImageIfPresent(rawImgName: String?): String? {
                    val safeImg = ItemImageStore.sanitizeFileName(rawImgName) ?: return null
                    imageRemap[safeImg]?.let { return it }
                    val stagedImg = stagedImages[safeImg] ?: return null
                    if (!imagesDir.exists()) imagesDir.mkdirs()
                    val existing = File(imagesDir, safeImg)
                    val finalName = when {
                        !existing.exists() -> {
                            copyFileAtomically(stagedImg, existing)
                            imagesRestored++
                            safeImg
                        }
                        existing.isFile && filesHaveSameBytes(existing, stagedImg) -> safeImg
                        else -> {
                            val stem = safeImg.substringBeforeLast('.').take(MAX_BASE_NAME_CHARS)
                            val ext = safeImg.substringAfterLast('.', "jpg")
                            var suffix = 2
                            var candidate = "${stem}_$suffix.$ext"
                            while (File(imagesDir, candidate).exists()) {
                                suffix++
                                candidate = "${stem}_$suffix.$ext"
                            }
                            copyFileAtomically(stagedImg, File(imagesDir, candidate))
                            imagesRestored++
                            candidate
                        }
                    }
                    imageRemap[safeImg] = finalName
                    return finalName
                }

                var shellsRestored = 0
                stagedMeta?.let { incoming ->
                    val mergedItems = currentMeta.items.toMutableMap()
                    for ((origId, meta) in incoming.items) {
                        val mappedId = itemIdRemap[origId] ?: origId
                        if (mappedId in mergedItems) continue
                        val backing = backingFileForId(mappedId)
                        if (backing == null || !backing.isFile) continue
                        val mappedImg = commitImageIfPresent(meta.imageFileName)
                            ?: meta.imageFileName?.let { ItemImageStore.sanitizeFileName(it) }
                                ?.takeIf { File(imagesDir, it).isFile }
                        mergedItems[mappedId] = meta.copy(imageFileName = mappedImg)
                    }
                    val existingShellKeys = currentMeta.subGhzShells.map { it.name.trim().lowercase(Locale.ROOT) }.toMutableSet()
                    val mergedShells = currentMeta.subGhzShells.toMutableList()
                    for (shell in incoming.subGhzShells) {
                        val key = shell.name.trim().lowercase(Locale.ROOT)
                        if (key.isNotEmpty() && existingShellKeys.add(key)) {
                            val mappedImg = commitImageIfPresent(shell.imageFileName)
                                ?: shell.imageFileName?.let { ItemImageStore.sanitizeFileName(it) }
                                    ?.takeIf { File(imagesDir, it).isFile }
                            mergedShells.add(shell.copy(imageFileName = mappedImg))
                            shellsRestored++
                        }
                    }
                    val existingTplIds = currentMeta.subGhzTemplates.map { it.id }.toMutableSet()
                    val mergedTemplates = currentMeta.subGhzTemplates.toMutableList()
                    for (tpl in incoming.subGhzTemplates) {
                        if (existingTplIds.add(tpl.id)) {
                            mergedTemplates.add(tpl)
                        }
                    }
                    writeMetaLocked(
                        LibraryMetaStore(
                            items = mergedItems,
                            subGhzTemplates = mergedTemplates,
                            subGhzShells = mergedShells,
                        ),
                    )
                }

                parsedFileCache.clear()
                reloadLocked()
                Result.success(
                    BackupSummary(
                        filesCount = filesRestored,
                        imagesCount = imagesRestored,
                        shellsCount = shellsRestored,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (mutatedLive) {
                    parsedFileCache.clear()
                    runCatching { reloadLocked() }
                }
                throw e
            } catch (t: Throwable) {
                if (mutatedLive) {
                    parsedFileCache.clear()
                    runCatching { reloadLocked() }
                }
                Result.failure(t)
            } finally {
                runCatching { stageRoot.deleteRecursively() }
            }
        }
    }

    private fun copyZipEntryBounded(stream: InputStream, target: File, maxBytes: Long): Long {
        val buf = ByteArray(8192)
        var readTotal = 0L
        FileOutputStream(target).use { out ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                readTotal += n
                if (readTotal > maxBytes) {
                    error("Backup archive exceeds ${MAX_BACKUP_TOTAL_BYTES / (1024L * 1024L)} MB size limit")
                }
                out.write(buf, 0, n)
            }
        }
        return readTotal
    }

    private fun filesHaveSameBytes(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        a.inputStream().use { ia ->
            b.inputStream().use { ib ->
                val ba = ByteArray(8192)
                val bb = ByteArray(8192)
                while (true) {
                    val na = ia.read(ba)
                    val nb = ib.read(bb)
                    if (na != nb) return false
                    if (na < 0) return true
                    for (i in 0 until na) {
                        if (ba[i] != bb[i]) return false
                    }
                }
            }
        }
    }

    private fun moveAtomically(tmp: File, target: File) {
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun copyFileAtomically(source: File, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${tmpSeq.incrementAndGet()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                source.inputStream().use { it.copyTo(out) }
                out.flush()
                runCatching { out.fd.sync() }
            }
            moveAtomically(tmp, target)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun readZipEntryBounded(stream: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var readTotal = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            readTotal += n
            if (readTotal > maxBytes) {
                error("Backup archive exceeds ${MAX_BACKUP_TOTAL_BYTES / (1024L * 1024L)} MB size limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${tmpSeq.incrementAndGet()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            moveAtomically(tmp, target)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    companion object {
        private const val MAX_BASE_NAME_CHARS = 120
        // Export has no limits, so these only stop hostile archives and must stay above any real library.
        private const val MAX_BACKUP_ENTRIES = 50_000
        private const val MAX_BACKUP_TOTAL_BYTES = 512L * 1024L * 1024L
        private const val MAX_META_BYTES = 8L * 1024L * 1024L
        private val tmpSeq = AtomicLong(0L)
        private val ITEM_COMPARATOR: Comparator<SavedItem> =
            compareByDescending<SavedItem> { it.isPinned }
                .thenBy { it.title.lowercase(Locale.ROOT) }

        internal fun createForDirectory(rootDir: File): LibraryRepository =
            LibraryRepository(
                libraryRoot = File(rootDir, "library"),
                metaFile = File(rootDir, "library_meta.json"),
                imagesDir = File(rootDir, ItemImageStore.IMAGES_DIR_NAME),
            )
    }
}

/**
 * Opens a SAF destination with `"wt"` so overwriting a larger backup truncates trailing bytes
 * instead of leaving a broken ZIP end-of-central-directory for external tools. Falls back to `"w"`
 * (truncating the underlying channel when seekable) for document providers that reject `"wt"`.
 */
internal fun openTruncatingOutputStream(
    openWithMode: (mode: String) -> OutputStream?,
): OutputStream? {
    val truncatingError = try {
        openWithMode("wt")?.let { return it }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        e
    } catch (e: UnsupportedOperationException) {
        e
    } catch (e: FileNotFoundException) {
        e
    }
    val fallback = try {
        openWithMode("w")
    } catch (fallbackError: Throwable) {
        if (truncatingError != null) fallbackError.addSuppressed(truncatingError)
        throw fallbackError
    }
    if (fallback is FileOutputStream) {
        runCatching { fallback.channel.truncate(0L) }
    }
    return fallback
}
