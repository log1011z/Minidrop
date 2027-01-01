package com.minidrop.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.minidrop.app.MiniDropApp
import com.minidrop.app.R
import com.minidrop.app.data.AppTheme

private val LightColors = lightColorScheme(
    primary = Color(0xFF0067C0), onPrimary = Color.White,
    primaryContainer = Color(0xFFE3EFFF), onPrimaryContainer = Color(0xFF004E9D),
    secondary = Color(0xFF4B5F79), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEBFF), onSecondaryContainer = Color(0xFF094A8F),
    background = Color(0xFFF2F4F8), onBackground = Color(0xFF151A22),
    surface = Color.White, onSurface = Color(0xFF151A22),
    surfaceContainer = Color(0xFFE2E7EF), surfaceContainerHigh = Color.White,
    surfaceVariant = Color(0xFFF4F6F9), onSurfaceVariant = Color(0xFF586477),
    tertiaryContainer = Color(0xFFDEF5EB), onTertiaryContainer = Color(0xFF007658),
    outline = Color(0xFF94A3B8), outlineVariant = Color(0xFFE0E5ED),
    error = Color(0xFFBF302C), surfaceTint = Color(0xFF0067C0),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF74C7FF), onPrimary = Color(0xFF002E55),
    primaryContainer = Color(0xFF17395A), onPrimaryContainer = Color(0xFFB4DDFF),
    secondary = Color(0xFFBACDE5), onSecondary = Color(0xFF182B41),
    secondaryContainer = Color(0xFF244462), onSecondaryContainer = Color(0xFFD0EAFF),
    background = Color(0xFF15171C), onBackground = Color(0xFFF2F5FA),
    surface = Color(0xFF23262D), onSurface = Color(0xFFF2F5FA),
    surfaceContainer = Color(0xFF2B3039), surfaceContainerHigh = Color(0xFF414A58),
    surfaceVariant = Color(0xFF30343C), onSurfaceVariant = Color(0xFFB4BECD),
    tertiaryContainer = Color(0xFF163F38), onTertiaryContainer = Color(0xFF76E2BE),
    outline = Color(0xFF7988A0), outlineVariant = Color(0xFF353A43),
    error = Color(0xFFFFA49E), surfaceTint = Color(0xFF74C7FF),
)

private val MiniDropType = Typography().run {
    copy(
        bodyLarge = bodyLarge.copy(letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(letterSpacing = 0.sp),
        labelMedium = labelMedium.copy(letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(letterSpacing = 0.sp),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp),
    )
}

private val MiniDropShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
internal fun Modifier.miniDropBackground(): Modifier {
    val colors = MaterialTheme.colorScheme
    val light = colors.background.luminance() > 0.5f
    return background(Brush.linearGradient(listOf(
        if (light) Color(0xFFE2ECFC) else Color(0xFF192638),
        colors.background,
        if (light) Color(0xFFEEEFF7) else Color(0xFF181920),
    )))
}

@Composable
internal fun MiniDropLogo() {
    Box(Modifier.size(32.dp).background(
        Brush.linearGradient(listOf(Color(0xFF4387FF), Color(0xFF1454E7))),
        RoundedCornerShape(9.dp),
    ), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_launcher_foreground), "MiniDrop",
            modifier = Modifier.requiredSize(52.dp), tint = Color.White)
    }
}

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
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = MiniDropType, shapes = MiniDropShapes, content = content,
    )
}
