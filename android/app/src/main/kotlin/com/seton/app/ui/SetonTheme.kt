package com.seton.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

// The desktop palette (crates/seton/src/theme.rs) in Material's roles.
// tertiaryContainer is its highlighter, for search matches.
private val Light = lightColorScheme(
    primary = Color(0xFF0E5F6E),
    onPrimary = Color(0xFFFAFBFA),
    secondary = Color(0xFF1B201E),
    secondaryContainer = Color(0xFFDAE4E1),
    onSecondaryContainer = Color(0xFF1B201E),
    tertiaryContainer = Color(0xA6E8D474),
    onTertiaryContainer = Color(0xFF1B201E),
    background = Color(0xFFF3F4F1),
    onBackground = Color(0xFF1B201E),
    surface = Color(0xFFF3F4F1),
    onSurface = Color(0xFF1B201E),
    onSurfaceVariant = Color(0xFF5B6662),
    surfaceContainer = Color(0xFFE9ECE8),
    surfaceContainerHigh = Color(0xFFFAFBFA),
    outline = Color(0xFF76817D),
    outlineVariant = Color(0xFFD6DCD7),
    error = Color(0xFFAD2628),
    errorContainer = Color(0xFFEBDDD9),
    onErrorContainer = Color(0xFFAD2628),
    inverseSurface = Color(0xFF1E2220),
    inverseOnSurface = Color(0xFFDCE1DD),
    inversePrimary = Color(0xFF56BCC9),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF56BCC9),
    onPrimary = Color(0xFF0E1211),
    secondary = Color(0xFFDCE1DD),
    secondaryContainer = Color(0xFF1F3032),
    onSecondaryContainer = Color(0xFFDCE1DD),
    tertiaryContainer = Color(0x52C9A842),
    onTertiaryContainer = Color(0xFFF6EBC2),
    background = Color(0xFF151817),
    onBackground = Color(0xFFDCE1DD),
    surface = Color(0xFF151817),
    onSurface = Color(0xFFDCE1DD),
    onSurfaceVariant = Color(0xFF86938D),
    surfaceContainer = Color(0xFF101312),
    surfaceContainerHigh = Color(0xFF1E2220),
    outline = Color(0xFF6A7670),
    outlineVariant = Color(0xFF282E2B),
    error = Color(0xFFEE7770),
    errorContainer = Color(0xFF352624),
    onErrorContainer = Color(0xFFEE7770),
    inverseSurface = Color(0xFFDCE1DD),
    inverseOnSurface = Color(0xFF1B201E),
    inversePrimary = Color(0xFF0E5F6E),
)

// As on desktop: bodyLarge, in serif, is the writer's words; sans is the app.
private val Type = Typography().run {
    copy(
        bodyLarge = bodyLarge.copy(
            fontFamily = FontFamily.Serif,
            fontSize = 18.sp,
            lineHeight = 28.sp,
            letterSpacing = 0.sp,
        )
    )
}

@Composable
fun SetonTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = Type,
        content = content,
    )
}
