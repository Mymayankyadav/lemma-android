package io.github.mymayankyadav.lemma.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.mymayankyadav.lemma.tokens.LemmaColors
import io.github.mymayankyadav.lemma.tokens.LemmaTokens

enum class AppearanceMode(val value: String) {
    Auto("auto"), Day("day"), Night("night")
}

enum class ColourFamily(val value: String) {
    Warm("warm"), WarmOled("warm-oled"), Catppuccin("catppuccin"), CatppuccinOled("catppuccin-oled")
}

/** The native input to the v7 appearance setting. Contrast is a separate native option. */
data class LemmaAppearance(
    val mode: AppearanceMode = AppearanceMode.Auto,
    val family: ColourFamily = ColourFamily.Warm,
    val highContrast: Boolean = false,
) {
    companion object {
        /** Decode the current ui.mode/family fields or the old lemma.ui theme value. */
        fun fromApp(
            mode: String?,
            family: String?,
            legacyTheme: String? = null,
            highContrast: Boolean = false,
        ): LemmaAppearance {
            val legacy = LemmaPalette.entries.firstOrNull { it.id == legacyTheme }
            val resolvedMode = AppearanceMode.entries.firstOrNull { it.value == mode }
                ?: legacy?.let { if (it.night) AppearanceMode.Night else AppearanceMode.Day }
                ?: when (legacyTheme) {
                    "graph" -> AppearanceMode.Day
                    "graph-night" -> AppearanceMode.Night
                    else -> AppearanceMode.Auto
                }
            val resolvedFamily = ColourFamily.entries.firstOrNull {
                it != ColourFamily.Warm && it.value == family
            } ?: legacy?.family ?: ColourFamily.Warm
            return LemmaAppearance(resolvedMode, resolvedFamily, highContrast)
        }
    }
}

enum class LemmaPalette(
    val id: String,
    internal val family: ColourFamily,
    val night: Boolean,
    private val standard: LemmaColors,
    private val emphasized: LemmaColors,
) {
    WarmPaper(
        "warm-paper", ColourFamily.Warm, false,
        LemmaTokens.warmPaper, LemmaTokens.warmPaperHighContrast,
    ),
    WarmGraphite(
        "warm-graphite", ColourFamily.Warm, true,
        LemmaTokens.warmGraphite, LemmaTokens.warmGraphiteHighContrast,
    ),
    WarmGraphiteOled(
        "warm-graphite-oled", ColourFamily.WarmOled, true,
        LemmaTokens.warmGraphiteOled, LemmaTokens.warmGraphiteOledHighContrast,
    ),
    CatppuccinLatte(
        "catppuccin-latte", ColourFamily.Catppuccin, false,
        LemmaTokens.catppuccinLatte, LemmaTokens.catppuccinLatteHighContrast,
    ),
    CatppuccinLatteDark(
        "catppuccin-latte-dark", ColourFamily.Catppuccin, true,
        LemmaTokens.catppuccinLatteDark, LemmaTokens.catppuccinLatteDarkHighContrast,
    ),
    CatppuccinLatteDarkOled(
        "catppuccin-latte-dark-oled", ColourFamily.CatppuccinOled, true,
        LemmaTokens.catppuccinLatteDarkOled, LemmaTokens.catppuccinLatteDarkOledHighContrast,
    );

    fun colors(highContrast: Boolean): LemmaColors = if (highContrast) emphasized else standard
}

fun LemmaAppearance.resolvePalette(systemNight: Boolean): LemmaPalette {
    val night = when (mode) {
        AppearanceMode.Auto -> systemNight
        AppearanceMode.Day -> false
        AppearanceMode.Night -> true
    }
    val resolvedFamily = when {
        night -> family
        family == ColourFamily.WarmOled -> ColourFamily.Warm
        family == ColourFamily.CatppuccinOled -> ColourFamily.Catppuccin
        else -> family
    }
    return LemmaPalette.entries.first { it.family == resolvedFamily && it.night == night }
}

private val LocalColors = staticCompositionLocalOf<LemmaColors> { error("Missing LemmaTheme") }
private val LocalPalette = staticCompositionLocalOf<LemmaPalette> { error("Missing LemmaTheme") }

object LemmaTheme {
    val colors: LemmaColors
        @Composable get() = LocalColors.current
    val palette: LemmaPalette
        @Composable get() = LocalPalette.current
}

/** A native host supplies the app's current choice. Auto follows Android's configuration. */
@Composable
fun LemmaTheme(appearance: LemmaAppearance, content: @Composable () -> Unit) {
    val palette = appearance.resolvePalette(isSystemInDarkTheme())
    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalColors provides palette.colors(appearance.highContrast),
        content = content,
    )
}
