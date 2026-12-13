package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.approvals.LemmaTokens

/**
 * A34 · the Drive seat (the kit's setup sheet, band and stopped screens) drawn on the v12 tokens when the v12 look is
 * on (frames native-drive-*), as the kit draws its own LemmaColors surfaces: page, surface and sunken fills, hairline
 * and border edges, text, muted and tertiary ink, the accent for actions and links and its soft tint for selection,
 * and the status colours. With the look off the seat keeps the warm palettes it had.
 */
object V12DriveColors {
    private fun argb(color: Int): Long = color.toLong() and 0xFFFFFFFFL

    /** Spec section 1 status tokens (assets-v12 v12.css), the ones [V12PaneLook.Palette] does not carry. */
    private const val DAY_SUCCESS = 0xFF3C744A.toInt()
    private const val DAY_WARNING = 0xFF935F04.toInt()
    private const val DAY_DANGER = 0xFFB83A2E.toInt()
    private const val NIGHT_SUCCESS = 0xFF8BAF78.toInt()
    private const val NIGHT_WARNING = 0xFFE0A84F.toInt()
    private const val NIGHT_DANGER = 0xFFF28570.toInt()

    @JvmStatic
    fun forLook(v12Look: Boolean, night: Boolean): LemmaColors {
        val base = if (night) LemmaTokens.warmGraphite else LemmaTokens.warmPaper
        return if (v12Look) v12(base, night) else base
    }

    @JvmStatic
    fun v12(base: LemmaColors, night: Boolean): LemmaColors {
        val p = if (night) V12PaneLook.NIGHT else V12PaneLook.DAY
        return base.copy(
            surfacePage = argb(p.page()),
            surfaceSunken = argb(p.sunken()),
            surfaceRaised = argb(p.surface()),
            surfaceOverlay = argb(p.surface()),
            surfaceTrack = argb(p.sunken()),
            surfaceLifted = argb(p.surface()),
            surfaceMuted = argb(p.sunken()),
            borderSubtle = argb(p.hairline()),
            borderDefault = argb(p.border()),
            borderStrong = argb(p.border()),
            textPrimary = argb(p.text()),
            textSecondary = argb(p.muted()),
            textTertiary = argb(p.tertiary()),
            textOnAction = argb(p.onAccent()),
            actionBg = argb(p.accent()),
            selectionSubtle = argb(p.accentSoft()),
            selectionFg = argb(p.accentInk()),
            focusRing = argb(p.accent()),
            linkFg = argb(p.accent()),
            statusSuccess = argb(if (night) NIGHT_SUCCESS else DAY_SUCCESS),
            statusWarning = argb(if (night) NIGHT_WARNING else DAY_WARNING),
            statusDanger = argb(if (night) NIGHT_DANGER else DAY_DANGER),
        )
    }
}
