package com.ez.flipperremote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs [block], which waits in a blocking socket call, and calls [interrupt] from another thread as soon as the
 * caller is cancelled so that the call returns. `Job.invokeOnCompletion` cannot do this: it fires only once the
 * blocked code has already returned.
 */
internal suspend fun <T> interruptingOnCancel(interrupt: () -> Unit, block: suspend () -> T): T = coroutineScope {
    val finished = AtomicBoolean(false)
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!finished.get()) runCatching(interrupt)
        }
    }
    try {
        block()
    } finally {
        finished.set(true)
        watcher.cancel()
    }
}

/** Computes a monotonic `System.nanoTime()` deadline immune to wall-clock / NTP steps. */
internal fun monotonicDeadlineNs(timeoutMs: Long, nowNs: Long = System.nanoTime()): Long =
    nowNs + timeoutMs.coerceAtLeast(0L) * 1_000_000L

/** Returns remaining whole milliseconds until [deadlineNs] (0 when expired), safe across `nanoTime` sign wrap. */
internal fun remainingMonotonicMs(deadlineNs: Long, nowNs: Long = System.nanoTime()): Long {
    val remNs = deadlineNs - nowNs
    return if (remNs <= 0L) 0L else (remNs + 999_999L) / 1_000_000L
}
