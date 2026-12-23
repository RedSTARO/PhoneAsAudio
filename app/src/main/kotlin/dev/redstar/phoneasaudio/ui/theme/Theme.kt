package dev.redstar.phoneasaudio.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF5037C8), onPrimary = Color.White,
    primaryContainer = Color(0xFFE4DFFF), onPrimaryContainer = Color(0xFF24145F),
    secondary = Color(0xFF544A82), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCD5FA), onSecondaryContainer = Color(0xFF2C2157),
    tertiary = Color(0xFF9B4126), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFC7AA), onTertiaryContainer = Color(0xFF632408),
    surface = Color(0xFFF7F6FD), onSurface = Color(0xFF1D1A29),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF3F1FA),
    surfaceContainer = Color(0xFFEDEBF6), surfaceContainerHigh = Color(0xFFE8E5F2),
    surfaceContainerHighest = Color(0xFFDFDBED), onSurfaceVariant = Color(0xFF545062),
    outline = Color(0xFF767084), outlineVariant = Color(0xFFCDC8DB),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFC4B6FF), onPrimary = Color(0xFF281062),
    primaryContainer = Color(0xFF352966), onPrimaryContainer = Color(0xFFECE4FF),
    secondary = Color(0xFFC9BEFB), onSecondary = Color(0xFF32285B),
    secondaryContainer = Color(0xFF4D427E), onSecondaryContainer = Color(0xFFE6DFFF),
    tertiary = Color(0xFFFFB692), onTertiary = Color(0xFF572307),
    tertiaryContainer = Color(0xFF783619), onTertiaryContainer = Color(0xFFFFDCC9),
    surface = Color(0xFF13111D), onSurface = Color(0xFFF3EFFC),
    surfaceContainerLowest = Color(0xFF211E30), surfaceContainerLow = Color(0xFF1C1928),
    surfaceContainer = Color(0xFF272336), surfaceContainerHigh = Color(0xFF312D40),
    surfaceContainerHighest = Color(0xFF423C53), onSurfaceVariant = Color(0xFFCEC8DE),
    outline = Color(0xFF9992AA), outlineVariant = Color(0xFF524D62),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PhoneAsAudioTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = if (dark) Dark else Light,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
