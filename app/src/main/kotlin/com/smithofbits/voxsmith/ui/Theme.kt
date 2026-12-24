package com.smithofbits.voxsmith.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Voxsmith's visual identity: dark ink and warm ember orange on warm paper (light)
 * or deep ink (dark). Serif display type carries the "smith" craft voice; UI copy stays
 * in a calm sans face. All text/background pairs below meet WCAG AA contrast.
 */
@Immutable
data class VoxColors(
    val dark: Boolean,
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val markTile: Color,
    val markBar: Color,
)

internal val LightVoxColors = VoxColors(
    dark = false,
    success = Color(0xFF1F6146),
    onSuccess = Color(0xFFFFFFFF),
    successContainer = Color(0xFFDCEFE4),
    onSuccessContainer = Color(0xFF0D3524),
    warning = Color(0xFF7A4B00),
    onWarning = Color(0xFFFFFFFF),
    warningContainer = Color(0xFFFBEBCB),
    onWarningContainer = Color(0xFF3F2600),
    markTile = Color(0xFF12161D),
    markBar = Color(0xFFFF8A4C),
)

internal val DarkVoxColors = VoxColors(
    dark = true,
    success = Color(0xFF82D5AC),
    onSuccess = Color(0xFF063522),
    successContainer = Color(0xFF163B2C),
    onSuccessContainer = Color(0xFFAFF0D0),
    warning = Color(0xFFF2C26B),
    onWarning = Color(0xFF3F2A00),
    warningContainer = Color(0xFF3D2F12),
    onWarningContainer = Color(0xFFFFE2A8),
    markTile = Color(0xFFFF8A4C),
    markBar = Color(0xFF12161D),
)

val LocalVoxColors = staticCompositionLocalOf { LightVoxColors }

/** Accessor for Voxsmith's extended semantic colors. */
object VoxTheme {
    val colors: VoxColors
        @Composable
        @ReadOnlyComposable
        get() = LocalVoxColors.current
}

private val LightColors = lightColorScheme(
    primary = Color(0xFFC0430E),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFE1D1),
    onPrimaryContainer = Color(0xFF471402),
    inversePrimary = Color(0xFFFFB596),
    secondary = Color(0xFF232A35),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE7E1D8),
    onSecondaryContainer = Color(0xFF1B222C),
    tertiary = Color(0xFF2F5D50),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD5EDE2),
    onTertiaryContainer = Color(0xFF0C3327),
    background = Color(0xFFFAF6F0),
    onBackground = Color(0xFF16191F),
    surface = Color(0xFFFDFAF6),
    onSurface = Color(0xFF16191F),
    surfaceVariant = Color(0xFFEFE8DD),
    onSurfaceVariant = Color(0xFF5B554C),
    surfaceTint = Color(0xFFC0430E),
    inverseSurface = Color(0xFF232A35),
    inverseOnSurface = Color(0xFFF5F0E8),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBDDD9),
    onErrorContainer = Color(0xFF5B1712),
    outline = Color(0xFF7C756B),
    outlineVariant = Color(0xFFDCD3C6),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFCF8),
    surfaceDim = Color(0xFFECE6DC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFCF8),
    surfaceContainer = Color(0xFFF6F1E9),
    surfaceContainerHigh = Color(0xFFF0EAE0),
    surfaceContainerHighest = Color(0xFFE9E2D7),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFFF8E52),
    onPrimary = Color(0xFF2E1202),
    primaryContainer = Color(0xFF4E2008),
    onPrimaryContainer = Color(0xFFFFDCC9),
    inversePrimary = Color(0xFFC0430E),
    secondary = Color(0xFFDDD6CB),
    onSecondary = Color(0xFF1A2029),
    secondaryContainer = Color(0xFF252C36),
    onSecondaryContainer = Color(0xFFEFE9DF),
    tertiary = Color(0xFF8CD3B3),
    onTertiary = Color(0xFF043825),
    tertiaryContainer = Color(0xFF154234),
    onTertiaryContainer = Color(0xFFB5F0D5),
    background = Color(0xFF0D1015),
    onBackground = Color(0xFFEFE9DF),
    surface = Color(0xFF11151B),
    onSurface = Color(0xFFEFE9DF),
    surfaceVariant = Color(0xFF1C232C),
    onSurfaceVariant = Color(0xFFA9A296),
    surfaceTint = Color(0xFFFF8E52),
    inverseSurface = Color(0xFFEFE9DF),
    inverseOnSurface = Color(0xFF1A2029),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF5C1B15),
    onErrorContainer = Color(0xFFFFDAD5),
    outline = Color(0xFF8C857A),
    outlineVariant = Color(0xFF343B45),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF2A323C),
    surfaceDim = Color(0xFF0D1015),
    surfaceContainerLowest = Color(0xFF090C10),
    surfaceContainerLow = Color(0xFF12161C),
    surfaceContainer = Color(0xFF171C23),
    surfaceContainerHigh = Color(0xFF1D232B),
    surfaceContainerHighest = Color(0xFF252C35),
)

private val VoxShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val VoxTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 44.sp,
        lineHeight = 50.sp,
        letterSpacing = (-0.8).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 38.sp,
        lineHeight = 44.sp,
        letterSpacing = (-0.6).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.3).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 23.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.1.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.1.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.3.sp,
    ),
)

@Composable
fun VoxsmithTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val extra = if (darkTheme) DarkVoxColors else LightVoxColors
    CompositionLocalProvider(LocalVoxColors provides extra) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = VoxTypography,
            shapes = VoxShapes,
            content = content,
        )
    }
}
