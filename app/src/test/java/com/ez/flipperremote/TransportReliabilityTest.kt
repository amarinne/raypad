package com.ez.flipperremote

import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrEncodeResult
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.BroadLinkProtocol
import com.ez.flipperremote.ir.external.FlipperBleIrTransmitter
import com.ez.flipperremote.ir.external.FlipperBleRpcCodec
import com.ez.flipperremote.ir.external.FlipperUsbIrTransmitter
import com.ez.flipperremote.ir.external.WifiHubConfig
import com.ez.flipperremote.ir.external.WifiHubType
import com.ez.flipperremote.ir.external.WifiIrHubTransmitter
import com.ez.flipperremote.nfc.RootNfcUidController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TransportReliabilityTest {
    private val burst = IrBurst(38_000, intArrayOf(9_000, 4_500, 560, 40_000))

    private fun body(packet: ByteArray): List<Int> = packet.drop(4).map { it.toInt() and 0xFF }

    /** Hub pulses alternate mark/space, so anything after the last space would be sent as an extra IR mark. */
    @Test
    fun broadLinkPacketEndsInSilenceNotAnExtraPulse() {
        val evenPattern = BroadLinkProtocol.encodeIrData(intArrayOf(560, 560, 560, 5_000))
        assertEquals(listOf(18, 18, 18, 164), body(evenPattern))
        assertEquals(4, evenPattern[2].toInt())

        // A pattern that ends on a mark gets the 102 ms gap hubs record, a two-byte value with a leading 0.
        val oddPattern = BroadLinkProtocol.encodeIrData(intArrayOf(560, 560, 560))
        assertEquals(listOf(18, 18, 18, 0x00, 0x0D, 0x05), body(oddPattern))
        assertEquals(6, oddPattern[2].toInt())
    }

    private fun cancelLatencyMs(config: WifiHubConfig): Long = runBlocking {
        val hub = WifiIrHubTransmitter()
        val job = launch(Dispatchers.Default) { hub.transmit(config, burst) }
        delay(300L)
        assertTrue("The hub never answers, so the send must still be waiting", job.isActive)
        val start = System.nanoTime()
        job.cancelAndJoin()
        (System.nanoTime() - start) / 1_000_000L
    }

    @Test
    fun cancelledHttpHubSendStopsWaitingForTheReply() {
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { silent ->
            for (type in listOf(WifiHubType.TASMOTA, WifiHubType.ESPHOME)) {
                val ms = cancelLatencyMs(WifiHubConfig(type = type, host = "127.0.0.1:${silent.localPort}"))
                assertTrue("$type cancel took $ms ms", ms < 1_000L)
            }
        }
    }

    @Test
    fun cancelledUdpHubSendStopsWaitingForTheReply() {
        val ms = cancelLatencyMs(
            WifiHubConfig(type = WifiHubType.BROADLINK, host = "127.0.0.1", macHex = "AA:BB:CC:DD:EE:FF"),
        )
        assertTrue("BroadLink cancel took $ms ms", ms < 1_000L)
    }

    /** A Flipper that drops the link itself marks it closed first; Android allows only about 30 open GATT clients. */
    @Test
    fun bluetoothLinkIsReleasedOnceEvenWhenTheFlipperDroppedIt() {
        for (droppedByFlipper in listOf(true, false)) {
            val closed = AtomicBoolean(droppedByFlipper)
            val released = AtomicBoolean(false)
            var failures = 0
            var releases = 0
            repeat(2) {
                FlipperBleIrTransmitter.closeLink(closed, released, { failures++ }, { releases++ })
            }
            assertEquals("droppedByFlipper=$droppedByFlipper", 1, releases)
            assertEquals("The disconnect callback already failed the waiting command", if (droppedByFlipper) 0 else 1, failures)
        }
    }

    @Test
    fun idleUsbPortIsFlushedWithOneRead() {
        var reads = 0
        FlipperUsbIrTransmitter.flushStaleInput { reads++; 0 }
        assertEquals(1, reads)

        val pending = ArrayDeque(listOf(64, 12, 0, 99))
        FlipperUsbIrTransmitter.flushStaleInput { pending.removeFirst() }
        assertEquals("Stops at the first empty read", listOf(99), pending.toList())

        reads = 0
        FlipperUsbIrTransmitter.flushStaleInput { reads++; 64 }
        assertEquals("A port that never goes quiet must not block the send", 4, reads)
    }

    private fun parsed(protocol: String) = IrSignal.Parsed("Vol_up", protocol, "07 00 00 00", "07 00 00 00")

    private fun repeatSignalFor(signal: IrSignal): IrSignal? =
        PhoneIrTransmitter.fullCodeRepeatSignal(signal, (IrProtocolEncoder.encode(signal) as IrEncodeResult.Success).burst)

    /**
     * Flipper Bluetooth keeps the last code loaded. A repeat that only carries raw timings looks like a new code, so
     * the first repeat of a held key restarted the Infrared app and uploaded another file.
     */
    @Test
    fun heldKeyRepeatsTheLoadedFlipperCodeWhenTheProtocolResendsIt() {
        for (protocol in listOf("Samsung32", "Kaseikyo", "RCA")) {
            val signal = parsed(protocol)
            val burst = (IrProtocolEncoder.encode(signal) as IrEncodeResult.Success).burst
            assertEquals(
                protocol,
                FlipperBleRpcCodec.formatIrFilePayload(burst, signal),
                FlipperBleRpcCodec.formatIrFilePayload(burst, repeatSignalFor(signal)),
            )
        }
        val raw = IrSignal.Raw("Vol_up", "38000", "0.500000", "9000 4500 560 560 560 560")
        assertEquals("The recorded duty cycle must survive a hold", raw, repeatSignalFor(raw))
        // These send another frame while held, or a toggle bit that Flipper would flip on every parsed send.
        for (protocol in listOf("NEC", "NECext", "NEC42", "SIRC", "Pioneer", "RC5", "RC5X", "RC6")) {
            assertNull(protocol, repeatSignalFor(parsed(protocol)))
        }
    }

    @Test
    fun heldKeyPassesTheFullCodeToTheTransport() = runBlocking {
        val repeated = CompletableDeferred<IrSignal?>()
        val backend = object : IrOutputBackend {
            override val isExternalAvailable = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean) = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> = Result.success(Unit)
            override suspend fun transmitRepeat(burst: IrBurst, fullCodeSignal: IrSignal?): Result<Unit> {
                repeated.complete(fullCodeSignal)
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(externalBackend = backend)
        val signal = parsed("Samsung32")
        val hold = tx.startContinuous(this, signal)
        assertEquals(signal, withTimeout(5_000L) { repeated.await() })
        tx.stopContinuous(hold)
        hold.join()
    }

    @Test
    fun cancelledRootScriptStopsPromptlyInsteadOfWaitingForTimeout() = runBlocking {
        val dir = Files.createTempDirectory("root-cancel-test-").toFile()
        try {
            val abandonedCount = AtomicInteger(0)
            val job = launch(Dispatchers.Default) {
                RootNfcUidController.executeSuScript(
                    scriptDir = dir,
                    scriptPrefix = "cancel_test_",
                    // Ignore TERM to also exercise the SIGKILL + waiting-thread interrupt path.
                    scriptBody = "trap '' TERM\nsleep 5",
                    timeoutSec = 5L,
                    failurePrefix = "Test failed",
                    timeoutMessage = "Test timed out",
                    onAbandoned = { abandonedCount.incrementAndGet() },
                    processFactory = { cmd ->
                        ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
                    },
                )
            }
            delay(250L)
            assertTrue("Script should still be sleeping before cancel", job.isActive)
            val start = System.nanoTime()
            job.cancelAndJoin()
            val ms = (System.nanoTime() - start) / 1_000_000L
            assertTrue("Root script cancel took $ms ms", ms < 1_500L)
            assertEquals("onAbandoned should fire once on cancel", 1, abandonedCount.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun abandonedRootStageSelfCleansViaTrapAndMarkerWithoutAppRace() = runBlocking {
        val tmp = Files.createTempDirectory("root-stage-cancel-").toFile()
        try {
            // Case 1: script catches SIGTERM on cancel and its EXIT trap removes stageDir itself.
            val stageTerm = File(tmp, "stage_term").apply { mkdirs() }
            val readyTerm = File(stageTerm, "ready")
            val scriptTerm = buildString {
                appendLine("set -e")
                RootNfcUidController.appendStageCancelGuard(this, stageTerm.absolutePath)
                appendLine("""mkdir -p "${'$'}DST/sub"""")
                appendLine("""echo payload > "${'$'}DST/sub/data.bin"""")
                appendLine("""echo ready > "${readyTerm.absolutePath}"""")
                appendLine("i=0")
                appendLine("""while [ "${'$'}i" -lt 50 ]; do""")
                appendLine("""  if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                appendLine("  sleep 0.05")
                appendLine("""  i=${'$'}((i + 1))""")
                appendLine("done")
            }
            val abandoned = AtomicBoolean(false)
            val job = launch(Dispatchers.Default) {
                RootNfcUidController.executeSuScript(
                    scriptDir = tmp,
                    scriptPrefix = "stage_term_",
                    scriptBody = scriptTerm,
                    timeoutSec = 10L,
                    failurePrefix = "Stage failed",
                    timeoutMessage = "Stage timed out",
                    onAbandoned = {
                        abandoned.set(true)
                        File(stageTerm, RootNfcUidController.STAGE_CANCEL_MARKER).writeText("cancelled\n")
                    },
                    processFactory = { cmd ->
                        ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
                    },
                )
            }
            val waitDeadline = System.nanoTime() + 3_000_000_000L
            while (!readyTerm.isFile && System.nanoTime() < waitDeadline) delay(25L)
            assertTrue("Script never reached ready state", readyTerm.isFile)
            job.cancelAndJoin()
            assertTrue(abandoned.get())
            val cleanDeadline = System.nanoTime() + 2_000_000_000L
            while (stageTerm.exists() && System.nanoTime() < cleanDeadline) delay(25L)
            assertFalse("Root script trap should have removed cancelled stage dir", stageTerm.exists())

            // Case 2: detached shell survives after su client exit, sees .cancelled, and deletes stageDir.
            val stageDetached = File(tmp, "stage_detached").apply { mkdirs() }
            val scriptFile = File(tmp, "detached.sh").apply {
                writeText(
                    buildString {
                        appendLine("set -e")
                        RootNfcUidController.appendStageCancelGuard(this, stageDetached.absolutePath)
                        appendLine("""mkdir -p "${'$'}DST/db"""")
                        appendLine("""echo partial > "${'$'}DST/db/flipper.db"""")
                        appendLine("sleep 0.25")
                        appendLine("""if [ -f "${'$'}CANCEL" ]; then exit 130; fi""")
                    },
                )
            }
            val detached = ProcessBuilder("/bin/sh", scriptFile.absolutePath).redirectErrorStream(true).start()
            delay(50L)
            File(stageDetached, RootNfcUidController.STAGE_CANCEL_MARKER).writeText("cancelled\n")
            assertEquals(130, detached.waitFor())
            assertFalse("Surviving shell must clean up its own stage dir on .cancelled", stageDetached.exists())

            // Case 3: pre-cancelled before script enters guard still runs EXIT trap and removes stageDir immediately.
            val stagePreCancelled = File(tmp, "stage_precancel").apply { mkdirs() }
            File(stagePreCancelled, RootNfcUidController.STAGE_CANCEL_MARKER).writeText("cancelled\n")
            val preCancelScript = File(tmp, "precancel.sh").apply {
                writeText(
                    buildString {
                        appendLine("set -e")
                        RootNfcUidController.appendStageCancelGuard(this, stagePreCancelled.absolutePath)
                    },
                )
            }
            val preCancelled = ProcessBuilder("/bin/sh", preCancelScript.absolutePath).redirectErrorStream(true).start()
            assertEquals(130, preCancelled.waitFor())
            assertFalse("Pre-cancelled script must remove stage dir immediately via EXIT trap", stagePreCancelled.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun cleanupStaleStageDirsRemovesOnlyExpiredStageFolders() {
        val cache = Files.createTempDirectory("stale-stage-").toFile()
        try {
            val now = 1_000_000L
            val staleCancelled = File(cache, "mi_remote_import_old").apply { mkdirs() }
            File(staleCancelled, RootNfcUidController.STAGE_CANCEL_MARKER).apply {
                writeText("cancelled\n")
                setLastModified(now - RootNfcUidController.STALE_STAGE_MAX_AGE_MS - 1_000L)
            }
            staleCancelled.setLastModified(now - RootNfcUidController.STALE_STAGE_MAX_AGE_MS - 1_000L)

            val freshCancelled = File(cache, "mi_remote_import_fresh").apply { mkdirs() }
            File(freshCancelled, RootNfcUidController.STAGE_CANCEL_MARKER).apply {
                writeText("cancelled\n")
                setLastModified(now - 5_000L)
            }
            freshCancelled.setLastModified(now - 5_000L)

            val unrelated = File(cache, "other_old").apply {
                mkdirs()
                setLastModified(now - RootNfcUidController.STALE_STAGE_MAX_AGE_MS - 5_000L)
            }

            RootNfcUidController.cleanupStaleStageDirs(cache, "mi_remote_import_", nowMs = now)
            assertFalse("Stale cancelled stage dir should be removed", staleCancelled.exists())
            assertTrue("Fresh cancelled stage dir may still have a live root shell", freshCancelled.exists())
            assertTrue("Unrelated cache directory must not be touched", unrelated.exists())
        } finally {
            cache.deleteRecursively()
        }
    }
}
