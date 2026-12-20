package com.aiplayground.host.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.aiplayground.host.settings.HostSettings

/** Host-app text styles are 12% larger than Material defaults before the user's scale. */
internal const val DEFAULT_APP_TEXT_BOOST = 1.12f

private val LightColors = lightColorScheme(
    primary = Color(0xFF1D6A4C),
    onPrimary = Color.White,
    secondary = Color(0xFF4D6357),
    background = Color(0xFFF8FAF7),
    surface = Color(0xFFF8FAF7),
    onSurface = Color(0xFF1A1C1A),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8BD5AE),
    onPrimary = Color(0xFF003825),
    secondary = Color(0xFFB4CCBC),
    background = Color(0xFF111411),
    surface = Color(0xFF111411),
    onSurface = Color(0xFFE1E3DF),
)

@Composable
fun AIPlaygroundTheme(
    fontScale: Float = HostSettings.DEFAULT_UI_FONT_SCALE,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = appTypography(fontScale),
        content = content,
    )
}

/**
 * Builds typography for the host app's Compose UI only. Title/body styles get
 * a modest larger default and follow the user's saved scale; label styles used
 * by buttons and tabs stay at Material defaults so button sizes do not change.
 * WebView content uses its own CSS/WebView styling and is never affected here.
 */
internal fun appTypography(fontScale: Float): Typography {
    val factor = DEFAULT_APP_TEXT_BOOST * HostSettings.normalizeUiFontScale(fontScale)
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.appScaled(factor),
        displayMedium = base.displayMedium.appScaled(factor),
        displaySmall = base.displaySmall.appScaled(factor),
        headlineLarge = base.headlineLarge.appScaled(factor),
        headlineMedium = base.headlineMedium.appScaled(factor),
        headlineSmall = base.headlineSmall.appScaled(factor),
        titleLarge = base.titleLarge.appScaled(factor),
        titleMedium = base.titleMedium.appScaled(factor),
        titleSmall = base.titleSmall.appScaled(factor),
        bodyLarge = base.bodyLarge.appScaled(factor),
        bodyMedium = base.bodyMedium.appScaled(factor),
        bodySmall = base.bodySmall.appScaled(factor),
        labelLarge = base.labelLarge,
        labelMedium = base.labelMedium,
        labelSmall = base.labelSmall,
    )
}

private fun TextStyle.appScaled(factor: Float): TextStyle = copy(
    fontSize = if (fontSize.value.isFinite()) (fontSize.value * factor).sp else fontSize,
    lineHeight = if (lineHeight.value.isFinite()) (lineHeight.value * factor).sp else lineHeight,
    letterSpacing = if (letterSpacing.value.isFinite()) (letterSpacing.value * factor).sp else letterSpacing,
)
