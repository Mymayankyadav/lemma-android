package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.approvals.LemmaTokens

/**
 * A34 · the v12 tokens the Drive seat takes (frames native-drive-*), as ARGB longs. Plain data, so a unit test can
 * check it without the kit: page, surface and sunken fills, hairline and border edges, text, muted and tertiary ink,
 * the accent for actions and links and its soft tint for selection, and the status colours (assets-v12 v12.css).
 */
data class V12DriveSpec(
    val page: Long, val surface: Long, val sunken: Long, val hairline: Long, val border: Long,
    val text: Long, val muted: Long, val tertiary: Long, val accent: Long, val accentSoft: Long,
    val accentInk: Long, val onAccent: Long, val success: Long, val warning: Long, val danger: Long,
) {
    companion object {
        @JvmField val DAY = V12DriveSpec(0xFFFAF9F5, 0xFFFFFFFF, 0xFFF0EEE6, 0xFFE3E0D7, 0xFFD4D1C9, 0xFF141413,
            0xFF5E5D59, 0xFF6C6B66, 0xFFA8476D, 0xFFF3E4E8, 0xFF7E3150, 0xFFFFFFFF, 0xFF3C744A, 0xFF935F04, 0xFFB83A2E)
        @JvmField val NIGHT = V12DriveSpec(0xFF262624, 0xFF30302E, 0xFF1F1E1D, 0xFF3D3D3A, 0xFF50504D, 0xFFFAF9F5,
            0xFFC2C0B6, 0xFF9C9A92, 0xFFD885A2, 0xFF443138, 0xFFF2B8CB, 0xFF141413, 0xFF8BAF78, 0xFFE0A84F, 0xFFF28570)

        /** The v12 tokens for this look, or null when the look is off and the seat keeps its warm palettes. */
        @JvmStatic
        fun forLook(v12Look: Boolean, night: Boolean): V12DriveSpec? =
            if (!v12Look) null else if (night) NIGHT else DAY
    }
}

object V12DriveColors {
    fun forWindow(v12: Boolean, line: Boolean, night: Boolean): LemmaColors {
        val original = forLook(v12, night)
        if (!v12 || !line) return original
        return org.lemma.browser.approvals.LemmaTokens.v8Palette(
            org.lemma.browser.approvals.BrowserSurfaceTheme.SYSTEM, night)
    }

    /** The seat's palette: the v12 tokens with the v12 look on, the warm paper or graphite otherwise. */
    @JvmStatic
    fun forLook(v12Look: Boolean, night: Boolean): LemmaColors {
        val base = if (night) LemmaTokens.warmGraphite else LemmaTokens.warmPaper
        val spec = V12DriveSpec.forLook(v12Look, night) ?: return base
        return base.copy(
            surfacePage = spec.page,
            surfaceSunken = spec.sunken,
            surfaceRaised = spec.surface,
            surfaceOverlay = spec.surface,
            surfaceTrack = spec.sunken,
            surfaceLifted = spec.surface,
            surfaceMuted = spec.sunken,
            borderSubtle = spec.hairline,
            borderDefault = spec.border,
            borderStrong = spec.border,
            textPrimary = spec.text,
            textSecondary = spec.muted,
            textTertiary = spec.tertiary,
            textOnAction = spec.onAccent,
            actionBg = spec.accent,
            selectionSubtle = spec.accentSoft,
            selectionFg = spec.accentInk,
            focusRing = spec.accent,
            linkFg = spec.accent,
            statusSuccess = spec.success,
            statusWarning = spec.warning,
            statusDanger = spec.danger,
        )
    }
}
