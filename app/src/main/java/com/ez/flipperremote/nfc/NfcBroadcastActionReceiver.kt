package com.ez.flipperremote.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.widget.QuickIrWidgetProvider
import com.ez.flipperremote.widget.RemotePadWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Non-exported receiver for lock-screen / shade quick controls on the broadcast notification card.
 */
class NfcBroadcastActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP_BROADCAST) return
        val appCtx = context.applicationContext
        // Delegate stop work to the foreground service so long root NFC restore scripts never hit
        // BroadcastReceiver's 10-second goAsync() ANR timeout.
        val stopIntent = Intent(appCtx, NfcBroadcastService::class.java).apply {
            action = ACTION_STOP_BROADCAST
        }
        val delegated = runCatching {
            ContextCompat.startForegroundService(appCtx, stopIntent)
            true
        }.getOrElse { false }

        if (!delegated) {
            val app = appCtx as? FlipperRemoteApp ?: return
            val pending = goAsync()
            scope.launch {
                try {
                    withTimeoutOrNull(8_500L) {
                        app.nfcController.stopEmulation()
                        QuickIrWidgetProvider.requestUpdate(appCtx)
                        RemotePadWidgetProvider.requestUpdate(appCtx)
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        const val ACTION_STOP_BROADCAST = "com.ez.flipperremote.ACTION_STOP_NFC_BROADCAST"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
