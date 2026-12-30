package com.ez.flipperremote.nfc

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ez.flipperremote.MainActivity
import com.ez.flipperremote.R
import com.ez.flipperremote.widget.QuickIrWidgetProvider

private const val TAG = "NfcBroadcastNotifier"

enum class BroadcastNotificationMode {
    ROOT_UID,
    HCE,
    ORPHAN_ROOT,
}

data class NfcBroadcastNotificationSpec(
    val mode: BroadcastNotificationMode,
    val title: String,
    val text: String,
    val cardId: String?,
    val accentColorArgb: Int,
    val stopping: Boolean = false,
    val showQuickControls: Boolean = true,
) {
    val sessionKey: String
        get() = "${mode.name}:${cardId.orEmpty()}"
}

fun resolveBroadcastNotificationSpec(
    nfcState: PhoneNfcState,
    rootOverrideActive: Boolean,
    stopping: Boolean = false,
    persistedCard: PersistedOverrideCard? = null,
): NfcBroadcastNotificationSpec? = when (nfcState) {
    is PhoneNfcState.EmulatingRootUid -> NfcBroadcastNotificationSpec(
        mode = BroadcastNotificationMode.ROOT_UID,
        title = if (stopping) "Stopping · ${nfcState.card.title}" else "Broadcasting · ${nfcState.card.title}",
        text = if (stopping) "Restoring stock NFC" else "Hold to reader",
        cardId = nfcState.card.id,
        accentColorArgb = NfcBroadcastNotifier.ACCENT_ROOT_ARGB,
        stopping = stopping,
        showQuickControls = !stopping,
    )

    is PhoneNfcState.EmulatingHce -> {
        val activeText = if (nfcState.tapCount > 0) {
            "Hold to reader · ${nfcState.tapCount} tap${if (nfcState.tapCount == 1) "" else "s"}"
        } else {
            "Hold to reader"
        }
        NfcBroadcastNotificationSpec(
            mode = BroadcastNotificationMode.HCE,
            title = if (stopping) "Stopping · ${nfcState.card.title}" else "Broadcasting · ${nfcState.card.title}",
            text = if (stopping) "Stopping HCE" else activeText,
            cardId = nfcState.card.id,
            accentColorArgb = NfcBroadcastNotifier.ACCENT_HCE_ARGB,
            stopping = stopping,
            showQuickControls = !stopping,
        )
    }

    else -> {
        if (!rootOverrideActive) {
            null
        } else {
            val savedTitle = persistedCard?.title?.takeIf { it.isNotBlank() }
            val title = when {
                stopping && savedTitle != null -> "Stopping · $savedTitle"
                stopping -> "Stopping broadcast"
                savedTitle != null -> "Broadcasting · $savedTitle"
                else -> "Broadcasting"
            }
            val text = when {
                stopping -> "Restoring stock NFC"
                nfcState is PhoneNfcState.Error -> nfcState.message
                else -> "Hold to reader"
            }
            NfcBroadcastNotificationSpec(
                mode = BroadcastNotificationMode.ORPHAN_ROOT,
                title = title,
                text = text,
                cardId = persistedCard?.id?.takeIf { it.isNotBlank() },
                accentColorArgb = NfcBroadcastNotifier.ACCENT_ROOT_ARGB,
                stopping = stopping,
                showQuickControls = !stopping,
            )
        }
    }
}

