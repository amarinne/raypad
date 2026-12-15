package com.ez.flipperremote

import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ui.AcTransmitSerializer
import com.ez.flipperremote.ui.acHapticCue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class IrSpamQueueHapticsTest {
    private fun nec(name: String, cmdByte: Int): IrSignal.Parsed = IrSignal.Parsed(
        name = name,
        protocol = "NEC",
        address = "04 00 00 00",
        command = String.format("%02X 00 00 00", cmdByte and 0xFF),
    )

    @Test
    fun startContinuousSpamKeepsOnlyLatestPendingAndNeverVibratesAfterRelease() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val transmitted = CopyOnWriteArrayList<String>()
        val haptics = CopyOnWriteArrayList<Pair<HapticCue, Boolean>>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                val label = signal?.name ?: "repeat"
                if (label == "Tap1") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                transmitted.add(label)
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(
            externalBackend = backend,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue to requested) },
        )

        val jobs = mutableListOf<kotlinx.coroutines.Job>()
        val firstJob = tx.startContinuous(this, nec("Tap1", 1))
        jobs.add(firstJob)
        firstStarted.await()
        tx.stopContinuous(firstJob)

        // Spam 9 more taps while Tap1 is still in flight.
        for (i in 2..10) {
            val j = tx.startContinuous(this, nec("Tap$i", i))
            jobs.add(j)
            tx.stopContinuous(j)
        }

        // All haptics must have already fired immediately on press, none after release.
        assertEquals(10, haptics.size)
        val hapticsAtRelease = haptics.size

        releaseFirst.complete(Unit)
        jobs.forEach { it.join() }

        assertEquals(listOf("Tap1", "Tap10"), transmitted.toList())
        assertEquals(2L, tx.txPulseCount.value)
        assertEquals("No post-release vibrations should fire as queued bursts drain", hapticsAtRelease, haptics.size)
    }

    @Test
    fun startContinuousQuickDoubleTapDeliversBothDistinctKeys() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val transmitted = CopyOnWriteArrayList<String>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                if (signal?.name == "Down") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                transmitted.add(signal?.name ?: "repeat")
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(externalBackend = backend)

        val downJob = tx.startContinuous(this, nec("Down", 1))
        firstStarted.await()
        tx.stopContinuous(downJob)

        val okJob = tx.startContinuous(this, nec("OK", 2))
        tx.stopContinuous(okJob)

        releaseFirst.complete(Unit)
        downJob.join()
        okJob.join()

        assertEquals(listOf("Down", "OK"), transmitted.toList())
        assertEquals(2L, tx.txPulseCount.value)
    }

    @Test
    fun startContinuousHoldRepeatsWithTickHapticAndStopsImmediatelyOnRelease() = runBlocking {
        val repeatFired = CompletableDeferred<Unit>()
        val transmitted = CopyOnWriteArrayList<String>()
        val haptics = CopyOnWriteArrayList<HapticCue>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                val label = signal?.name ?: "repeat"
                transmitted.add(label)
                if (label == "repeat") {
                    repeatFired.complete(Unit)
                }
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(
            externalBackend = backend,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue) },
        )

        // Short raw burst so repeatPeriodMs is clamped to 40ms for a fast deterministic test.
        val shortRaw = IrSignal.Raw("Vol_up", "38000", "0.33", "500 500 500 500")
        val holdJob = tx.startContinuous(this, shortRaw)
        repeatFired.await()
        tx.stopContinuous(holdJob)
        val hapticsAfterRelease = haptics.size
        holdJob.join()
        delay(80L)

        assertTrue("Expected initial burst plus at least one repeat", transmitted.size >= 2)
        assertEquals("Vol_up", transmitted.first())
        assertEquals("repeat", transmitted[1])
        assertEquals(HapticCue.KEY_TAP, haptics.first())
        assertEquals(HapticCue.TICK, haptics[1])
        assertEquals("No repeat vibration after release", hapticsAfterRelease, haptics.size)
    }

    @Test
    fun startContinuousWithoutEmitterDoesNotVibrateAndReportsFailure() = runBlocking {
        val haptics = CopyOnWriteArrayList<HapticCue>()
        val failure = CompletableDeferred<String>()
        val tx = PhoneIrTransmitter.createForTesting(
            externalBackend = null,
            builtInAvailable = false,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue) },
        )

        val job = tx.startContinuous(
            scope = this,
            signal = nec("Power", 8),
            onFailure = { failure.complete(it.message.orEmpty()) },
        )
        job.join()

        assertTrue("Must not vibrate when no IR emitter is available", haptics.isEmpty())
        assertTrue(failure.await().contains("No IR output"))
    }

    @Test
    fun transmitOnceSpamDropsSupersededWaitersWithoutErrorsOrPostPressHaptics() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val transmitted = CopyOnWriteArrayList<String>()
        val haptics = CopyOnWriteArrayList<HapticCue>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                val label = signal?.name ?: "unknown"
                if (label == "Key1") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                transmitted.add(label)
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(
            externalBackend = backend,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue) },
        )

        val first = async { tx.transmitOnce(nec("Key1", 1)) }
        firstStarted.await()

        val spammed = (2..10).map { i ->
            async { tx.transmitOnce(nec("Key$i", i)) }
        }
        // Let all spammed coroutines register & supersede each other while Key1 is still blocked.
        delay(30L)
        val hapticsBeforeRelease = haptics.size
        assertEquals(10, hapticsBeforeRelease)

        releaseFirst.complete(Unit)
        val results = (listOf(first) + spammed).awaitAll()

        assertTrue("Superseded single taps must not report errors", results.all { it.isSuccess })
        assertEquals(listOf("Key1", "Key10"), transmitted.toList())
        assertEquals(2L, tx.txPulseCount.value)
        assertEquals(hapticsBeforeRelease, haptics.size)
    }

    @Test
    fun transmitBurstDirectRejectsInvalidBurstOrMissingEmitterWithoutHaptics() = runBlocking {
        val haptics = CopyOnWriteArrayList<HapticCue>()
        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> = Result.success(Unit)
        }
        val tx = PhoneIrTransmitter.createForTesting(
            externalBackend = backend,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue) },
        )

        val invalidRes = tx.transmitBurstDirect(IrBurst(frequencyHz = 0, patternUs = intArrayOf(500, 500)))
        assertTrue(invalidRes.isFailure)
        assertTrue(haptics.isEmpty())

        val noEmitterTx = PhoneIrTransmitter.createForTesting(
            externalBackend = null,
            builtInAvailable = false,
            onHaptic = { cue, requested -> if (requested) haptics.add(cue) },
        )
        val missingRes = noEmitterTx.transmitBurstDirect(IrBurst(frequencyHz = 38_000, patternUs = intArrayOf(500, 500)))
        assertTrue(missingRes.isFailure)
        assertTrue(haptics.isEmpty())
    }

    @Test
    fun acTransmitSerializerCoalescesRapidTempSpamAndPreservesToggleOnlyCommands() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val sentPatterns = CopyOnWriteArrayList<IntArray>()
        val persistedStates = CopyOnWriteArrayList<AcState>()
        val done = CompletableDeferred<Unit>()
        val txCount = AtomicInteger(0)

        val serializer = AcTransmitSerializer(
            scope = this,
            transmit = { burst, _ ->
                sentPatterns.add(burst.patternUs)
                if (txCount.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    allowFirstFinish.await()
                }
                Result.success(Unit)
            },
            persist = { _, state ->
                persistedStates.add(state)
                // Expect: 25 (in-flight), 26 (before toggle), 26+swing (toggle), 28 (coalesced 27->28).
                if (persistedStates.size == 4) done.complete(Unit)
            },
            onSuccess = { _, _, _, _ -> },
            onFailure = {},
        )
        try {
            val s24 = AcState(power = true, tempC = 24, swing = false)
            val s25 = AcState(power = true, tempC = 25, swing = false)
            val s26 = AcState(power = true, tempC = 26, swing = false)
            val s26Swing = AcState(power = true, tempC = 26, swing = true)
            val s27Swing = AcState(power = true, tempC = 27, swing = true)
            val s28Swing = AcState(power = true, tempC = 28, swing = true)

            serializer.enqueue("coolix", AcProtocolFamily.COOLIX, s24, s25)
            firstStarted.await()

            // Enqueue 26, then a Coolix toggle-only swing command, then spam 27 -> 28.
            serializer.enqueue("coolix", AcProtocolFamily.COOLIX, s25, s26)
            serializer.enqueue("coolix", AcProtocolFamily.COOLIX, s26, s26Swing)
            serializer.enqueue("coolix", AcProtocolFamily.COOLIX, s26Swing, s27Swing)
            serializer.enqueue("coolix", AcProtocolFamily.COOLIX, s27Swing, s28Swing)
            allowFirstFinish.complete(Unit)

            done.await()
            assertEquals(listOf(s25, s26, s26Swing, s28Swing), persistedStates.toList())
            val expectedSwingToggle = StatefulAcEncoder.encodeTransition(AcProtocolFamily.COOLIX, s26, s26Swing).patternUs
            assertTrue(
                "Coolix swing toggle frame must be preserved intact",
                sentPatterns[2].contentEquals(expectedSwingToggle),
            )
        } finally {
            serializer.close()
        }
    }

    @Test
    fun acHapticCueMapsPowerTempAndModeKeys() {
        val base = AcState(power = true, tempC = 24)
        assertEquals(HapticCue.PRIMARY_KEY, acHapticCue(null, base))
        assertEquals(HapticCue.PRIMARY_KEY, acHapticCue(base, base.copy(power = false)))
        assertEquals(HapticCue.TICK, acHapticCue(base, base.copy(tempC = 25)))
        assertEquals(HapticCue.TICK, acHapticCue(base, base.copy(tempHalf = true)))
        assertEquals(HapticCue.KEY_TAP, acHapticCue(base, base.copy(swing = true)))
    }

    @Test
    fun acTransmitSerializerHasInFlightClearsAfterCoalescingAndInvalidation() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val allDone = CompletableDeferred<Unit>()
        val persisted = CopyOnWriteArrayList<AcState>()
        val txCount = AtomicInteger(0)

        val serializer = AcTransmitSerializer(
            scope = this,
            transmit = { _, _ ->
                if (txCount.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    allowFirstFinish.await()
                }
                Result.success(Unit)
            },
            persist = { _, state -> persisted.add(state) },
            onSuccess = { _, state, _, _ ->
                if (state.tempC == 28) allDone.complete(Unit)
            },
            onFailure = {},
        )
        try {
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, null, AcState(tempC = 24))
            firstStarted.await()
            assertTrue(serializer.hasInFlight("ac1"))

            // Coalesce 25 -> 26 -> 27 -> 28 into one queued entry.
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, AcState(tempC = 24), AcState(tempC = 25))
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, AcState(tempC = 25), AcState(tempC = 26))
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, AcState(tempC = 26), AcState(tempC = 27))
            serializer.enqueue("ac1", AcProtocolFamily.DAIKIN, AcState(tempC = 27), AcState(tempC = 28))
            assertTrue(serializer.hasInFlight("ac1"))

            allowFirstFinish.complete(Unit)
            allDone.await()
            // Wait briefly for finally block to clear activeRemoteId.
            val deadline = System.currentTimeMillis() + 1_000L
            while (serializer.hasInFlight("ac1") && System.currentTimeMillis() < deadline) {
                delay(5L)
            }
            assertFalse("hasInFlight must clear without leaking count after coalescing", serializer.hasInFlight("ac1"))
            assertEquals(listOf(24, 28), persisted.map { it.tempC })
        } finally {
            serializer.close()
        }
    }
}
