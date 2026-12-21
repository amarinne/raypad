package com.ez.flipperremote.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.nfc.NfcBroadcastService

/**
 * Non-exported broadcast receiver for home-screen widget button taps.
 *
 * Keeping action dispatch on an `android:exported="false"` receiver prevents third-party apps
 * from sending forged broadcasts to trigger phone IR blasts or NFC emulation, while the system
 * launcher can still deliver our own explicit `FLAG_IMMUTABLE` widget `PendingIntent`s.
 */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            QuickIrWidgetProvider.ACTION_WIDGET_BLAST -> {
                val itemId = intent.getStringExtra(QuickIrWidgetProvider.EXTRA_ITEM_ID) ?: return
                val itemKind = intent.getStringExtra(QuickIrWidgetProvider.EXTRA_ITEM_KIND)
                if (itemKind == ItemKind.NFC.name) {
                    // Promote directly to FGS from onReceive to keep Android 12+ FGS start exemption
                    // and avoid BroadcastReceiver 10s ANR during root su / NFC restart.
                    NfcBroadcastService.startWidgetNfcToggle(context, itemId)
                    return
                }
                val pending = goAsync()
                QuickIrWidgetProvider.handleBlastAction(context, itemId) { pending.finish() }
            }

            RemotePadWidgetProvider.ACTION_PAD_BUTTON -> {
                val widgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID,
                )
                val itemId = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_ITEM_ID).orEmpty()
                val fobKey = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_FOB_KEY)
                val buttonKey = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_BUTTON_KEY) ?: return
                if (buttonKey == RemotePadWidgetProvider.ACTION_KEY_NFC_TOGGLE && itemId.isNotBlank()) {
                    NfcBroadcastService.startWidgetNfcToggle(context, itemId)
                    return
                }
                val pending = goAsync()
                RemotePadWidgetProvider.handlePadAction(context, widgetId, itemId, fobKey, buttonKey) {
                    pending.finish()
                }
            }

            RemotePadWidgetProvider.ACTION_WIDGET_PINNED -> {
                val widgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID,
                )
                val itemId = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_ITEM_ID).orEmpty()
                val fobKey = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_FOB_KEY)
                val token = intent.getStringExtra(RemotePadWidgetProvider.EXTRA_PIN_TOKEN)
                val pending = goAsync()
                RemotePadWidgetProvider.handleWidgetPinned(context, widgetId, itemId, fobKey, token) {
                    pending.finish()
                }
            }

            HomeScreenWidgetPinHelper.ACTION_WIDGET_PIN_CONFIRMED -> {
                val widgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID,
                )
                val token = intent.getStringExtra(HomeScreenWidgetPinHelper.EXTRA_PIN_TOKEN)
                HomeScreenWidgetPinHelper.notifyPinConfirmed(token, widgetId)
            }
        }
    }
}
