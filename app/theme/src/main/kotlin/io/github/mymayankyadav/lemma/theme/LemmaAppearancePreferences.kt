package io.github.mymayankyadav.lemma.theme

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** Binds native screens to the host's persisted app appearance and native contrast choice. */
class LemmaAppearancePreferences(private val preferences: SharedPreferences) {
    fun read(): LemmaAppearance {
        val values = preferences.all
        return LemmaAppearance.fromApp(
            mode = values[MODE] as? String,
            family = values[FAMILY] as? String,
            legacyTheme = values[LEGACY_THEME] as? String,
            highContrast = values[HIGH_CONTRAST] as? Boolean ?: false,
        )
    }

    /** Apply a complete app appearance snapshot on startup and when the app preference changes. */
    fun updateAppChoice(mode: String?, family: String?, legacyTheme: String? = null) {
        preferences.edit()
            .putString(MODE, mode)
            .putString(FAMILY, family)
            .putString(LEGACY_THEME, legacyTheme)
            .apply()
    }

    fun setHighContrast(enabled: Boolean) {
        preferences.edit().putBoolean(HIGH_CONTRAST, enabled).apply()
    }

    fun reset() {
        preferences.edit().remove(MODE).remove(FAMILY).remove(LEGACY_THEME).remove(HIGH_CONTRAST).apply()
    }

    @Composable
    fun asState(): State<LemmaAppearance> {
        val appearance = remember(preferences) { mutableStateOf(read()) }
        DisposableEffect(preferences) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key in APPEARANCE_KEYS) appearance.value = read()
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            appearance.value = read()
            onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return appearance
    }

    private companion object {
        const val MODE = "mode"
        const val FAMILY = "family"
        const val LEGACY_THEME = "theme"
        const val HIGH_CONTRAST = "highContrast"
        val APPEARANCE_KEYS = setOf(MODE, FAMILY, LEGACY_THEME, HIGH_CONTRAST)
    }
}
