package dev.homeshield.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Follows the phone's own colors and light or dark setting. */
@Composable
fun HomeshieldTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}

/**
 * Fixed colors for "pass" and "check manually". The phone's own palette has
 * no green or amber to rely on. Each pair has a contrast ratio above 6:1.
 * "Fail" uses the theme's error colors, which are always red.
 */
data class StatusColors(
    val pass: Color,
    val onPass: Color,
    val unknown: Color,
    val onUnknown: Color,
)

@Composable
fun statusColors(): StatusColors =
    if (isSystemInDarkTheme()) {
        StatusColors(
            pass = Color(0xFF7EDB8E), onPass = Color(0xFF00390E),
            unknown = Color(0xFFF5BF48), onUnknown = Color(0xFF402D00),
        )
    } else {
        StatusColors(
            pass = Color(0xFF1B6E2D), onPass = Color(0xFFFFFFFF),
            unknown = Color(0xFF7A5500), onUnknown = Color(0xFFFFFFFF),
        )
    }
