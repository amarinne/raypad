package com.ez.flipperremote.catalog

import android.content.Context
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.interruptingOnCancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

class IrdbRepository(private val context: Context) {
    private class FetchLock(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val loadMutex = Mutex()
    private val fetchLocksGuard = Any()
    private val fetchLocks = HashMap<String, FetchLock>()
    private val cacheRoot = File(context.filesDir, "irdb_cache")
    private val cachedUniqueKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var cachedKeysIndexed: Boolean = false

    @Volatile
    private var cachedIndex: ParsedCatalogIndex? = null

    suspend fun getCatalog(): ParsedCatalogIndex {
        cachedIndex?.let { return it }
        return loadMutex.withLock {
            cachedIndex?.let { return@withLock it }
            val (parsedNonEmpty, loaded) = withContext(Dispatchers.IO) {
                val parsed = runCatching {
                    parseAssetCatalog()
                }.getOrDefault(ParsedCatalogIndex(IrdbIndexEngine.DEFAULT_SOURCES, emptyList()))
                val statefulEntries = IrdbIndexEngine.buildStatefulAcCatalogEntries()
                val combinedSources = listOf(IrdbIndexEngine.STATEFUL_AC_SOURCE) + parsed.sources
                val nonEmpty = parsed.entries.isNotEmpty()
                if (nonEmpty) {
                    ensureCachedKeysIndexed()
                }
                nonEmpty to ParsedCatalogIndex(
                    sources = combinedSources,
                    entries = statefulEntries + parsed.entries,
                )
            }
            if (parsedNonEmpty) {
                cachedIndex = loaded
            }
            loaded
        }
    }

    private fun ensureCachedKeysIndexed() {
        if (cachedKeysIndexed) return
        if (cacheRoot.isDirectory) {
            cacheRoot.walkTopDown().forEach { f ->
                if (!f.isFile || f.length() <= 0L) return@forEach
                val rel = f.relativeTo(cacheRoot).invariantSeparatorsPath
                val slash = rel.indexOf('/')
                if (slash <= 1 || rel[0] != 's') return@forEach
                val sourceId = rel.substring(1, slash).toIntOrNull() ?: return@forEach
                val rest = rel.substring(slash + 1)
                if (!rest.endsWith(".ir")) return@forEach
                val originalPath = when {
                    rest.endsWith(".ir.ir") -> rest.removeSuffix(".ir")
                    sourceId == IrdbRemoteEntry.SOURCE_SMART_IR -> rest.removeSuffix(".ir") + ".json"
                    else -> rest.removeSuffix(".ir")
                }
                cachedUniqueKeys.add("$sourceId:$originalPath")
            }
        }
        cachedKeysIndexed = true
    }

    fun getCachedUniqueKeysSnapshot(): Set<String> = cachedUniqueKeys.toSet()

    fun getCachedCount(): Int = cachedUniqueKeys.size

    suspend fun getEntries(): List<IrdbRemoteEntry> = getCatalog().entries

    suspend fun getSources(): List<CatalogSource> = getCatalog().sources

    suspend fun getCategories(sourceId: Int? = null, dedupMirrors: Boolean = true): List<IrdbCategorySummary> {
        val entries = getEntries()
        val keys = cachedUniqueKeys
        return withContext(Dispatchers.Default) {
            IrdbIndexEngine.summarizeCategories(
                entries = entries,
                dedupMirrors = dedupMirrors,
                sourceId = sourceId,
            ) { it.isStatefulAcPreset || it.uniqueKey in keys }
        }
    }

    suspend fun getBrands(
        category: String? = null,
        categoryGroup: Set<String>? = null,
        includeConverted: Boolean = false,
        dedupMirrors: Boolean = true,
        sourceId: Int? = null,
    ): List<CatalogBrandSummary> {
        val entries = getEntries()
        return withContext(Dispatchers.Default) {
            IrdbIndexEngine.summarizeBrands(
                entries = entries,
                category = category,
                categoryGroup = categoryGroup,
                includeConverted = includeConverted,
                dedupMirrors = dedupMirrors,
                sourceId = sourceId,
            )
        }
    }

    suspend fun searchCatalog(
        query: String = "",
        category: String? = null,
        categoryGroup: Set<String>? = null,
        brandExact: String? = null,
        sourceId: Int? = null,
        protocolFilter: String? = null,
        rawOnly: Boolean = false,
        includeConverted: Boolean = false,
        cachedOnly: Boolean = false,
        dedupMirrors: Boolean = true,
        limit: Int = IrdbIndexEngine.DEFAULT_SEARCH_LIMIT,
    ): CatalogSearchResult {
        val entries = getEntries()
        val cachedSnapshot = cachedUniqueKeys
        return withContext(Dispatchers.Default) {
            IrdbIndexEngine.searchCatalog(
                entries = entries,
                query = query,
                category = category,
                categoryGroup = categoryGroup,
                brandExact = brandExact,
                sourceId = sourceId,
                protocolFilter = protocolFilter,
                rawOnly = rawOnly,
                includeConverted = includeConverted,
                cachedOnly = cachedOnly,
                dedupMirrors = dedupMirrors,
                cachedUniqueKeys = cachedSnapshot,
                limit = limit,
            )
        }
    }

    suspend fun search(
        query: String,
        category: String? = null,
        sourceId: Int? = null,
        limit: Int = IrdbIndexEngine.DEFAULT_SEARCH_LIMIT,
    ): List<IrdbRemoteEntry> {
        val entries = getEntries()
        return withContext(Dispatchers.Default) {
            IrdbIndexEngine.search(entries, query, category, sourceId, limit)
        }
    }

    suspend fun findSiblings(
        fingerprints: Set<String>,
        excludePath: String? = null,
        limit: Int = IrdbIndexEngine.DEFAULT_SIBLING_LIMIT,
    ): List<IrdbRemoteEntry> {
        val entries = getEntries()
        return withContext(Dispatchers.Default) {
            IrdbIndexEngine.findSiblings(entries, fingerprints, excludePath, limit)
        }
    }

    fun isCached(entry: IrdbRemoteEntry): Boolean {
        if (entry.isStatefulAcPreset) return true
        if (cachedKeysIndexed) return entry.uniqueKey in cachedUniqueKeys
        val f = cacheFileFor(entry) ?: return false
        return f.isFile && f.length() > 0L
    }

    suspend fun fetchIrContent(entry: IrdbRemoteEntry): Result<String> = withContext(Dispatchers.IO) {
        if (entry.isStatefulAcPreset) {
            val family = IrdbIndexEngine.resolveStatefulAcFamily(entry)
                ?: return@withContext Result.failure(IllegalArgumentException("Unknown AC family: ${entry.path}"))
            return@withContext Result.success(StatefulAcEncoder.exportSnapshotIrFile(family, AcState()))
        }
        val target = cacheFileFor(entry)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid catalog path: ${entry.path}"))
        if (target.isFile && target.length() > 0L) {
            cachedUniqueKeys.add(entry.uniqueKey)
            return@withContext runCatching { readCachedIr(target) }
        }
        val source = getCatalog().sources.firstOrNull { it.id == entry.sourceId }
            ?: IrdbIndexEngine.DEFAULT_SOURCES.firstOrNull { it.id == entry.sourceId }
            ?: return@withContext Result.failure(IllegalStateException("Unknown catalog source ${entry.sourceId}"))
        val url = IrdbIndexEngine.buildRawGithubUrl(source.repo, source.rev, entry.path)
        withKeyLock(entry.uniqueKey) {
            if (target.isFile && target.length() > 0L) {
                cachedUniqueKeys.add(entry.uniqueKey)
                return@withKeyLock runCatching { readCachedIr(target) }
            }
            val job = currentCoroutineContext()[Job]
            val result = runCatching {
                currentCoroutineContext().ensureActive()
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    requestMethod = "GET"
                }
                val downloaded = try {
                    interruptingOnCancel(interrupt = conn::disconnect) {
                        val code = conn.responseCode
                        if (code != HttpURLConnection.HTTP_OK) {
                            error("HTTP $code fetching ${entry.brand} ${entry.model}")
                        }
                        val declaredLen = conn.contentLengthLong
                        if (declaredLen > MAX_IR_RESPONSE_BYTES) {
                            error("Response too large ($declaredLen bytes) fetching ${entry.brand} ${entry.model}")
                        }
                        conn.inputStream.use { stream ->
                            readBoundedUtf8(stream, MAX_IR_RESPONSE_BYTES) {
                                job?.ensureActive()
                            }
                        }
                    }
                } finally {
                    runCatching { conn.disconnect() }
                }
                val isSmartIr = entry.sourceId == IrdbRemoteEntry.SOURCE_SMART_IR || entry.path.endsWith(".json", true)
                val flipperIrText = if (isSmartIr) {
                    if (!downloaded.trimStart().startsWith("{")) {
                        error("Invalid SmartIR JSON for ${entry.brand} ${entry.model}")
                    }
                    SmartIrConverter.convertJsonToFlipperIr(downloaded, "${entry.brand} ${entry.model}").getOrThrow()
                } else {
                    downloaded
                }
                if (!isValidFlipperIrContent(flipperIrText)) {
                    error("Invalid Flipper IR content for ${entry.brand} ${entry.model}")
                }
                writeAtomically(target, flipperIrText)
                cachedUniqueKeys.add(entry.uniqueKey)
                flipperIrText
            }
            result.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                // A cancelled download fails with the socket error from disconnect().
                currentCoroutineContext().ensureActive()
                if (err is java.net.UnknownHostException ||
                    err is java.net.ConnectException ||
                    err is java.net.SocketTimeoutException
                ) {
                    return@withKeyLock Result.failure(
                        IllegalStateException("Offline · preset not cached", err),
                    )
                }
            }
            result
        }
    }

    suspend fun downloadCategoryPack(
        category: String,
        sourceId: Int? = null,
        onProgress: (IrdbPackProgress) -> Unit,
    ): IrdbPackProgress {
        currentCoroutineContext().ensureActive()
        val list = getEntries().filter { it.category == category && (sourceId == null || it.sourceId == sourceId) }
        val total = list.size
        if (total == 0) return IrdbPackProgress(category, 0, 0)
        val nextIndex = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val progressLock = Any()
        var lastReportedCompleted = 0
        val workerCount = minOf(PACK_DOWNLOAD_WORKERS, total)
        currentCoroutineContext().ensureActive()
        onProgress(IrdbPackProgress(category, 0, total, 0))
        coroutineScope {
            val workers = List(workerCount) {
                launch(Dispatchers.IO) {
                    while (isActive) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= total) break
                        val entry = list[idx]
                        val didFail = !isCached(entry) && fetchIrContent(entry).isFailure
                        if (!isActive) break
                        synchronized(progressLock) {
                            if (didFail) failed.incrementAndGet()
                            val done = completed.incrementAndGet()
                            if (done >= lastReportedCompleted) {
                                lastReportedCompleted = done
                                onProgress(IrdbPackProgress(category, done, total, failed.get()))
                            }
                        }
                    }
                }
            }
            workers.forEach { it.join() }
        }
        return IrdbPackProgress(category, completed.get(), total, failed.get())
    }

    private suspend fun <T> withKeyLock(key: String, block: suspend () -> T): T {
        val lock = synchronized(fetchLocksGuard) {
            val existing = fetchLocks[key]
            if (existing != null) {
                existing.waiters++
                existing
            } else {
                FetchLock(waiters = 1).also { fetchLocks[key] = it }
            }
        }
        return try {
            lock.mutex.withLock { block() }
        } finally {
            synchronized(fetchLocksGuard) {
                lock.waiters--
                if (lock.waiters <= 0) {
                    fetchLocks.remove(key, lock)
                }
            }
        }
    }

    private fun parseAssetCatalog(): ParsedCatalogIndex {
        val plain = runCatching {
            context.assets.open("irdb-index.json").use { input ->
                IrdbIndexEngine.parseCatalogIndex(input)
            }
        }.getOrNull()
        if (plain != null) return plain
        return context.assets.open("irdb-index.json.gz").use { input ->
            GZIPInputStream(input, 32_768).use { gz ->
                IrdbIndexEngine.parseCatalogIndex(gz)
            }
        }
    }

    private fun cacheFileFor(entry: IrdbRemoteEntry): File? =
        resolveCacheFile(cacheRoot, entry)

    companion object {
        internal const val MAX_IR_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val PACK_DOWNLOAD_WORKERS = 6
        private val tmpSeq = AtomicLong(0L)

        internal fun resolveCacheFile(cacheRoot: File, entry: IrdbRemoteEntry): File? {
            val path = entry.path
            if (path.isBlank() || path.contains('\\') || path.contains('\u0000')) return null
            if (path.split('/').any { it == ".." }) return null
            val trimmed = path.trimStart('/')
            if (trimmed.isBlank()) return null
            val clean = if (trimmed.endsWith(".json", ignoreCase = true)) {
                trimmed.dropLast(5) + ".ir"
            } else {
                "$trimmed.ir"
            }
            val target = File(cacheRoot, "s${entry.sourceId}/$clean")
            val canonicalRoot = runCatching { cacheRoot.canonicalFile.toPath() }.getOrNull() ?: return null
            val canonicalTarget = runCatching { target.canonicalFile.toPath() }.getOrNull() ?: return null
            if (!canonicalTarget.startsWith(canonicalRoot) || canonicalTarget == canonicalRoot) return null
            return target
        }

        /** Reads a cached preset and stores it back once if it was converted with the old BroadLink tick. */
        internal fun readCachedIr(target: File): String {
            val text = target.readText()
            val repaired = SmartIrConverter.repairLegacyTiming(text)
            if (repaired != text) runCatching { writeAtomically(target, repaired) }
            return repaired
        }

        internal fun isValidFlipperIrContent(text: String): Boolean {
            if (text.isBlank()) return false
            return text.lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed.startsWith("Filetype: IR signals file", ignoreCase = true) ||
                    trimmed.startsWith("name:", ignoreCase = true)
            }
        }

        internal fun readBoundedUtf8(
            input: InputStream,
            maxBytes: Int = MAX_IR_RESPONSE_BYTES,
            onChunk: () -> Unit = {},
        ): String {
            val baos = ByteArrayOutputStream(8_192)
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                onChunk()
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    error("Response exceeded $maxBytes byte limit")
                }
                baos.write(buf, 0, n)
            }
            return baos.toString(StandardCharsets.UTF_8.name())
        }

        internal fun writeAtomically(target: File, text: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.${tmpSeq.incrementAndGet()}.tmp")
            try {
                tmp.writeText(text)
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
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }
    }
}
