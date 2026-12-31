package at.koerb.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Green, from the app's icon, is for what can be tapped and for prices that went down. Yellow is for the price of an offer
// and of the cheapest basket, like the label on a shelf, and for nothing else.

private val Light = lightColorScheme(
    primary = Color(0xFF1F6B2C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCEBDD),
    onPrimaryContainer = Color(0xFF103A18),
    inversePrimary = Color(0xFF86D08F),
    secondary = Color(0xFF1F6B2C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEBDD),
    onSecondaryContainer = Color(0xFF103A18),
    tertiary = Color(0xFF1F6B2C),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDCEBDD),
    onTertiaryContainer = Color(0xFF103A18),
    background = Color.White,
    onBackground = Color(0xFF16201A),
    surface = Color.White,
    onSurface = Color(0xFF16201A),
    surfaceVariant = Color(0xFFEDF2EE),
    onSurfaceVariant = Color(0xFF56605A),
    surfaceTint = Color.White,
    inverseSurface = Color(0xFF26302A),
    inverseOnSurface = Color(0xFFF0F4F1),
    error = Color(0xFFB3261E),
    outline = Color(0xFF7B867F),
    outlineVariant = Color(0xFFDDE3DF),
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFE3E9E5),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F9F7),
    surfaceContainer = Color(0xFFF7F9F7),
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFEDF2EE),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF86D08F),
    onPrimary = Color(0xFF0C2A12),
    primaryContainer = Color(0xFF254A2C),
    onPrimaryContainer = Color(0xFFD3F0D6),
    inversePrimary = Color(0xFF1F6B2C),
    secondary = Color(0xFF86D08F),
    onSecondary = Color(0xFF0C2A12),
    secondaryContainer = Color(0xFF254A2C),
    onSecondaryContainer = Color(0xFFD3F0D6),
    tertiary = Color(0xFF86D08F),
    onTertiary = Color(0xFF0C2A12),
    tertiaryContainer = Color(0xFF254A2C),
    onTertiaryContainer = Color(0xFFD3F0D6),
    background = Color(0xFF121714),
    onBackground = Color(0xFFECF1ED),
    surface = Color(0xFF121714),
    onSurface = Color(0xFFECF1ED),
    surfaceVariant = Color(0xFF1F2722),
    onSurfaceVariant = Color(0xFFA5B0A9),
    surfaceTint = Color(0xFF121714),
    inverseSurface = Color(0xFFE3E9E5),
    inverseOnSurface = Color(0xFF1B231E),
    error = Color(0xFFFFB4AB),
    outline = Color(0xFF7F8A83),
    outlineVariant = Color(0xFF2E3832),
    surfaceBright = Color(0xFF333D37),
    surfaceDim = Color(0xFF121714),
    surfaceContainerLowest = Color(0xFF0E120F),
    surfaceContainerLow = Color(0xFF1A211D),
    surfaceContainer = Color(0xFF1A211D),
    surfaceContainerHigh = Color(0xFF1F2722),
    surfaceContainerHighest = Color(0xFF1F2722),
)

private val Texts = Typography(
    // the name of the screen
    titleLarge = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold),
    // products and sections
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 14.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
)

/** Digits of the same width, so that prices below each other line up. */
internal val priceStyle = TextStyle(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")

private val Corners = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

/** Follows the phone's light / dark setting. */
@Composable
internal fun KoerbTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, shapes = Corners, typography = Texts, content = content)
}

/** For prices that went down. */
internal val cheaperColor: Color
    @Composable get() = MaterialTheme.colorScheme.primary

internal val priceTagColor: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xFFF3CF3F) else Color(0xFFFFDC4A)

internal val onPriceTagColor = Color(0xFF1C1900)
