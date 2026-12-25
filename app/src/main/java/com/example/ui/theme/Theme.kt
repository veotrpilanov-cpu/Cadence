package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

enum class ReadingTheme(val label: String) {
    PAPER("Paper"),
    SEPIA("Sepia"),
    NIGHT("Night")
}

data class CadenceExtraColors(
    val activeHighlight: Color,
    val secondaryText: Color,
    val isDark: Boolean,
    val toneCalm: Color,
    val toneWarm: Color,
    val toneTense: Color,
    val toneJoyful: Color,
    val toneMelancholic: Color,
    val toneReflective: Color
) {
    fun colorForEmotion(emotion: String): Color {
        return when (emotion.lowercase()) {
            "calm", "peaceful", "serene", "gentle" -> toneCalm
            "warm", "affectionate", "hopeful", "intimate", "tender" -> toneWarm
            "tense", "urgent", "suspenseful", "dramatic", "intense", "angry", "fearful" -> toneTense
            "joyful", "playful", "excited", "cheerful", "triumphant", "amused" -> toneJoyful
            "melancholic", "sad", "somber", "wistful", "lonely", "grieving" -> toneMelancholic
            else -> toneReflective
        }
    }
}

val LocalCadenceColors = staticCompositionLocalOf {
    CadenceExtraColors(
        activeHighlight = PaperHighlight,
        secondaryText = PaperSecondaryInk,
        isDark = false,
        toneCalm = ToneCalmLight,
        toneWarm = ToneWarmLight,
        toneTense = ToneTenseLight,
        toneJoyful = ToneJoyfulLight,
        toneMelancholic = ToneMelancholicLight,
        toneReflective = ToneReflectiveLight
    )
}

private val PaperColorScheme: ColorScheme = lightColorScheme(
    primary = PaperTerracotta,
    onPrimary = PaperOnPrimary,
    primaryContainer = PaperHighlight,
    onPrimaryContainer = PaperInk,
    secondary = ToneCalmLight,
    onSecondary = Color.White,
    secondaryContainer = PaperSurfaceVariant,
    onSecondaryContainer = PaperInk,
    tertiary = ToneJoyfulLight,
    onTertiary = Color.White,
    background = PaperBackground,
    onBackground = PaperInk,
    surface = PaperSurface,
    onSurface = PaperInk,
    surfaceVariant = PaperSurfaceVariant,
    onSurfaceVariant = PaperSecondaryInk,
    surfaceContainerLowest = PaperBackground,
    surfaceContainerLow = Color(0xFFF6F1E8),
    surfaceContainer = PaperSurface,
    surfaceContainerHigh = Color(0xFFEDE4D6),
    surfaceContainerHighest = PaperSurfaceVariant,
    outline = PaperOutline,
    outlineVariant = Color(0xFFE5DAC9)
)

private val SepiaColorScheme: ColorScheme = lightColorScheme(
    primary = SepiaSienna,
    onPrimary = SepiaOnPrimary,
    primaryContainer = SepiaHighlight,
    onPrimaryContainer = SepiaInk,
    secondary = ToneCalmLight,
    onSecondary = Color.White,
    secondaryContainer = SepiaSurfaceVariant,
    onSecondaryContainer = SepiaInk,
    tertiary = ToneJoyfulLight,
    onTertiary = Color.White,
    background = SepiaBackground,
    onBackground = SepiaInk,
    surface = SepiaSurface,
    onSurface = SepiaInk,
    surfaceVariant = SepiaSurfaceVariant,
    onSurfaceVariant = SepiaSecondaryInk,
    surfaceContainerLowest = SepiaBackground,
    surfaceContainerLow = Color(0xFFEEE0C8),
    surfaceContainer = SepiaSurface,
    surfaceContainerHigh = Color(0xFFE3D1B3),
    surfaceContainerHighest = SepiaSurfaceVariant,
    outline = SepiaOutline,
    outlineVariant = Color(0xFFD8C4A3)
)

private val NightColorScheme: ColorScheme = darkColorScheme(
    primary = NightAmber,
    onPrimary = NightOnPrimary,
    primaryContainer = NightHighlight,
    onPrimaryContainer = NightInk,
    secondary = ToneCalmDark,
    onSecondary = NightBackground,
    secondaryContainer = NightSurfaceVariant,
    onSecondaryContainer = NightInk,
    tertiary = ToneJoyfulDark,
    onTertiary = NightBackground,
    background = NightBackground,
    onBackground = NightInk,
    surface = NightSurface,
    onSurface = NightInk,
    surfaceVariant = NightSurfaceVariant,
    onSurfaceVariant = NightSecondaryInk,
    surfaceContainerLowest = Color(0xFF100E0C),
    surfaceContainerLow = Color(0xFF1B1815),
    surfaceContainer = NightSurface,
    surfaceContainerHigh = Color(0xFF27221D),
    surfaceContainerHighest = NightSurfaceVariant,
    outline = NightOutline,
    outlineVariant = Color(0xFF332C26)
)

private val CadenceShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun CadenceTheme(
    readingTheme: ReadingTheme = ReadingTheme.PAPER,
    content: @Composable () -> Unit
) {
    val (colorScheme, extraColors) = when (readingTheme) {
        ReadingTheme.PAPER -> PaperColorScheme to CadenceExtraColors(
            activeHighlight = PaperHighlight,
            secondaryText = PaperSecondaryInk,
            isDark = false,
            toneCalm = ToneCalmLight,
            toneWarm = ToneWarmLight,
            toneTense = ToneTenseLight,
            toneJoyful = ToneJoyfulLight,
            toneMelancholic = ToneMelancholicLight,
            toneReflective = ToneReflectiveLight
        )
        ReadingTheme.SEPIA -> SepiaColorScheme to CadenceExtraColors(
            activeHighlight = SepiaHighlight,
            secondaryText = SepiaSecondaryInk,
            isDark = false,
            toneCalm = ToneCalmLight,
            toneWarm = ToneWarmLight,
            toneTense = ToneTenseLight,
            toneJoyful = ToneJoyfulLight,
            toneMelancholic = ToneMelancholicLight,
            toneReflective = ToneReflectiveLight
        )
        ReadingTheme.NIGHT -> NightColorScheme to CadenceExtraColors(
            activeHighlight = NightHighlight,
            secondaryText = NightSecondaryInk,
            isDark = true,
            toneCalm = ToneCalmDark,
            toneWarm = ToneWarmDark,
            toneTense = ToneTenseDark,
            toneJoyful = ToneJoyfulDark,
            toneMelancholic = ToneMelancholicDark,
            toneReflective = ToneReflectiveDark
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !extraColors.isDark
            insetsController.isAppearanceLightNavigationBars = !extraColors.isDark
        }
    }

    CompositionLocalProvider(LocalCadenceColors provides extraColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CadenceTypography,
            shapes = CadenceShapes,
            content = content
        )
    }
}
