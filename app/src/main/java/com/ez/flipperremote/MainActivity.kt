package com.ez.flipperremote

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import com.ez.flipperremote.ui.AppScaffold
import com.ez.flipperremote.ui.MainViewModel
import com.ez.flipperremote.ui.theme.FlipperRemoteTheme
import com.ez.flipperremote.ui.theme.applyEdgeToEdgeTheme
import com.ez.flipperremote.ui.theme.isSystemDarkConfiguration
import com.ez.flipperremote.widget.HomeScreenWidgetPinHelper
import com.ez.flipperremote.widget.QuickIrWidgetProvider

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: MainViewModel
    private val app: FlipperRemoteApp get() = application as FlipperRemoteApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyEdgeToEdgeTheme(
            darkTheme = app.themePreferences.mode.value.resolveDarkTheme(isSystemDarkConfiguration()),
        )
        viewModel = ViewModelProvider(this, MainViewModel.factory(app))[MainViewModel::class.java]
        if (shouldHandleLaunchIntent(savedInstanceState != null, intent?.flags ?: 0)) {
            handleIncomingIntent(intent)
        }
        setContent {
            val themeMode by app.themePreferences.mode.collectAsState()
            FlipperRemoteTheme(themeMode = themeMode) {
                AppScaffold(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        HomeScreenWidgetPinHelper.onAppWindowFocusChanged(hasWindowFocus())
        app.nfcController.attachActivity(this)
        viewModel.refreshEnvironment()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        HomeScreenWidgetPinHelper.onAppWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        HomeScreenWidgetPinHelper.onAppWindowFocusChanged(false)
        app.nfcController.detachActivity(this)
        viewModel.onAppBackgrounded()
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.onAppStopped()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            app.flipperUsbIrReceiver.stopListening()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null || isLaunchedFromHistory(intent.flags)) return
        val handoffItemId = intent.getStringExtra(QuickIrWidgetProvider.EXTRA_HANDOFF_ITEM_ID)
        if (!handoffItemId.isNullOrBlank()) {
            viewModel.handoffItemById(handoffItemId)
            return
        }
        val openItemId = intent.getStringExtra(QuickIrWidgetProvider.EXTRA_OPEN_ITEM_ID)
        if (!openItemId.isNullOrBlank()) {
            viewModel.openItemById(openItemId)
            return
        }
        val openFobKey = intent.getStringExtra(QuickIrWidgetProvider.EXTRA_OPEN_FOB_KEY)
        if (!openFobKey.isNullOrBlank()) {
            viewModel.openSubGhzGroupByKey(openFobKey)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            viewModel.openSettings()
            return
        }
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }

            else -> null
        }
        if (uri != null) {
            viewModel.importExternalUri(uri)
        }
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "com.ez.flipperremote.EXTRA_OPEN_SETTINGS"

        fun isLaunchedFromHistory(intentFlags: Int): Boolean =
            (intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

        fun shouldHandleLaunchIntent(
            hasSavedInstanceState: Boolean,
            intentFlags: Int = 0,
        ): Boolean = !hasSavedInstanceState && !isLaunchedFromHistory(intentFlags)
    }
}
