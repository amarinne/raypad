package com.ez.flipperremote

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.catalog.IrSignalMatcher
import com.ez.flipperremote.catalog.IrdbIndexEngine
import com.ez.flipperremote.catalog.IrdbMirrorDigest
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.catalog.IrdbRepository
import com.ez.flipperremote.catalog.ParsedCommandGroup
import com.ez.flipperremote.catalog.RawWaveformSignature
import com.ez.flipperremote.catalog.ButtonSignalQuery
import com.ez.flipperremote.catalog.CatalogLookupIndex
import com.ez.flipperremote.catalog.IrRawWaveformCodec
import com.ez.flipperremote.flipper.FlipperUsbIrReceiver
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.ExternalIrRouter
import com.ez.flipperremote.ir.external.FlipperBleIrTransmitter
import com.ez.flipperremote.ir.external.IrOutputMode
import com.ez.flipperremote.ir.external.IrTransportStatus
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.nfc.NfcBroadcastService
import com.ez.flipperremote.storage.LibraryRepository
import com.ez.flipperremote.ui.ItemImageBitmapCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.nio.file.Files
import java.util.Collections
import java.util.zip.GZIPInputStream

class RuntimeHardeningRegressionTest {

    // R1: ExternalIrRouter main-thread IPC avoidance
    @Test
    fun r1_externalIrRouterAvoidsSyncMainThreadIpcAndCancelsScope() {
        val src = File("src/main/java/com/ez/flipperremote/ir/external/ExternalIrRouter.kt").readText()
        assertFalse(
            "_status must not invoke buildStatus() synchronously during property initialization",
            src.contains("MutableStateFlow(buildStatus())"),
        )
        assertTrue(
            "usbEventsReceiver must dispatch refreshStatusAsync() instead of synchronous refreshStatus()",
            src.contains("refreshStatusAsync()"),
        )
        val isAvailIdx = src.indexOf("override val isExternalAvailable")
        val shouldHandleIdx = src.indexOf("override fun shouldHandleTransmit")
        val transmitIdx = src.indexOf("override suspend fun transmit")
        assertTrue(isAvailIdx >= 0 && shouldHandleIdx > isAvailIdx && transmitIdx > shouldHandleIdx)
        val isAvailBody = src.substring(isAvailIdx, shouldHandleIdx)
        val shouldHandleBody = src.substring(shouldHandleIdx, transmitIdx)
        assertFalse("isExternalAvailable must not call refreshStatus()", isAvailBody.contains("refreshStatus("))
        assertFalse("shouldHandleTransmit must not call refreshStatus()", shouldHandleBody.contains("refreshStatus("))
        assertTrue("close() must cancel routerScope", src.contains("routerScope.cancel()"))

        // Pure resolution contract remains intact
        assertEquals(
            IrOutputMode.FLIPPER_BLE,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = true,
                flipperUsbConnected = true,
                usbDongleConnected = false,
                wifiHubConfigured = false,
                wiredAudioReady = false,
            ),
        )
    }

    // R2: PhoneNfcController concurrency guards
    @Test
    fun r2_phoneNfcControllerSerializesRefreshAndScanAndUsesAtomicClearError() {
        val src = File("src/main/java/com/ez/flipperremote/nfc/PhoneNfcController.kt").readText()
        val refreshStart = src.indexOf("suspend fun refreshCapabilitiesAsync()")
        val recoverStart = src.indexOf("private suspend fun recoverRootOverrideStateLocked")
        assertTrue(refreshStart >= 0 && recoverStart > refreshStart)
        val refreshBody = src.substring(refreshStart, recoverStart)
        assertTrue(
            "refreshCapabilitiesAsync must serialize with transitionMutex.withLock",
            refreshBody.contains("transitionMutex.withLock"),
        )

        val clearStart = src.indexOf("fun clearError()")
        val scanStart = src.indexOf("fun startScanning(")
        val stopScanStart = src.indexOf("fun stopScanning()")
        assertTrue(clearStart >= 0 && scanStart > clearStart && stopScanStart > scanStart)
        val clearBody = src.substring(clearStart, scanStart)
        val scanBody = src.substring(scanStart, stopScanStart)
        assertTrue("clearError must use atomic _state.update", clearBody.contains("_state.update"))
        assertTrue("startScanning must guard against transitionMutex", scanBody.contains("transitionMutex.tryLock()"))
        assertTrue("startScanning must release transitionMutex in finally", scanBody.contains("transitionMutex.unlock()"))
    }

    // R3: SmartIR case-insensitive cache key & GZIP streaming parity
    @Test
    fun r3_smartIrResolveCacheFileStripsUppercaseJsonSuffixCaseInsensitively() {
        val tmpRoot = Files.createTempDirectory("irdb-cache-r3-").toFile()
        try {
            val lowerEntry = IrdbRemoteEntry(
                path = "codes/climate/1000.json",
                category = "ACs",
                brand = "Daikin",
                model = "1000",
                sourceId = IrdbRemoteEntry.SOURCE_SMART_IR,
            )
            val upperEntry = lowerEntry.copy(path = "codes/climate/1000.JSON")
            val mixedEntry = lowerEntry.copy(path = "codes/climate/1000.Json")
            val irEntry = IrdbRemoteEntry(
                path = "TVs/Samsung/BN59.ir",
                category = "TVs",
                brand = "Samsung",
                model = "BN59",
                sourceId = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
            )

            val lowerFile = IrdbRepository.resolveCacheFile(tmpRoot, lowerEntry)
            val upperFile = IrdbRepository.resolveCacheFile(tmpRoot, upperEntry)
            val mixedFile = IrdbRepository.resolveCacheFile(tmpRoot, mixedEntry)
            val irFile = IrdbRepository.resolveCacheFile(tmpRoot, irEntry)

            assertNotNull(lowerFile)
            assertEquals(lowerFile, upperFile)
            assertEquals(lowerFile, mixedFile)
            assertTrue(upperFile!!.name.endsWith("1000.ir"))
            assertFalse(upperFile.name.endsWith(".JSON.ir"))
            assertNotNull(irFile)
            assertTrue(irFile!!.name.endsWith("BN59.ir.ir"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun r3_gzipAndLowAvailableStreamsParseIdenticallyToStringParser() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        assertTrue("Expected bundled irdb-index.json.gz", gzFile.isFile)
        val gzBytes = gzFile.readBytes()
        val rawBytes = GZIPInputStream(ByteArrayInputStream(gzBytes)).use { it.readBytes() }
        val rawJson = rawBytes.toString(Charsets.UTF_8)

        // Stream with available() == 1 (just like GZIPInputStream)
        val oneAvailStream = object : FilterInputStream(ByteArrayInputStream(rawBytes)) {
            override fun available(): Int = 1
        }
        val fromGzip = GZIPInputStream(ByteArrayInputStream(gzBytes)).use { gz ->
            IrdbIndexEngine.parseCatalogIndex(gz)
        }
        val fromOneAvail = IrdbIndexEngine.parseCatalogIndex(oneAvailStream)
        val fromString = IrdbIndexEngine.parseCatalogIndex(rawJson)

        assertEquals(fromGzip.sources, fromString.sources)
        assertEquals(fromGzip.entries.size, fromString.entries.size)
        assertEquals(fromGzip.entries.size, fromOneAvail.entries.size)
        for (i in fromGzip.entries.indices) {
            val a = fromGzip.entries[i]
            val b = fromString.entries[i]
            assertEquals("Entry $i path", a.path, b.path)
            assertEquals("Entry $i brand", a.brand, b.brand)
            assertEquals("Entry $i model", a.model, b.model)
            assertEquals("Entry $i category", a.category, b.category)
            assertEquals("Entry $i buttons", a.buttons, b.buttons)
            assertEquals("Entry $i fingerprints", a.fingerprints, b.fingerprints)
            assertEquals("Entry $i exactSignalHash", a.exactSignalHash, b.exactSignalHash)
            assertEquals("Entry $i commandGroups", a.commandGroups, b.commandGroups)
            assertEquals("Entry $i rawSignatures", a.rawSignatures, b.rawSignatures)
        }
    }

    // R4: BLE flow budget atomic deduction & cancellation cleanup
    @Test
    fun r4_bleFlowBudgetDeductionIsAtomicAndPreservesDisconnectSentinel() {
        val budget = MutableStateFlow(100)
        FlipperBleIrTransmitter.deductFlowBudget(budget, 40)
        assertEquals(60, budget.value)
        FlipperBleIrTransmitter.deductFlowBudget(budget, 80)
        assertEquals(0, budget.value)

        // Negative disconnect sentinel must never be overwritten to 0
        budget.value = -1
        FlipperBleIrTransmitter.deductFlowBudget(budget, 20)
        assertEquals(-1, budget.value)

        // The Flipper announces a full buffer only when its own count reaches 0, and it can do so before the write
        // that emptied it returns. That fresh budget must stay whole, or the two counts never meet at 0 again.
        budget.value = 244
        val wrote = runBlocking {
            FlipperBleIrTransmitter.spendFlowBudget(budget, 244) {
                assertEquals("Budget must be spent before the write starts", 0, budget.value)
                budget.value = 1024
                true
            }
        }
        assertTrue(wrote)
        assertEquals(1024, budget.value)

        val src = File("src/main/java/com/ez/flipperremote/ir/external/FlipperBleIrTransmitter.kt").readText()
        val openIdx = src.indexOf("private suspend fun openSession(")
        val connectHelperIdx = src.indexOf("private fun connectGattLe(")
        assertTrue(openIdx >= 0 && connectHelperIdx > openIdx)
        val openBody = src.substring(openIdx, connectHelperIdx)
        assertTrue("openSession must explicitly catch CancellationException during ready.await()", openBody.contains("catch (e: CancellationException)"))
        assertTrue("openSession must close session on CancellationException during configureNotificationsAndFlowControl()", openBody.contains("session.close()\n            throw e"))
        assertTrue("reusedSession cancellation must close active session", src.contains("closeActiveSessionLocked(sendAppExit = false)\n                    throw e"))
        assertTrue("pendingRpc must clear by reference identity", src.contains("val pending = commandId to responseDeferred") && src.contains("pendingRpc.compareAndSet(pending, null)"))
        val writeFlowBody = src.substringAfter("private suspend fun writeFlowControlled(").substringBefore("private suspend fun enableNotifications(")
        assertTrue("writeFlowControlled must close session on write failure", writeFlowBody.contains("if (!ok) {") && writeFlowBody.contains("close()\n                    return Result.failure(IllegalStateException(\"Flipper Bluetooth write failed\"))"))
        assertFalse("FlipperBleIrTransmitter must not use preview CINNAMON_BUN API", src.contains("CINNAMON_BUN"))
        assertFalse("FlipperBleIrTransmitter must not use preview BluetoothGattConnectionSettings", src.contains("BluetoothGattConnectionSettings"))
    }

    @Test
    fun failedNfcSwitchStopsTheHceCardItReplaces() {
        val src = File("src/main/java/com/ez/flipperremote/nfc/PhoneNfcController.kt").readText()
        val body = src.substringAfter("private fun failWith(").substringBefore("return Result.failure")
        val clear = body.indexOf("if (_state.value is PhoneNfcState.EmulatingHce) clearHceBridge()")
        val replace = body.indexOf("_state.value = PhoneNfcState.Error(")
        assertTrue("HCE must be cleared while the old state is still known", clear in 0 until replace)
    }

    @Test
    fun usbReceiverRestartAlwaysWaitsForTheOldestReader() = runBlocking {
        // Dispatcher that can hold queued coroutines so J2 is cancelled before it ever dispatches.
        class PausableDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
            private val paused = AtomicBoolean(false)
            private val queued = Collections.synchronizedList(mutableListOf<Pair<CoroutineContext, Runnable>>())

            fun pause() = paused.set(true)

            fun resume() {
                paused.set(false)
                val snapshot = synchronized(queued) {
                    queued.toList().also { queued.clear() }
                }
                for ((ctx, block) in snapshot) {
                    delegate.dispatch(ctx, block)
                }
            }

            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (paused.get()) {
                    queued.add(context to block)
                } else {
                    delegate.dispatch(context, block)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = PausableDispatcher(Dispatchers.Default)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val j1Started = CompletableDeferred<Unit>()
        val j1ReleaseGate = CompletableDeferred<Unit>()
        val j3Opened = CompletableDeferred<Unit>()

        try {
            val j1 = FlipperUsbIrReceiver.launchReaderSequentially(scope, dispatcher, prevJob = null) {
                try {
                    j1Started.complete(Unit)
                    CompletableDeferred<Unit>().await()
                } finally {
                    withContext(NonCancellable) {
                        j1ReleaseGate.await()
                        events.add("J1:released")
                    }
                }
            }
            withTimeout(2_000L) { j1Started.await() }

            // Stop 1 -> Start 2 -> Stop 2 before dispatcher runs J2 -> Start 3.
            dispatcher.pause()
            j1.cancel()
            val j2 = FlipperUsbIrReceiver.launchReaderSequentially(scope, dispatcher, prevJob = j1) {
                events.add("J2:opened")
            }
            j2.cancel()
            val j3 = FlipperUsbIrReceiver.launchReaderSequentially(scope, dispatcher, prevJob = j2) {
                events.add("J3:opened")
                j3Opened.complete(Unit)
            }
            dispatcher.resume()

            delay(40L)
            assertFalse("J3 must wait for J1 even when J2 was cancelled before dispatch", j3Opened.isCompleted)
            assertEquals(emptyList<String>(), events.toList())

            j1ReleaseGate.complete(Unit)
            withTimeout(2_000L) { j3Opened.await() }
            j3.join()
            assertEquals(listOf("J1:released", "J3:opened"), events.toList())
        } finally {
            j1ReleaseGate.complete(Unit)
            scope.cancel()
        }
    }

    // R5: NfcBroadcastService serialized action queue never drops Stop behind Toggle
    @Test
    fun r5_nfcServiceActionQueueSerializesToggleThenStopWithoutDropping() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val queue = NfcBroadcastService.SerializedActionQueue(scope)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val toggleStarted = CompletableDeferred<Unit>()
            val releaseToggle = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Int>()
            var drainCount = 0

            queue.enqueue(
                runAction = {
                    order.add("toggle:start")
                    toggleStarted.complete(Unit)
                    releaseToggle.await()
                    order.add("toggle:end")
                },
                onQueueDrained = { drainCount++ },
            )

            withTimeout(2_000L) { toggleStarted.await() }
            assertTrue(queue.hasPendingActions())

            // Enqueue a failing action and then STOP while toggle is still running
            queue.enqueue(
                runAction = {
                    order.add("error:action")
                    error("simulated failure")
                },
                onQueueDrained = { drainCount++ },
            )
            queue.enqueue(
                runAction = {
                    order.add("stop:run")
                },
                onQueueDrained = {
                    drainCount++
                    drained.complete(drainCount)
                },
            )

            releaseToggle.complete(Unit)
            val finalDrains = withTimeout(2_000L) { drained.await() }
            assertEquals(1, finalDrains)
            assertFalse(queue.hasPendingActions())
            assertEquals(listOf("toggle:start", "toggle:end", "error:action", "stop:run"), order.toList())
        } finally {
            scope.cancel()
        }
    }

    // R6: Bitmap recycle on error + ItemImageBitmapCache.evict + Compose stability
    @Test
    fun r6_imageBitmapCacheEvictsAllSizeBucketsAndDecodeRecyclesOnFailure() {
        ItemImageBitmapCache.clear()
        val fakeA = fakeImageBitmap(64, 64)
        val fakeB = fakeImageBitmap(64, 64)
        val pathA = "/tmp/item_a.jpg"
        val pathB = "/tmp/item_b.jpg"

        for (bucket in intArrayOf(128, 256, 640, 1280)) {
            ItemImageBitmapCache.put(pathA, bucket, fakeA)
            ItemImageBitmapCache.put(pathB, bucket, fakeB)
        }
        ItemImageBitmapCache.evict(pathA)

        for (bucket in intArrayOf(128, 256, 640, 1280)) {
            assertNull("Expected bucket $bucket evicted for $pathA", ItemImageBitmapCache.get(pathA, bucket))
            assertNotNull("Expected bucket $bucket retained for $pathB", ItemImageBitmapCache.get(pathB, bucket))
        }
        ItemImageBitmapCache.clear()

        val storeSrc = File("src/main/java/com/ez/flipperremote/storage/ItemImageStore.kt").readText()
        val roundedIdx = storeSrc.indexOf("fun decodeRoundedSquareBitmap(")
        assertTrue(roundedIdx >= 0)
        val roundedBody = storeSrc.substring(roundedIdx, storeSrc.indexOf("internal fun computeInSampleSize", roundedIdx))
        assertTrue("decodeRoundedSquareBitmap must recycle out on failure", roundedBody.contains("out.recycle()"))

        val keysSrc = File("src/main/java/com/ez/flipperremote/ui/HandheldKeys.kt").readText()
        assertFalse("HardwareCircleKey must not declare unstable key: Any?", keysSrc.contains("key: Any? = label"))
    }

    // R7: LibraryRepository atomic moves & fast in-place metadata updates
    @Test
    fun r7_libraryRepositoryMetadataUpdatesPatchInPlaceAndPersistAcrossReload() = runBlocking {
        val tmpDir = Files.createTempDirectory("lib-repo-r7-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(tmpDir)
            val irContent = """
                Filetype: IR signals file
                Version: 1
                #
                name: Power
                type: parsed
                protocol: NEC
                address: 00 00 00 00
                command: 45 00 00 00
            """.trimIndent()

            val alpha = repo.saveFile(ItemKind.IR, "Alpha_TV", irContent)
            val zebra = repo.saveFile(ItemKind.IR, "Zebra_Fan", irContent)
            assertEquals(listOf(alpha.id, zebra.id), repo.items.value.map { it.id })

            // Pin Zebra -> moves ahead of Alpha immediately
            repo.togglePin(zebra.id)
            assertEquals(listOf(zebra.id, alpha.id), repo.items.value.map { it.id })
            assertTrue(repo.items.value.first().isPinned)

            // Update room, category, note, displayName in-place
            repo.setRoom(alpha.id, "Bedroom")
            repo.setCategory(alpha.id, DeviceCategory.AUDIO)
            repo.setNote(alpha.id, "Spare remote")
            repo.setDisplayName(alpha.id, "AAA Speaker")
            repo.togglePin(zebra.id) // unpin Zebra -> AAA Speaker sorts before Zebra_Fan

            assertEquals(listOf(alpha.id, zebra.id), repo.items.value.map { it.id })
            val updatedAlpha = repo.items.value.first { it.id == alpha.id }
            assertEquals("AAA Speaker", updatedAlpha.title)
            assertEquals("Bedroom", updatedAlpha.room)
            assertEquals(DeviceCategory.AUDIO, updatedAlpha.category)
            assertEquals("Spare remote", updatedAlpha.note)
            assertFalse(updatedAlpha.isPinned)

            // Verify exact parity with a cold repository reload from disk
            val freshRepo = LibraryRepository.createForDirectory(tmpDir)
            freshRepo.reload()
            assertEquals(repo.items.value, freshRepo.items.value)

            // Verify clearing displayName restores filename stem and clearing category restores inferred category
            repo.setDisplayName(alpha.id, null)
            repo.setCategory(alpha.id, null)
            val resetAlpha = repo.items.value.first { it.id == alpha.id }
            assertEquals("Alpha_TV", resetAlpha.title)
            assertEquals(DeviceCategory.TV, resetAlpha.category)

            // Verify atomic move without live target truncation in writeBytesAtomically / copyFileAtomically
            val repoSrc = File("src/main/java/com/ez/flipperremote/storage/LibraryRepository.kt").readText()
            assertTrue(repoSrc.contains("StandardCopyOption.ATOMIC_MOVE"))
            assertTrue(repoSrc.contains("AtomicMoveNotSupportedException"))
            val copyFn = repoSrc.substring(
                repoSrc.indexOf("private fun copyFileAtomically("),
                repoSrc.indexOf("private fun readZipEntryBounded("),
            )
            val writeFn = repoSrc.substring(
                repoSrc.indexOf("private fun writeBytesAtomically("),
                repoSrc.indexOf("companion object {"),
            )
            assertFalse("copyFileAtomically must not truncate target in place", copyFn.contains("FileOutputStream(target)"))
            assertFalse("writeBytesAtomically must not truncate target in place", writeFn.contains("FileOutputStream(target)"))

            // Verify R7 patchOrReloadItemLocked helper is used by all 5 metadata methods without direct reloadLocked()
            assertTrue("LibraryRepository must define patchOrReloadItemLocked", repoSrc.contains("private fun patchOrReloadItemLocked("))
            for (fnName in listOf("setDisplayName", "togglePin", "setRoom", "setCategory", "setNote")) {
                val fnStart = repoSrc.indexOf("suspend fun $fnName(")
                val fnEnd = repoSrc.indexOf("suspend fun ", fnStart + 1)
                assertTrue("Expected $fnName in LibraryRepository", fnStart >= 0 && fnEnd > fnStart)
                val fnBody = repoSrc.substring(fnStart, fnEnd)
                assertTrue("$fnName must call patchOrReloadItemLocked", fnBody.contains("patchOrReloadItemLocked("))
                assertFalse("$fnName must not directly call reloadLocked()", fnBody.contains("reloadLocked()"))
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // Perf parity: trigram search, mirror digest, raw waveform matcher cache, and AC encoder
    @Test
    fun perfParity_catalogSearchBrandsMatcherAndAcEncode() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val parsed = GZIPInputStream(ByteArrayInputStream(gzFile.readBytes())).use {
            IrdbIndexEngine.parseCatalogIndex(it)
        }
        val entries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + parsed.entries

        // Warm trigram index (triggers on 2nd free-text query) and verify parity on multiple queries
        val queries = listOf("samsung", "samsung tv", "funiki ac", "panasonic", "projector", "mitsubishi", "daikin ac")
        for (q in queries) {
            val res = IrdbIndexEngine.searchCatalog(entries, query = q, dedupMirrors = true)
            assertTrue("Expected hits for '$q'", res.totalMatchedCount > 0)
            assertTrue("Expected display items for '$q'", res.items.isNotEmpty())
        }

        // Verify brand summary sorting is strictly descending by uniqueCount, then ascending by brandLower
        val brands = IrdbIndexEngine.summarizeBrands(entries, dedupMirrors = true)
        assertTrue("Expected >1000 brands", brands.size > 1000)
        for (i in 1 until brands.size) {
            val prev = brands[i - 1]
            val cur = brands[i]
            assertTrue(
                "Brands out of order at $i: $prev vs $cur",
                prev.uniqueCount > cur.uniqueCount ||
                    (prev.uniqueCount == cur.uniqueCount &&
                        IrdbRemoteEntry.asciiLowercase(prev.brand) <= IrdbRemoteEntry.asciiLowercase(cur.brand)),
            )
        }

        // Verify raw matcher repeated calls return identical results using cached parsedRawSignatureArray
        val rawSig = IrSignal.Raw(
            name = "TestRaw",
            frequency = "38000",
            dutyCycle = "0.330000",
            data = StatefulAcEncoder.encode(AcProtocolFamily.COOLIX, AcState(power = true, tempC = 24))
                .patternUs.joinToString(" "),
        )
        val m1 = IrSignalMatcher.match(listOf(rawSig), entries)
        val m2 = IrSignalMatcher.match(listOf(rawSig), entries)
        assertEquals(m1.matches.map { it.entry.uniqueKey to it.score }, m2.matches.map { it.entry.uniqueKey to it.score })
        assertTrue("Expected Coolix AC match", m1.statefulAcMatches.any { it.family == AcProtocolFamily.COOLIX })

        // Verify all 11 AC families + transitions produce valid positive timings
        val states = listOf(
            AcState(power = true, mode = AcMode.COOL, tempC = 24),
            AcState(power = false, mode = AcMode.HEAT, tempC = 20),
        )
        for (family in AcProtocolFamily.entries) {
            for (st in states) {
                val burst = StatefulAcEncoder.encode(family, st)
                assertTrue("${family.name} pattern non-empty", burst.patternUs.isNotEmpty())
                assertTrue("${family.name} timings positive", burst.patternUs.all { it > 0 })
            }
        }
        val coolixSwing = StatefulAcEncoder.encodeTransition(
            AcProtocolFamily.COOLIX,
            AcState(power = true, swing = false),
            AcState(power = true, swing = true),
        )
        assertEquals(200, coolixSwing.patternUs.size)
        val lgLight = StatefulAcEncoder.encodeTransition(
            AcProtocolFamily.LG,
            AcState(power = true, light = true),
            AcState(power = true, light = false),
        )
        assertEquals(60, lgLight.patternUs.size)
    }

    @Test
    fun streamingParserHandlesArbitraryChunkBoundariesAndParseTimeMirrorDigest() {
        // Test 1-byte, 7-byte, and 64KB chunked streaming on synthetic JSON with escapes, UTF-8,
        // precomputed "h" hashes (both before and after "c"), deferred "pa", and late "sources".
        val syntheticJson = """
            {
              "count": 4,
              "entries": [
                {"s": 1, "h": "abcdef0123456789", "c": "Fans", "b": "Qu\u1ea1t Café", "m": "Model \"Pro\"\nLine", "p": "Fans/Quat/Pro.ir", "k": ["Power", "Speed"], "kc": 2, "g": [[0, "45@0,46@1"]]},
                {"s": 0, "p": "TVs/Samsung/BN59.ir", "c": "TVs", "b": "Samsung", "m": "BN59-01259B", "k": ["Power", "Vol+"], "kc": 2, "h": "0011223344556677", "g": [[1, "02@0,07@1"]]},
                {"s": 1, "p": "TVs/Samsung/BN59_dup.ir", "c": "TVs", "b": "Samsung", "m": "BN59-01259B-Dup", "k": ["Power", "Vol+"], "kc": 2, "h": "0011223344556677", "g": [[1, "02@0,07@1"]]},
                {"s": 2, "p": "ACs/Daikin/1000.json", "c": "ACs", "b": "mitsubushi", "m": "MSZ-GL", "k": ["Off"], "kc": 1, "ac": true, "r": ["S:48:45:45:6:17:B24D7B84E01F@0"]}
              ],
              "pa": ["NEC:00000000", "SAMSUNG32:07070000"],
              "sources": [
                {"id": 0, "name": "Mi Remote", "repo": "r0", "rev": "v0"},
                {"id": 1, "name": "Flipper-IRDB", "repo": "r1", "rev": "v1"},
                {"id": 2, "name": "SmartIR", "repo": "r2", "rev": "v2"}
              ]
            }
        """.trimIndent()

        val expected = IrdbIndexEngine.parseCatalogIndex(syntheticJson)
        val rawBytes = syntheticJson.toByteArray(Charsets.UTF_8)
        for (chunkSize in intArrayOf(1, 7, 13, 64)) {
            val chunkedStream = object : FilterInputStream(ByteArrayInputStream(rawBytes)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, minOf(len, chunkSize))
            }
            val actual = IrdbIndexEngine.parseCatalogIndex(chunkedStream)
            assertEquals("chunkSize=$chunkSize sources", expected.sources, actual.sources)
            assertEquals("chunkSize=$chunkSize entries", expected.entries, actual.entries)
            for (i in expected.entries.indices) {
                val eA = expected.entries[i]
                val eB = actual.entries[i]
                assertEquals("chunkSize=$chunkSize entry $i sourceName", eA.sourceName, eB.sourceName)
                assertEquals("chunkSize=$chunkSize entry $i commandGroups", eA.commandGroups, eB.commandGroups)
                assertEquals("chunkSize=$chunkSize entry $i mirrorDigestState", eA.mirrorDigestState, eB.mirrorDigestState)
                assertEquals("chunkSize=$chunkSize entry $i mirrorDigestLo", eA.mirrorDigestLo, eB.mirrorDigestLo)
                assertEquals("chunkSize=$chunkSize entry $i mirrorDigestHi", eA.mirrorDigestHi, eB.mirrorDigestHi)
            }
        }

        // Verify parse-time precomputed mirrorDigestLo/Hi matches IrdbMirrorDigest.ensureMirrorDigest bit-for-bit
        for (parsedEntry in expected.entries) {
            if (!parsedEntry.exactSignalHash.isNullOrEmpty()) {
                assertEquals("Expected parse-time digest computed", 2.toByte(), parsedEntry.mirrorDigestState)
                val freshCopy = parsedEntry.copy() // body fields reset to state=0
                assertEquals(0.toByte(), freshCopy.mirrorDigestState)
                assertTrue(IrdbMirrorDigest.ensureMirrorDigest(freshCopy))
                assertEquals("mirrorDigestLo bit-exact parity", freshCopy.mirrorDigestLo, parsedEntry.mirrorDigestLo)
                assertEquals("mirrorDigestHi bit-exact parity", freshCopy.mirrorDigestHi, parsedEntry.mirrorDigestHi)
            }
        }

        // Also test 7-byte chunked streaming on a slice of the real catalog and 64KB-boundary streaming on full catalog
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val fullBytes = GZIPInputStream(ByteArrayInputStream(gzFile.readBytes())).use { it.readBytes() }
        val fullExpected = IrdbIndexEngine.parseCatalogIndex(ByteArrayInputStream(fullBytes))
        val oddChunkStream = object : FilterInputStream(ByteArrayInputStream(fullBytes)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 4093)) // prime chunk size crosses every 64KB boundary at odd offsets
        }
        val fullOddChunk = IrdbIndexEngine.parseCatalogIndex(oddChunkStream)
        assertEquals(fullExpected.entries.size, fullOddChunk.entries.size)
        for (i in fullExpected.entries.indices) {
            val a = fullExpected.entries[i]
            val b = fullOddChunk.entries[i]
            assertEquals(a.path, b.path)
            assertEquals(a.brand, b.brand)
            assertEquals(a.model, b.model)
            assertEquals(a.buttons, b.buttons)
            assertEquals(a.commandGroups, b.commandGroups)
            assertEquals(a.rawSigTokens, b.rawSigTokens)
        }
    }

    @Test
    fun mirrorGroupIdsDedupMatches128BitDigestExactParityIncludingCrossBrandClones() {
        // Build > 64 entries so CatalogLookupIndex + MirrorGroupTable activate, including cross-brand clones
        val entries = ArrayList<IrdbRemoteEntry>(100)
        // Cross-brand identical remotes (same category, same exactSignalHash, different brands!)
        entries.add(
            IrdbRemoteEntry(
                path = "ACs/Funiki/Clone1.ir",
                category = "ACs",
                brand = "Funiki",
                model = "Clone1-F1",
                buttons = listOf("Power"),
                sourceId = IrdbRemoteEntry.SOURCE_MI_REMOTE,
                exactSignalHash = "deadbeef00001111",
            )
        )
        entries.add(
            IrdbRemoteEntry(
                path = "ACs/Coolix/Clone1.ir",
                category = "ACs",
                brand = "Coolix",
                model = "Clone1-C1",
                buttons = listOf("Power"),
                sourceId = IrdbRemoteEntry.SOURCE_FLIPPER_IRDB,
                exactSignalHash = "deadbeef00001111",
            )
        )
        entries.add(
            IrdbRemoteEntry(
                path = "ACs/Funiki/Clone1_dup.ir",
                category = "ACs",
                brand = "Funiki",
                model = "Clone1-F1-dup",
                buttons = listOf("Power"),
                sourceId = IrdbRemoteEntry.SOURCE_SMART_IR,
                exactSignalHash = "deadbeef00001111",
            )
        )
        entries.add(
            IrdbRemoteEntry(
                path = "ACs/Coolix/Clone1_dup.ir",
                category = "ACs",
                brand = "Coolix",
                model = "Clone1-C1-dup",
                buttons = listOf("Power"),
                sourceId = IrdbRemoteEntry.SOURCE_SMART_IR,
                exactSignalHash = "deadbeef00001111",
            )
        )
        for (i in 0 until 80) {
            val hash = String.format("hash_%04d", i / 2) // pairs of mirrors
            entries.add(
                IrdbRemoteEntry(
                    path = "TVs/Brand${i % 10}/Model_$i.ir",
                    category = if (i % 4 == 0) "ACs" else "TVs",
                    brand = "Brand${i % 10}",
                    model = "Model_$i",
                    buttons = listOf("Power", "Mute"),
                    sourceId = i % 3,
                    exactSignalHash = hash,
                )
            )
        }

        val lookup = CatalogLookupIndex.forEntries(entries)
        assertNotNull(lookup)
        val brands = IrdbIndexEngine.summarizeBrands(entries, dedupMirrors = true)
        val funiki = brands.first { it.brand == "Funiki" }
        val coolix = brands.first { it.brand == "Coolix" }
        assertEquals("Funiki rawCount", 2, funiki.rawCount)
        assertEquals("Funiki uniqueCount", 1, funiki.uniqueCount)
        assertEquals("Coolix rawCount", 2, coolix.rawCount)
        assertEquals("Coolix uniqueCount (must not be suppressed by Funiki clone)", 1, coolix.uniqueCount)

        // Global search dedup collapses all 4 clones into 1 group with mirrorCount=4
        val searchRes = IrdbIndexEngine.searchCatalog(entries, query = "Clone1", dedupMirrors = true)
        assertEquals(1, searchRes.totalMatchedCount)
        assertEquals(4, searchRes.items[0].mirrorCount)

        // Category dedup parity against ground-truth 128-bit digest counting
        val catSummaries = IrdbIndexEngine.summarizeCategories(entries, dedupMirrors = true) { false }
        val expectedByCat = HashMap<String, HashSet<Pair<Long, Long>>>()
        for (e in entries) {
            assertTrue(IrdbMirrorDigest.ensureMirrorDigest(e))
            expectedByCat.getOrPut(e.category) { HashSet() }.add(e.mirrorDigestLo to e.mirrorDigestHi)
        }
        for (cs in catSummaries) {
            assertEquals("Category ${cs.name} unique count", expectedByCat[cs.name]!!.size, cs.remoteCount)
        }
    }

    @Test
    fun rawPrefilterAndFastBits64MatchGroundTruthAndNecSinglePassAlt() {
        val gzFile = File("src/main/assets/irdb-index.json.gz")
        val parsed = GZIPInputStream(ByteArrayInputStream(gzFile.readBytes())).use {
            IrdbIndexEngine.parseCatalogIndex(it)
        }
        val entries = IrdbIndexEngine.buildStatefulAcCatalogEntries() + parsed.entries

        // Verify rawPrefilterMasks never produce false negatives on real raw AC & fan waveforms
        val lookup = CatalogLookupIndex.forEntries(entries)!!
        val masks = lookup.rawPrefilterMasks()
        val testRawSigs = listOf(
            StatefulAcEncoder.encode(AcProtocolFamily.COOLIX, AcState(power = true, tempC = 24)),
            StatefulAcEncoder.encode(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = 22)),
            StatefulAcEncoder.encode(AcProtocolFamily.GREE, AcState(power = true, tempC = 25)),
        ).mapNotNull { IrRawWaveformCodec.computeRawSignature(it.patternUs) }

        for (q in testRawSigs) {
            val qb = CatalogLookupIndex.queryRawBitMask(q.bitCount)
            val qh = CatalogLookupIndex.queryRawHdrMask(q.hdrMark100)
            for (i in entries.indices) {
                val e = entries[i]
                if (!e.hasRawSignatures) continue
                val em = masks[i]
                val prefilterPass = (em and qb) != 0L && (em and qh) != 0L
                if (!prefilterPass) {
                    for (cand in e.parsedRawSignatures) {
                        val score = IrRawWaveformCodec.compareRawSignatures(q, cand)
                        assertEquals("Raw prefilter false negative at entry $i", 0, score)
                    }
                }
            }
        }

        // Verify fast 64-bit packed similarity matches nibble-by-nibble hexBitSimilarity
        val sigA = RawWaveformSignature('S', 48, 45, 45, 6, 17, "B24D7B84E01F")
        val sigB = RawWaveformSignature('S', 48, 44, 46, 6, 16, "B24D7B84E01E")
        assertTrue(sigA.packedNibbles == 12 && sigB.packedNibbles == 12)
        assertEquals(96, IrRawWaveformCodec.compareRawSignatures(sigA, sigB))

        // Verify single-pass NEC alternate command lookup prefers primary cmd and finds alt cmd
        val grp = ParsedCommandGroup("NECEXT:00000000", "45BA@0,46@1", listOf("Power", "Speed"))
        assertTrue(grp.containsCommand("45", "45BA"))
        assertEquals(listOf("Power"), grp.findButtonsIfContainsCommand("45", "45BA"))
        assertEquals(listOf("Speed"), grp.findButtonsIfContainsCommand("46", "46B9"))
        assertNull(grp.findButtonsIfContainsCommand("99", "9966"))

        // Verify mixed parsed + raw match and pivot run cleanly
        val mixedSignals = listOf<IrSignal>(
            IrSignal.Parsed("Power", "NEC", "00 00 00 00", "45 00 00 00"),
            IrSignal.Raw(
                name = "Cool24",
                frequency = "38000",
                dutyCycle = "0.330000",
                data = StatefulAcEncoder.encode(AcProtocolFamily.COOLIX, AcState(power = true, tempC = 24))
                    .patternUs.joinToString(" "),
            ),
        )
        val mixedReport = IrSignalMatcher.match(mixedSignals, entries)
        assertTrue(mixedReport.matches.isNotEmpty())
        val pivotReport = IrSignalMatcher.matchByButtonSignals(
            queries = listOf(ButtonSignalQuery(mixedSignals[0], "Power")),
            entries = entries,
            categoryFilter = "Fans",
        )
        assertTrue(pivotReport.matches.isNotEmpty())
    }

    // Cold IR transmit must await initial async transport probe instead of using placeholder status
    @Test
    fun coldTransmitAwaitsDelayedExternalBackendReadiness() = runBlocking {
        class DelayedExternalBackend : IrOutputBackend {
            val readyGate = CompletableDeferred<Unit>()
            @Volatile
            private var loaded = false
            var transmitCount = 0

            fun finishProbe() {
                loaded = true
                readyGate.complete(Unit)
            }

            override val isExternalAvailable: Boolean get() = loaded
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = loaded
            override suspend fun awaitReady() {
                readyGate.await()
            }

            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                transmitCount++
                return Result.success(Unit)
            }
        }

        val testSignal = IrSignal.Parsed("Power", "NEC", "00 00 00 00", "45 00 00 00")
        val testBurst = IrBurst(frequencyHz = 38_000, patternUs = intArrayOf(9000, 4500, 560, 560))

        // Case A: Phone without built-in IR + delayed external probe — transmitOnce & transmitBurstDirect must succeed
        val backendNoBuiltIn = DelayedExternalBackend()
        val txNoBuiltIn = PhoneIrTransmitter.createForTesting(
            externalBackend = backendNoBuiltIn,
            builtInAvailable = false,
        )
        assertFalse(txNoBuiltIn.hasIrEmitter)
        val onceDeferred = async(Dispatchers.Default) { txNoBuiltIn.transmitOnce(testSignal, haptic = false) }
        delay(25)
        assertFalse("transmitOnce must suspend awaiting initial probe", onceDeferred.isCompleted)
        backendNoBuiltIn.finishProbe()
        assertTrue(withTimeout(2_000) { onceDeferred.await() }.isSuccess)
        assertEquals(1, backendNoBuiltIn.transmitCount)

        val backendDirect = DelayedExternalBackend()
        val txDirect = PhoneIrTransmitter.createForTesting(
            externalBackend = backendDirect,
            builtInAvailable = false,
        )
        val directDeferred = async(Dispatchers.Default) { txDirect.transmitBurstDirect(testBurst, haptic = false) }
        delay(25)
        assertFalse("transmitBurstDirect must suspend awaiting initial probe", directDeferred.isCompleted)
        backendDirect.finishProbe()
        assertTrue(withTimeout(2_000) { directDeferred.await() }.isSuccess)
        assertEquals(1, backendDirect.transmitCount)

        // Case B: Phone WITH built-in IR + delayed external mode selected — must route to external, not built-in
        val backendWithBuiltIn = DelayedExternalBackend()
        val txWithBuiltIn = PhoneIrTransmitter.createForTesting(
            externalBackend = backendWithBuiltIn,
            builtInAvailable = true,
        )
        val routedDeferred = async(Dispatchers.Default) { txWithBuiltIn.transmitOnce(testSignal, haptic = false) }
        delay(25)
        assertFalse("transmitOnce with built-in IR must wait for external mode selection", routedDeferred.isCompleted)
        backendWithBuiltIn.finishProbe()
        assertTrue(withTimeout(2_000) { routedDeferred.await() }.isSuccess)
        assertEquals(1, backendWithBuiltIn.transmitCount)

        // UI status contract: unloaded status avoids false "No IR output" flash; loaded empty status reports false
        val unloaded = IrTransportStatus(isLoaded = false)
        assertTrue(unloaded.hasAnyReady)
        assertEquals("Checking", unloaded.activeSummary)
        val loadedNone = IrTransportStatus()
        assertTrue(loadedNone.isLoaded)
        assertFalse(loadedNone.hasAnyReady)
    }

    // Parser edge case: skipStringBody with backslash as exact last byte of 64 KB buffer
    @Test
    fun parser_skipStringBodyHandlesEscapedBackslashAt64KbBoundary() {
        val prefix = "{\"schema\":1,\"unknownNote\":\""
        // Place '\\' at exact byte offset 65_535 (last byte of STREAM_BUF_SIZE = 65_536), followed by '"' at 65_536
        val padLen = 65_535 - prefix.length
        assertTrue(padLen > 0)
        val json = buildString(padLen + 256) {
            append(prefix)
            repeat(padLen) { append('a') }
            append("\\\"tail\",\"entries\":[{\"s\":1,\"p\":\"TVs/Samsung/BN59.ir\",\"c\":\"TVs\",\"b\":\"Samsung\",\"m\":\"BN59\",\"k\":[\"Power\"],\"kc\":1}]}")
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        assertEquals('\\'.code.toByte(), bytes[65_535])
        assertEquals('"'.code.toByte(), bytes[65_536])

        val parsed = IrdbIndexEngine.parseCatalogIndex(ByteArrayInputStream(bytes))
        assertEquals(1, parsed.entries.size)
        assertEquals("Samsung", parsed.entries[0].brand)
        assertEquals("BN59", parsed.entries[0].model)
        assertEquals(listOf("Power"), parsed.entries[0].buttons)
    }

    private fun fakeImageBitmap(w: Int, h: Int): ImageBitmap = object : ImageBitmap {
        override val width: Int = w
        override val height: Int = h
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }
}
