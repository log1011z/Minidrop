package com.minidrop.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.minidrop.app.MiniDropApp
import com.minidrop.app.data.AppTheme

private val LightColors = lightColorScheme(
    primary = Color(0xFF0067C0), onPrimary = Color.White,
    secondaryContainer = Color(0xFFD8E6F8),
    primaryContainer = Color(0xFFE0EDFF), onPrimaryContainer = Color(0xFF123862),
    background = Color(0xFFF0F3F8), onBackground = Color(0xFF1B1B1F),
    surface = Color.White, onSurface = Color(0xFF1B1B1F),
    surfaceVariant = Color(0xFFF5F6F8), onSurfaceVariant = Color(0xFF59616F),
    tertiaryContainer = Color(0xFFE0F3ED), onTertiaryContainer = Color(0xFF07785A),
    outline = Color(0xFFB3C1D5), outlineVariant = Color(0xFFE0E4EB),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF62C6FF), onPrimary = Color(0xFF123575),
    secondaryContainer = Color(0xFF3E536C),
    primaryContainer = Color(0xFF123862), onPrimaryContainer = Color(0xFFDCE5FF),
    background = Color(0xFF202328), onBackground = Color(0xFFE3EAF6),
    surface = Color(0xFF2B2F35), onSurface = Color(0xFFE3EAF6),
    surfaceVariant = Color(0xFF373B41), onSurfaceVariant = Color(0xFFC0C6D0),
    tertiaryContainer = Color(0xFF19473E), onTertiaryContainer = Color(0xFF8CE3C1),
    outline = Color(0xFF7988A0), outlineVariant = Color(0xFF40444A),
)

@Composable
internal fun AppTheme.isDark(): Boolean = when (this) {
    AppTheme.SYSTEM -> isSystemInDarkTheme()
    AppTheme.DARK -> true
    AppTheme.LIGHT -> false
}

@Composable
private fun savedDarkTheme(): Boolean {
    val app = LocalContext.current.applicationContext as? MiniDropApp ?: return isSystemInDarkTheme()
    val settings by app.settings.settings.collectAsStateWithLifecycle(app.settingsSnapshot)
    return settings.theme.isDark()
}

@Composable
fun MiniDropTheme(darkTheme: Boolean = savedDarkTheme(), content: @Composable () -> Unit) {
    val activity = LocalContext.current as? android.app.Activity
    val view = LocalView.current
    if (activity != null) SideEffect {
        WindowCompat.getInsetsController(activity.window, view).apply {
            isAppearanceLightStatusBars = !darkTheme
            isAppearanceLightNavigationBars = !darkTheme
        }
    }
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
}
