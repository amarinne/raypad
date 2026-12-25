package com.ez.flipperremote.ui.theme

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

private val DefaultDarkScrim = (0x80 shl 24) or 0x1B1B1B

enum class AppThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
    ;

    fun resolveDarkTheme(systemDarkTheme: Boolean): Boolean = when (this) {
        SYSTEM -> systemDarkTheme
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun fromStored(raw: String?): AppThemeMode = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            LIGHT.name -> LIGHT
            DARK.name -> DARK
            else -> SYSTEM
        }
    }
}

class AppThemePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _mode = MutableStateFlow(AppThemeMode.fromStored(prefs.getString(KEY_THEME_MODE, null)))
    val mode: StateFlow<AppThemeMode> = _mode.asStateFlow()

    fun setMode(mode: AppThemeMode) {
        if (_mode.value == mode) return
        _mode.value = mode
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    companion object {
        const val PREFS_NAME = "flipper_remote_ui_prefs"
        const val KEY_THEME_MODE = "app_theme_mode"
    }
}

private val FlipperOrange = Color(0xFFFF8200)
private val FlipperOrangeDark = Color(0xFFFFA547)
private val FlipperTeal = Color(0xFF007064)
private val FlipperTealLight = Color(0xFF4DD6C5)

internal val LightColors = lightColorScheme(
    primary = FlipperOrange,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE1C2),
    onPrimaryContainer = Color(0xFF3A1A00),
    secondary = FlipperTeal,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC8F4EE),
    onSecondaryContainer = Color(0xFF002D28),
    tertiary = Color(0xFF4F6DF5),
    onTertiary = Color.White,
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF12161C),
    surface = Color(0xFFF4F6FA),
    onSurface = Color(0xFF12161C),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFECEFF5),
    surfaceContainerHigh = Color(0xFFE4E9F1),
    surfaceContainerHighest = Color(0xFFDCE2EC),
    surfaceVariant = Color(0xFFE6EBF3),
    onSurfaceVariant = Color(0xFF4B5668),
    outline = Color(0xFFBAC4D4),
    outlineVariant = Color(0xFFD5DCE6),
)

private val DarkColors = darkColorScheme(
    primary = FlipperOrangeDark,
    onPrimary = Color(0xFF3E1C00),
    primaryContainer = Color(0xFF3E2610),
    onPrimaryContainer = Color(0xFFFFE1C2),
    secondary = FlipperTealLight,
    onSecondary = Color(0xFF003731),
    secondaryContainer = Color(0xFF0E3B36),
    onSecondaryContainer = Color(0xFFC8F4EE),
    tertiary = Color(0xFF9BB1FF),
    onTertiary = Color(0xFF0D2170),
    background = Color(0xFF0B0E13),
    onBackground = Color(0xFFECEFF4),
    surface = Color(0xFF0B0E13),
    onSurface = Color(0xFFECEFF4),
    surfaceContainerLowest = Color(0xFF080A0E),
    surfaceContainerLow = Color(0xFF12161D),
    surfaceContainer = Color(0xFF171C24),
    surfaceContainerHigh = Color(0xFF1D232D),
    surfaceContainerHighest = Color(0xFF252C37),
    surfaceVariant = Color(0xFF1D232D),
    onSurfaceVariant = Color(0xFF94A1B3),
    outline = Color(0xFF344052),
    outlineVariant = Color(0xFF262E3A),
)

fun Context.isSystemDarkConfiguration(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

fun ComponentActivity.applyEdgeToEdgeTheme(
    darkTheme: Boolean,
    backgroundColor: Int = (if (darkTheme) DarkColors else LightColors).background.toArgb(),
) {
    val barStyle = if (darkTheme) {
        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
    } else {
        SystemBarStyle.light(AndroidColor.TRANSPARENT, DefaultDarkScrim)
    }
    enableEdgeToEdge(
        statusBarStyle = barStyle,
        navigationBarStyle = barStyle,
    )
    window?.decorView?.setBackgroundColor(backgroundColor)
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}

@Composable
fun FlipperRemoteTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    darkTheme: Boolean = themeMode.resolveDarkTheme(isSystemInDarkTheme()),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        }

        darkTheme -> DarkColors
        else -> LightColors
    }
    val activity = remember(ctx) { ctx.findComponentActivity() }
    val backgroundArgb = colorScheme.background.toArgb()
    DisposableEffect(activity, darkTheme, backgroundArgb) {
        activity?.applyEdgeToEdgeTheme(darkTheme = darkTheme, backgroundColor = backgroundArgb)
        onDispose {}
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
