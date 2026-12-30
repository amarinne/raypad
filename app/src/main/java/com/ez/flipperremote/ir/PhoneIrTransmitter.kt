package com.ez.flipperremote.ir

import android.content.Context
import android.hardware.ConsumerIrManager
import com.ez.flipperremote.HapticCue
import com.ez.flipperremote.HapticFeedbackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class PhoneIrTransmitter private constructor(
    private val irManagerProvider: () -> ConsumerIrManager?,
    private val builtInIrProvider: () -> Boolean,
    private val externalBackend: IrOutputBackend?,
    private val performHaptic: (HapticCue, Boolean) -> Unit,
) {
    constructor(
        context: Context,
        externalBackend: IrOutputBackend? = null,
        haptics: HapticFeedbackController = HapticFeedbackController(context),
    ) : this(
        irManagerProvider = {
            context.applicationContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        },
        builtInIrProvider = {
            val mgr = context.applicationContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
            runCatching { mgr?.hasIrEmitter() == true }.getOrDefault(false)
        },
        externalBackend = externalBackend,
        performHaptic = { cue, requested -> haptics.perform(cue, requested = requested) },
    )

    private val irManager: ConsumerIrManager? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        irManagerProvider()
    }

    val hasBuiltInIr: Boolean by lazy {
        builtInIrProvider()
    }

    val hasIrEmitter: Boolean
        get() = hasBuiltInIr || (externalBackend?.isExternalAvailable == true)

    private val carrierRanges: Array<ConsumerIrManager.CarrierFrequencyRange>? by lazy {
        if (hasBuiltInIr) runCatching { irManager?.carrierFrequencies }.getOrNull() else null
    }

    private val transmitMutex = Mutex()
    private val toggleState = AtomicBoolean(false)
    private val _txPulseCount = MutableStateFlow(0L)
    val txPulseCount: StateFlow<Long> = _txPulseCount.asStateFlow()

    private data class ActiveContinuous(val generation: Long, val job: Job, val holdJob: Job)
    private data class PendingLockWait(val pressGen: Long, val waitJob: Job)

    private val activePressGen = AtomicLong(0L)
    private val pendingLockWait = AtomicReference<PendingLockWait?>(null)
    private val continuousGeneration = AtomicLong(0L)
    private val continuousJob = AtomicReference<ActiveContinuous?>(null)

    private fun recordTransmittedBurst() {
        _txPulseCount.update { it + 1L }
    }

    suspend fun transmitOnce(signal: IrSignal, haptic: Boolean = true): Result<Unit> {
        val toggle = nextToggle(toggleState)
        val burst = when (val res = IrProtocolEncoder.encode(signal, toggle = toggle)) {
            is IrEncodeResult.Success -> res.burst
            is IrEncodeResult.UnsupportedProtocol ->
                return Result.failure(IllegalArgumentException("Unsupported IR protocol: ${res.protocol}"))
            is IrEncodeResult.InvalidSignal ->
                return Result.failure(IllegalArgumentException(res.reason))
        }
        externalBackend?.awaitReady()
        if (!hasIrEmitter) {
            return Result.failure(IllegalStateException("No IR output available"))
        }
        val pressGen = activePressGen.incrementAndGet()
        cancelPendingLockWaitBefore(pressGen)
        stopContinuous()
        performHaptic(HapticCue.forSignal(signal), haptic)
        return transmitLatestInteractive(pressGen, burst, signal).map { outcome ->
            if (outcome.transmitted) {
                recordTransmittedBurst()
            }
        }
    }

    suspend fun transmitBurstDirect(
        burst: IrBurst,
        haptic: Boolean = true,
        cue: HapticCue = HapticCue.KEY_TAP,
    ): Result<Unit> {
        if (!isValidBurst(burst)) {
            return Result.failure(IllegalArgumentException("Invalid IR burst parameters"))
        }
        externalBackend?.awaitReady()
        if (!hasIrEmitter) {
            return Result.failure(IllegalStateException("No IR output available"))
        }
        performHaptic(cue, haptic)
        return transmitSerialized(burst, null)
            .onSuccess { recordTransmittedBurst() }
    }

    fun startContinuous(
        scope: CoroutineScope,
        signal: IrSignal,
        onFailure: ((Throwable) -> Unit)? = null,
    ): Job {
        val toggle = nextToggle(toggleState)
        val burst = when (val encoded = IrProtocolEncoder.encode(signal, toggle)) {
            is IrEncodeResult.Success -> encoded.burst
            is IrEncodeResult.UnsupportedProtocol -> {
                onFailure?.invoke(IllegalArgumentException("Unsupported IR protocol: ${encoded.protocol}"))
                return Job().apply { complete() }
            }
            is IrEncodeResult.InvalidSignal -> {
                onFailure?.invoke(IllegalArgumentException(encoded.reason))
                return Job().apply { complete() }
            }
        }
        val pressGen = activePressGen.incrementAndGet()
        cancelPendingLockWaitBefore(pressGen)
        val gen = continuousGeneration.incrementAndGet()
        val holdJob = Job(scope.coroutineContext[Job])
        if (hasIrEmitter) {
            performHaptic(HapticCue.forSignal(signal), true)
        }
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val periodMs = burst.repeatPeriodMs.coerceAtLeast(40L)
                val firstResult = transmitLatestInteractive(pressGen, burst, signal)
                if (firstResult.isFailure) {
                    firstResult.exceptionOrNull()?.let { onFailure?.invoke(it) }
                    return@launch
                }
                val firstOutcome = firstResult.getOrThrow()
                if (firstOutcome.transmitted) {
                    recordTransmittedBurst()
                } else {
                    return@launch
                }
                if (!isActive || !holdJob.isActive || continuousGeneration.get() != gen) return@launch

                var elapsedMs = firstOutcome.elapsedMs
                val repeatPattern = burst.repeatPatternUs ?: burst.patternUs
                val fullCodeSignal = fullCodeRepeatSignal(signal, burst)
                val repeatBurst = IrBurst(
                    frequencyHz = burst.frequencyHz,
                    patternUs = repeatPattern,
                    repeatPeriodMs = burst.repeatPeriodMs,
                )
                while (isActive && holdJob.isActive && continuousGeneration.get() == gen) {
                    val remainingMs = computeRepeatRemainingDelayMs(periodMs, elapsedMs)
                    if (remainingMs > 0L) {
                        try {
                            withContext(holdJob) { delay(remainingMs) }
                        } catch (ce: CancellationException) {
                            if (!isActive) throw ce
                            break
                        }
                    }
                    if (!isActive || !holdJob.isActive || continuousGeneration.get() != gen) break
                    val txStartNs = System.nanoTime()
                    val res = transmitRepeatIfStillHeld(repeatBurst, fullCodeSignal, gen, holdJob) ?: break
                    if (res.isFailure) break
                    recordTransmittedBurst()
                    elapsedMs = (System.nanoTime() - txStartNs) / 1_000_000L
                }
            } finally {
                holdJob.cancel()
            }
        }
        val active = ActiveContinuous(gen, job, holdJob)
        while (true) {
            if (continuousGeneration.get() != gen) {
                holdJob.cancel()
                job.cancel()
                return job
            }
            val prev = continuousJob.get()
            if (prev != null && prev.generation > gen) {
                holdJob.cancel()
                job.cancel()
                return job
            }
            if (continuousJob.compareAndSet(prev, active)) {
                prev?.holdJob?.cancel()
                if (continuousGeneration.get() != gen) {
                    continuousJob.compareAndSet(active, null)
                    holdJob.cancel()
                    job.cancel()
                    return job
                }
                break
            }
        }
        job.invokeOnCompletion {
            holdJob.cancel()
            continuousJob.compareAndSet(active, null)
        }
        job.start()
        return job
    }

    fun stopContinuous(token: Job? = null) {
        if (token != null) {
            while (true) {
                val current = continuousJob.get()
                if (current == null || current.job !== token) {
                    return
                }
                if (continuousJob.compareAndSet(current, null)) {
                    continuousGeneration.incrementAndGet()
                    current.holdJob.cancel()
                    return
                }
            }
        }
        continuousGeneration.incrementAndGet()
        continuousJob.getAndSet(null)?.holdJob?.cancel()
    }

    private data class InteractiveOutcome(val transmitted: Boolean, val elapsedMs: Long = 0L)

    private fun cancelPendingLockWaitBefore(pressGen: Long) {
        while (true) {
            val prev = pendingLockWait.get() ?: return
            if (prev.pressGen >= pressGen) return
            if (pendingLockWait.compareAndSet(prev, null)) {
                prev.waitJob.cancel()
                return
            }
        }
    }

    /**
     * Serializes an interactive tap/press on [transmitMutex] with a single pending slot:
     * any earlier press still waiting for the lock is cancelled immediately by a newer press,
     * while an already-started hardware burst completes non-cancellably.
     */
    private suspend fun transmitLatestInteractive(
        pressGen: Long,
        burst: IrBurst,
        signal: IrSignal?,
    ): Result<InteractiveOutcome> = withContext(Dispatchers.IO) {
        if (activePressGen.get() != pressGen) return@withContext Result.success(InteractiveOutcome(false))

        val waitJob = Job(currentCoroutineContext()[Job])
        val entry = PendingLockWait(pressGen, waitJob)
        while (true) {
            val prev = pendingLockWait.get()
            if (activePressGen.get() != pressGen) {
                waitJob.cancel()
                return@withContext Result.success(InteractiveOutcome(false))
            }
            if (prev != null && prev.pressGen > pressGen) {
                waitJob.cancel()
                return@withContext Result.success(InteractiveOutcome(false))
            }
            if (pendingLockWait.compareAndSet(prev, entry)) {
                prev?.waitJob?.cancel()
                break
            }
        }

        var emitted: Result<InteractiveOutcome>? = null
        try {
            withContext(waitJob) {
                transmitMutex.withLock {
                    pendingLockWait.compareAndSet(entry, null)
                    if (activePressGen.get() != pressGen) {
                        Result.success(InteractiveOutcome(false))
                    } else {
                        withContext(NonCancellable) {
                            val startNs = System.nanoTime()
                            emitBurstLocked(burst, signal)
                                .map {
                                    val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                                    InteractiveOutcome(transmitted = true, elapsedMs = elapsed)
                                }
                                .also { emitted = it }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            emitted?.let { return@withContext it }
            if (!currentCoroutineContext().isActive) throw ce
            Result.success(InteractiveOutcome(false))
        } finally {
            pendingLockWait.compareAndSet(entry, null)
            waitJob.complete()
        }
    }

    private suspend fun transmitRepeatIfStillHeld(
        burst: IrBurst,
        fullCodeSignal: IrSignal?,
        expectedGen: Long,
        holdJob: Job,
    ): Result<Unit>? = withContext(Dispatchers.IO) {
        var emitted: Result<Unit>? = null
        try {
            withContext(holdJob) {
                transmitMutex.withLock {
                    if (!holdJob.isActive || continuousGeneration.get() != expectedGen) {
                        null
                    } else {
                        if (hasIrEmitter) {
                            performHaptic(HapticCue.TICK, true)
                        }
                        withContext(NonCancellable) {
                            emitBurstLocked(burst, fullCodeSignal, isRepeat = true).also { emitted = it }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            emitted?.let { return@withContext it }
            if (!currentCoroutineContext().isActive) throw ce
            null
        }
    }

    private suspend fun transmitSerialized(burst: IrBurst, signal: IrSignal?): Result<Unit> {
        if (!isValidBurst(burst)) {
            return Result.failure(IllegalArgumentException("Invalid IR burst parameters"))
        }
        return withContext(Dispatchers.IO) {
            transmitMutex.withLock {
                withContext(NonCancellable) {
                    emitBurstLocked(burst, signal)
                }
            }
        }
    }

    private fun isValidBurst(burst: IrBurst): Boolean =
        burst.frequencyHz > 0 && burst.patternUs.isNotEmpty() && burst.patternUs.none { it <= 0 }

    private suspend fun emitBurstLocked(
        burst: IrBurst,
        signal: IrSignal?,
        isRepeat: Boolean = false,
    ): Result<Unit> {
        if (!isValidBurst(burst)) {
            return Result.failure(IllegalArgumentException("Invalid IR burst parameters"))
        }
        val ext = externalBackend
        ext?.awaitReady()
        return if (ext != null && ext.shouldHandleTransmit(hasBuiltInIr)) {
            if (isRepeat) ext.transmitRepeat(burst, signal) else ext.transmit(burst, signal)
        } else {
            val manager = irManager
            if (!hasBuiltInIr || manager == null) {
                Result.failure(
                    IllegalStateException("No IR output available")
                )
            } else {
                runCatching {
                    val freq = clampFrequency(burst.frequencyHz)
                    manager.transmit(freq, burst.patternUs)
                }
            }
        }
    }

    private fun clampFrequency(requestedHz: Int): Int {
        val ranges = carrierRanges ?: return requestedHz
        val validRanges = ranges.filter { it.minFrequency > 0 && it.minFrequency <= it.maxFrequency }
        if (validRanges.isEmpty() || validRanges.any { requestedHz in it.minFrequency..it.maxFrequency }) {
            return requestedHz
        }
        return validRanges.minByOrNull { r ->
            if (requestedHz < r.minFrequency) abs(r.minFrequency - requestedHz) else abs(requestedHz - r.maxFrequency)
        }?.let { requestedHz.coerceIn(it.minFrequency, it.maxFrequency) } ?: requestedHz
    }

    companion object {
        internal fun createForTesting(
            externalBackend: IrOutputBackend?,
            builtInAvailable: Boolean = false,
            onHaptic: (HapticCue, Boolean) -> Unit = { _, _ -> },
        ): PhoneIrTransmitter = PhoneIrTransmitter(
            irManagerProvider = { null },
            builtInIrProvider = { builtInAvailable },
            externalBackend = externalBackend,
            performHaptic = onHaptic,
        )

        private val TOGGLE_BIT_PROTOCOLS = setOf("rc5", "rc5x", "rc6")

        /**
         * The original signal when holding a key repeats its complete code, or null when repeats use another frame
         * (NEC, SIRC, Pioneer). RC5 and RC6 are excluded because Flipper flips their toggle bit on every parsed send,
         * which a receiver reads as a new press; their raw burst keeps the bit.
         */
        internal fun fullCodeRepeatSignal(signal: IrSignal, burst: IrBurst): IrSignal? = signal.takeIf {
            (burst.repeatPatternUs == null || burst.repeatPatternUs === burst.patternUs) &&
                (signal !is IrSignal.Parsed || signal.protocol.trim().lowercase(Locale.ROOT) !in TOGGLE_BIT_PROTOCOLS)
        }

        fun computeRepeatRemainingDelayMs(periodMs: Long, elapsedTransmitMs: Long): Long =
            (periodMs - elapsedTransmitMs).coerceAtLeast(0L)

        fun nextToggle(state: AtomicBoolean): Boolean {
            while (true) {
                val current = state.get()
                if (state.compareAndSet(current, !current)) return current
            }
        }
    }
}
