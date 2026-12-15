package com.ez.flipperremote.nfc

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.widget.QuickIrWidgetProvider
import com.ez.flipperremote.widget.RemotePadWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "NfcBroadcastService"

/**
 * Foreground service keeping the persistent NFC broadcast notification card alive across
 * screen lock and backgrounding, and keeping in-process HCE emulation resident until stopped.
 */
class NfcBroadcastService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        NfcBroadcastNotifier.ensureChannel(this)
        val app = application as? FlipperRemoteApp
        val controller = app?.nfcController
        val isStopAction = intent?.action == NfcBroadcastActionReceiver.ACTION_STOP_BROADCAST
        val isWidgetToggleAction = intent?.action == ACTION_WIDGET_NFC_TOGGLE
        val widgetItemId = intent?.getStringExtra(EXTRA_WIDGET_NFC_ITEM_ID).orEmpty()

        val latestId = synchronized(serviceLock) {
            latestStartId = startId
            startId
        }
        val resolvedSpec = controller?.currentBroadcastNotificationSpec()
            ?: controller?.peekOrphanBroadcastNotificationSpec()

        val displaySpec = when {
            isStopAction -> stoppingSpecFor(resolvedSpec)
            isWidgetToggleAction -> if (resolvedSpec != null && resolvedSpec.cardId == widgetItemId) {
                stoppingSpecFor(resolvedSpec)
            } else {
                startingSpec()
            }
            resolvedSpec != null -> resolvedSpec
            else -> stoppingSpecFor(null)
        }
        val startedAtMs = controller?.broadcastStartedAtMs() ?: System.currentTimeMillis()
        val notification = NfcBroadcastNotifier.buildNotification(this, displaySpec, startedAtMs)

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        val promoted = runCatching {
            ServiceCompat.startForeground(this, NfcBroadcastNotifier.NOTIFICATION_ID, notification, fgType)
            true
        }.getOrElse { err ->
            Log.w(TAG, "startForeground failed; falling back to ongoing notification", err)
            if (resolvedSpec != null || isStopAction || isWidgetToggleAction) {
                notifyFallback(notification)
            }
            false
        }

        if (isStopAction) {
            if (controller == null) {
                if (promoted) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (actionInProgress.compareAndSet(false, true)) {
                stopScope.launch {
                    withContext(NonCancellable) {
                        try {
                            controller.stopEmulation()
                            QuickIrWidgetProvider.updateAllWidgetsNow(applicationContext)
                            RemotePadWidgetProvider.updateAllWidgetsNow(applicationContext)
                        } finally {
                            actionInProgress.set(false)
                            val stopTargetId = synchronized(serviceLock) { latestStartId }
                            if (controller.currentBroadcastNotificationSpec() == null && stopTargetId == latestId) {
                                runCatching {
                                    ServiceCompat.stopForeground(
                                        this@NfcBroadcastService,
                                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                                    )
                                }
                                stopSelf(stopTargetId)
                            }
                        }
                    }
                }
            }
            return START_NOT_STICKY
        }

        if (isWidgetToggleAction) {
            if (app == null || controller == null || widgetItemId.isBlank()) {
                if (promoted) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (actionInProgress.compareAndSet(false, true)) {
                stopScope.launch {
                    withContext(NonCancellable) {
                        try {
                            if (app.libraryRepository.items.value.isEmpty()) {
                                app.libraryRepository.reload()
                            }
                            val target = app.libraryRepository.items.value
                                .firstOrNull { it.id == widgetItemId && it.kind == ItemKind.NFC }
                            if (target != null) {
                                val content = app.libraryRepository.readContent(target).orEmpty()
                                QuickIrWidgetProvider.executeNfcWidgetAction(applicationContext, app, target, content)
                            }
                        } finally {
                            actionInProgress.set(false)
                            val stopTargetId = synchronized(serviceLock) { latestStartId }
                            val activeSpec = controller.currentBroadcastNotificationSpec()
                                ?: controller.peekOrphanBroadcastNotificationSpec()
                            if (activeSpec == null && stopTargetId == latestId) {
                                runCatching {
                                    ServiceCompat.stopForeground(
                                        this@NfcBroadcastService,
                                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                                    )
                                }
                                stopSelf(stopTargetId)
                            }
                        }
                    }
                }
            }
            return START_NOT_STICKY
        }

        if (!promoted || resolvedSpec == null) {
            if (promoted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        return if (resolvedSpec.mode == BroadcastNotificationMode.HCE) {
            START_NOT_STICKY
        } else {
            START_STICKY
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyFallback(notification: Notification) {
        if (!NfcBroadcastNotifier.canPostNotifications(this)) return
        runCatching {
            NotificationManagerCompat.from(this).notify(NfcBroadcastNotifier.NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_WIDGET_NFC_TOGGLE = "com.ez.flipperremote.ACTION_WIDGET_NFC_TOGGLE"
        const val EXTRA_WIDGET_NFC_ITEM_ID = "extra_widget_nfc_item_id"
        internal const val EXTRA_SESSION_GENERATION = "extra_nfc_session_generation"
        private val serviceLock = Any()
        private var latestStartId: Int = -1
        private val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val actionInProgress = AtomicBoolean(false)

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startWidgetNfcToggle(context: Context, itemId: String) {
            if (itemId.isBlank()) return
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, NfcBroadcastService::class.java).apply {
                action = ACTION_WIDGET_NFC_TOGGLE
                putExtra(EXTRA_WIDGET_NFC_ITEM_ID, itemId)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure { err ->
                Log.w(TAG, "Could not start foreground service for widget NFC toggle", err)
            }
        }

        private fun startingSpec(): NfcBroadcastNotificationSpec = NfcBroadcastNotificationSpec(
            mode = BroadcastNotificationMode.ORPHAN_ROOT,
            title = "Updating NFC broadcast",
            text = "Switching NFC state",
            cardId = null,
            accentColorArgb = NfcBroadcastNotifier.ACCENT_ROOT_ARGB,
            stopping = true,
            showQuickControls = false,
        )

        private fun stoppingSpecFor(existing: NfcBroadcastNotificationSpec?): NfcBroadcastNotificationSpec =
            existing?.copy(
                title = existing.title.replaceFirst("Broadcasting", "Stopping"),
                text = if (existing.mode == BroadcastNotificationMode.HCE) "Stopping HCE" else "Restoring stock NFC",
                stopping = true,
                showQuickControls = false,
            ) ?: NfcBroadcastNotificationSpec(
                mode = BroadcastNotificationMode.ORPHAN_ROOT,
                title = "Stopping broadcast",
                text = "Restoring stock NFC",
                cardId = null,
                accentColorArgb = NfcBroadcastNotifier.ACCENT_ROOT_ARGB,
                stopping = true,
                showQuickControls = false,
            )
    }
}