class NfcBroadcastNotifier(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()

    @Volatile
    private var activeSpec: NfcBroadcastNotificationSpec? = null

    @Volatile
    private var startedAtMs: Long = 0L

    private var lastSessionKey: String? = null
    private var lastPostedSpec: NfcBroadcastNotificationSpec? = null
    private var serviceStartRequested: Boolean = false
    private var stopRequested: Boolean = false
    private var sessionGeneration: Long = 0L
    private var hasPostedNotification: Boolean = false
    private var idleClearedOnce: Boolean = false

    fun currentSpec(): NfcBroadcastNotificationSpec? = activeSpec

    fun currentStartedAtMs(): Long = startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()

    internal fun currentSessionGeneration(): Long = synchronized(lock) { sessionGeneration }

    fun recordRecoveredSpec(spec: NfcBroadcastNotificationSpec) {
        synchronized(lock) {
            if (lastSessionKey != spec.sessionKey || startedAtMs <= 0L) {
                startedAtMs = System.currentTimeMillis()
                lastSessionKey = spec.sessionKey
            }
            activeSpec = spec
            lastPostedSpec = spec
            stopRequested = false
            hasPostedNotification = true
            idleClearedOnce = false
        }
    }

    fun sync(spec: NfcBroadcastNotificationSpec?) {
        val snapshotStartMs: Long
        val action: SyncDispatchAction
        val generation: Long
        val notificationsAllowed = canPostNotifications(appContext)
        synchronized(lock) {
            val prevActiveSpec = activeSpec
            if (spec == null) {
                activeSpec = null
                startedAtMs = 0L
                lastSessionKey = null
                action = decideSyncAction(
                    spec = null,
                    prevActiveSpec = prevActiveSpec,
                    lastPostedSpec = lastPostedSpec,
                    isServiceRunning = NfcBroadcastService.isRunning,
                    serviceStartRequested = serviceStartRequested,
                    stopRequested = stopRequested,
                    hasPostedNotification = hasPostedNotification,
                    idleClearedOnce = idleClearedOnce,
                    notificationsAllowed = notificationsAllowed,
                )
                if (action == SyncDispatchAction.STOP_AND_CANCEL) {
                    stopRequested = true
                }
                if (action != SyncDispatchAction.SKIP) {
                    sessionGeneration++
                }
                generation = sessionGeneration
                serviceStartRequested = false
                hasPostedNotification = false
                lastPostedSpec = null
                idleClearedOnce = true
                snapshotStartMs = 0L
            } else {
                val now = System.currentTimeMillis()
                if (lastSessionKey != spec.sessionKey || startedAtMs <= 0L) {
                    startedAtMs = now
                    lastSessionKey = spec.sessionKey
                }
                activeSpec = spec
                snapshotStartMs = startedAtMs
                action = decideSyncAction(
                    spec = spec,
                    prevActiveSpec = prevActiveSpec,
                    lastPostedSpec = lastPostedSpec,
                    isServiceRunning = NfcBroadcastService.isRunning,
                    serviceStartRequested = serviceStartRequested,
                    stopRequested = stopRequested,
                    hasPostedNotification = hasPostedNotification,
                    idleClearedOnce = idleClearedOnce,
                    notificationsAllowed = notificationsAllowed,
                )
                idleClearedOnce = false
                if (action == SyncDispatchAction.START_FGS) {
                    stopRequested = false
                    serviceStartRequested = true
                    sessionGeneration++
                } else if (!notificationsAllowed) {
                    hasPostedNotification = false
                    lastPostedSpec = null
                }
                generation = sessionGeneration
            }
        }

        when (action) {
            SyncDispatchAction.SKIP -> return
            SyncDispatchAction.STOP_AND_CANCEL -> {
                runCatching {
                    appContext.stopService(Intent(appContext, NfcBroadcastService::class.java))
                }.onFailure { err ->
                    Log.w(TAG, "Could not stop NfcBroadcastService", err)
                }
                runCatching {
                    NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
                }.onFailure { err ->
                    Log.w(TAG, "Could not cancel broadcast notification", err)
                }
                return
            }
            SyncDispatchAction.CANCEL_ONLY -> {
                runCatching {
                    NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
                }.onFailure { err ->
                    Log.w(TAG, "Could not cancel broadcast notification", err)
                }
                return
            }
            SyncDispatchAction.POST_DIRECT -> {
                val nonNullSpec = spec ?: return
                ensureChannel(appContext)
                postDirect(buildNotification(appContext, nonNullSpec, snapshotStartMs), nonNullSpec)
                return
            }
            SyncDispatchAction.START_FGS -> {
                val nonNullSpec = spec ?: return
                ensureChannel(appContext)
                val notification = buildNotification(appContext, nonNullSpec, snapshotStartMs)
                val stillCurrent = synchronized(lock) { sessionGeneration == generation && activeSpec != null }
                if (!stillCurrent) return

                val startedFgs = runCatching {
                    ContextCompat.startForegroundService(
                        appContext,
                        Intent(appContext, NfcBroadcastService::class.java).putExtra(
                            NfcBroadcastService.EXTRA_SESSION_GENERATION,
                            generation,
                        ),
                    )
                    synchronized(lock) {
                        if (sessionGeneration == generation && activeSpec != null) {
                            hasPostedNotification = notificationsAllowed
                            lastPostedSpec = if (notificationsAllowed) nonNullSpec else null
                        }
                    }
                    true
                }.getOrElse { err ->
                    synchronized(lock) {
                        if (sessionGeneration == generation) {
                            serviceStartRequested = false
                        }
                    }
                    Log.w(TAG, "Foreground service start unavailable; falling back to ongoing notification", err)
                    false
                }

                if (!startedFgs) {
                    postDirect(notification, nonNullSpec)
                }
            }
        }
    }

    fun repostIfActive() {
        val spec = activeSpec ?: return
        ensureChannel(appContext)
        postDirect(buildNotification(appContext, spec, currentStartedAtMs()), spec)
    }

    @SuppressLint("MissingPermission")
    private fun postDirect(notification: Notification, spec: NfcBroadcastNotificationSpec) {
        if (!canPostNotifications(appContext)) return
        runCatching {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            synchronized(lock) {
                if (activeSpec == spec) {
                    hasPostedNotification = true
                    lastPostedSpec = spec
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Could not post broadcast notification", err)
        }
    }

    internal enum class SyncDispatchAction {
        SKIP,
        CANCEL_ONLY,
        STOP_AND_CANCEL,
        POST_DIRECT,
        START_FGS,
    }

    companion object {
        const val CHANNEL_ID = "nfc_broadcast"
        const val NOTIFICATION_ID = 0x4E4643
        const val ACCENT_ROOT_ARGB = 0xFFFF9211.toInt()
        const val ACCENT_HCE_ARGB = 0xFF4DD6C5.toInt()

        private const val REQUEST_CODE_OPEN = 0x4E01
        private const val REQUEST_CODE_STOP = 0x4E02

        internal fun shouldStartForegroundService(
            isServiceRunning: Boolean,
            stopRequested: Boolean,
        ): Boolean = !isServiceRunning || stopRequested

        internal fun decideSyncAction(
            spec: NfcBroadcastNotificationSpec?,
            prevActiveSpec: NfcBroadcastNotificationSpec?,
            lastPostedSpec: NfcBroadcastNotificationSpec?,
            isServiceRunning: Boolean,
            serviceStartRequested: Boolean,
            stopRequested: Boolean,
            hasPostedNotification: Boolean,
            idleClearedOnce: Boolean,
            notificationsAllowed: Boolean,
        ): SyncDispatchAction {
            if (spec == null) {
                val shouldStop = isServiceRunning || serviceStartRequested
                if (shouldStop) return SyncDispatchAction.STOP_AND_CANCEL
                val shouldCancel = !idleClearedOnce || hasPostedNotification || prevActiveSpec != null
                return if (shouldCancel) SyncDispatchAction.CANCEL_ONLY else SyncDispatchAction.SKIP
            }
            if (shouldStartForegroundService(isServiceRunning = isServiceRunning, stopRequested = stopRequested)) {
                return SyncDispatchAction.START_FGS
            }
            if (!notificationsAllowed) {
                return SyncDispatchAction.SKIP
            }
            if (hasPostedNotification && lastPostedSpec == spec) {
                return SyncDispatchAction.SKIP
            }
            return SyncDispatchAction.POST_DIRECT
        }

        fun canPostNotifications(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.nfc_broadcast_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        fun buildNotification(
            context: Context,
            spec: NfcBroadcastNotificationSpec,
            startedAtMs: Long,
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                if (!spec.cardId.isNullOrBlank()) {
                    putExtra(QuickIrWidgetProvider.EXTRA_OPEN_ITEM_ID, spec.cardId)
                } else {
                    putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                }
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_nfc_broadcast)
                .setContentTitle(spec.title)
                .setContentText(spec.text)
                .setColor(spec.accentColorArgb)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openPendingIntent)

            if (spec.stopping) {
                builder
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                    .setProgress(0, 0, true)
            } else {
                builder
                    .setWhen(startedAtMs)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
            }

            if (spec.showQuickControls) {
                val stopIntent = Intent(context, NfcBroadcastActionReceiver::class.java).apply {
                    action = NfcBroadcastActionReceiver.ACTION_STOP_BROADCAST
                }
                val stopPendingIntent = PendingIntent.getBroadcast(
                    context,
                    REQUEST_CODE_STOP,
                    stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val stopAction = NotificationCompat.Action.Builder(
                    R.drawable.ic_notif_stop,
                    "Stop",
                    stopPendingIntent,
                )
                    .setAuthenticationRequired(false)
                    .setShowsUserInterface(false)
                    .build()
                val openAction = NotificationCompat.Action.Builder(
                    R.drawable.ic_notif_open,
                    "Open",
                    openPendingIntent,
                )
                    .setAuthenticationRequired(false)
                    .setShowsUserInterface(true)
                    .build()
                builder
                    .addAction(stopAction)
                    .addAction(openAction)
            }

            return builder.build()
        }
    }
}
