package com.ez.flipperremote.storage

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.plus
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * Scope whose launched library edits report a full disk or unreadable metadata to [onFailure] instead of crashing the
 * app. [LibraryRepository] refuses such writes by throwing. Any other exception is a bug and still crashes.
 */
internal fun CoroutineScope.reportingStorageFailures(onFailure: (Throwable) -> Unit): CoroutineScope =
    this + CoroutineExceptionHandler { _, err ->
        if (err is IOException || err is SerializationException) {
            onFailure(err)
        } else {
            val thread = Thread.currentThread()
            thread.uncaughtExceptionHandler?.uncaughtException(thread, err)
        }
    }
