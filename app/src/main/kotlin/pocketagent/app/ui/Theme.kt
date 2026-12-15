package pocketagent.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pocketagent.app.data.ThemeChoice

/** Colours the Material scheme has no name for. */
@Immutable
data class Extra(val added: Color, val addedBack: Color, val removed: Color, val removedBack: Color, val keyword: Color, val string: Color, val comment: Color, val number: Color, val warn: Color)

private val darkExtra = Extra(Color(0xFF9BD8A0), Color(0x2638A34A), Color(0xFFF0A3A0), Color(0x26D6453D), Color(0xFFC6B6F5), Color(0xFFB8E986), Color(0xFF7E857C), Color(0xFFF2C185), Color(0xFFF2C185))
private val lightExtra = Extra(Color(0xFF1E6B30), Color(0x1F2E9E48), Color(0xFFA32A24), Color(0x1FD6453D), Color(0xFF6440B8), Color(0xFF3F6B12), Color(0xFF757B73), Color(0xFF96570B), Color(0xFF8A5200))

private val dark = darkColorScheme(
    primary = Color(0xFFB8E986), onPrimary = Color(0xFF17260A), primaryContainer = Color(0xFF2B3A1C), onPrimaryContainer = Color(0xFFD5F5B2),
    secondary = Color(0xFFC0C8BB), onSecondary = Color(0xFF20251D), secondaryContainer = Color(0xFF2A2E28), onSecondaryContainer = Color(0xFFDDE4D8),
    background = Color(0xFF121312), onBackground = Color(0xFFE8EAE5), surface = Color(0xFF121312), onSurface = Color(0xFFE8EAE5),
    surfaceVariant = Color(0xFF232622), onSurfaceVariant = Color(0xFFA6ADA2), outline = Color(0xFF6E756B), outlineVariant = Color(0xFF2E322C),
    surfaceContainerLowest = Color(0xFF0C0D0C), surfaceContainerLow = Color(0xFF171917), surfaceContainer = Color(0xFF1B1D1A),
    surfaceContainerHigh = Color(0xFF222521), surfaceContainerHighest = Color(0xFF2A2D28),
    error = Color(0xFFF0A3A0), onError = Color(0xFF410E0B), errorContainer = Color(0xFF45201E), onErrorContainer = Color(0xFFFFDAD7),
)
private val light = lightColorScheme(
    primary = Color(0xFF3F6B12), onPrimary = Color.White, primaryContainer = Color(0xFFDDF0C8), onPrimaryContainer = Color(0xFF182B04),
    secondary = Color(0xFF555C51), onSecondary = Color.White, secondaryContainer = Color(0xFFE5E8E0), onSecondaryContainer = Color(0xFF1B1F18),
    background = Color(0xFFF7F7F4), onBackground = Color(0xFF1A1C19), surface = Color(0xFFF7F7F4), onSurface = Color(0xFF1A1C19),
    surfaceVariant = Color(0xFFE6E8E1), onSurfaceVariant = Color(0xFF5A6056), outline = Color(0xFF7B8277), outlineVariant = Color(0xFFDADDD4),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF2F3EE), surfaceContainer = Color(0xFFEDEEE9),
    surfaceContainerHigh = Color(0xFFE7E9E2), surfaceContainerHighest = Color(0xFFE0E3DB),
    error = Color(0xFFA32A24), onError = Color.White, errorContainer = Color(0xFFFBE0DD), onErrorContainer = Color(0xFF410E0B),
)

val Mono = FontFamily.Monospace
private val LocalExtra = staticCompositionLocalOf { darkExtra }
val extra @Composable get() = LocalExtra.current

private val type = Typography(
    headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun PocketTheme(choice: ThemeChoice, content: @Composable () -> Unit) {
    val isDark = when (choice) { ThemeChoice.System -> isSystemInDarkTheme(); ThemeChoice.Dark -> true; ThemeChoice.Light -> false }
    CompositionLocalProvider(LocalExtra provides if (isDark) darkExtra else lightExtra) {
        MaterialTheme(
            colorScheme = if (isDark) dark else light, typography = type,
            shapes = Shapes(small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(22.dp)),
            content = content,
        )
    }
}
