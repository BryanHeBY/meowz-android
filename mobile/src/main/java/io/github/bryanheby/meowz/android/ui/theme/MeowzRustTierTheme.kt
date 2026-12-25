package io.github.bryanheby.meowz.android.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import org.rusttier.android.ui.RustTierExtendedColors
import org.rusttier.android.ui.RustTierTheme

internal fun meowzRustTierColorScheme(dark: Boolean): ColorScheme {
    val c = if (dark) MeowzAndroidDarkColors else MeowzAndroidLightColors
    val base = meowzColorScheme(dark)
    return if (dark) {
        base.copy(
            surfaceContainerLow = c.panel,
            surfaceVariant = c.panelRaised,
            errorContainer = Color(0xFF5C1519),
            onErrorContainer = Color(0xFFFFDADA),
        )
    } else {
        base.copy(
            surfaceContainerLow = c.panel,
            surfaceVariant = c.panelRaised,
            errorContainer = Color(0xFFFFE5E6),
            onErrorContainer = Color(0xFF6B0B11),
        )
    }
}

internal fun meowzRustTierExtendedColors(dark: Boolean): RustTierExtendedColors {
    val c = if (dark) MeowzAndroidDarkColors else MeowzAndroidLightColors
    return if (dark) {
        RustTierExtendedColors(
            positiveContainer = Color(0xFF133A25),
            onPositiveContainer = Color(0xFF9DF0BE),
            warningContainer = Color(0xFF47310D),
            onWarningContainer = Color(0xFFFFDA99),
            planetContainer = Color(0xFF1A344D),
            onPlanetContainer = Color(0xFFBDE4FF),
            moonContainer = Color(0xFF3E2D12),
            onMoonContainer = Color(0xFFFFDDB0),
            moonDetailContainer = c.panel,
            moonAccent = c.ginger,
            peerIpChipContainer = c.panelRaised,
            peerNameChipContainer = c.panelRaised,
            onPeerNameChipContainer = c.ink,
        )
    } else {
        RustTierExtendedColors(
            positiveContainer = Color(0xFFD9F2E2),
            onPositiveContainer = Color(0xFF0E5A2C),
            warningContainer = Color(0xFFFFEED1),
            onWarningContainer = Color(0xFF663E00),
            planetContainer = c.panelRaised,
            onPlanetContainer = Color(0xFF00344F),
            moonContainer = Color(0xFFFFE3BF),
            onMoonContainer = Color(0xFF3A2100),
            moonDetailContainer = c.panel,
            moonAccent = c.accent,
            peerIpChipContainer = c.panelRaised,
            peerNameChipContainer = c.panelRaised,
            onPeerNameChipContainer = c.ink,
        )
    }
}

@Composable
fun MeowzRustTierTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit,
) {
    RustTierTheme(
        darkTheme = darkTheme,
        colorScheme = meowzRustTierColorScheme(darkTheme),
        extendedColors = meowzRustTierExtendedColors(darkTheme),
        typography = MeowzAndroidTypography,
        shapes = MeowzAndroidShapes,
        content = content,
    )
}
