package io.github.mymayankyadav.lemma.browser.session

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.session.V12PaneLook.Role
import org.lemma.browser.approvals.BrowserSurfaceOptions
import org.lemma.browser.approvals.look.LineEdge
import org.lemma.browser.approvals.look.LineFill
import org.lemma.browser.approvals.look.LineFonts
import org.lemma.browser.approvals.look.LineTypes
import org.lemma.browser.approvals.look.LineWords
import org.lemma.browser.core.R
import kotlin.math.roundToInt

/** Retain the platform controls, prompt ownership and secure window. */
internal object LineNative {
    @JvmStatic fun palette(c: Context) = V12PaneLook.Palette(
        LineFill.ground.of(c), LineFill.sheet.of(c), LineFill.tint.of(c),
        LineEdge.fieldEdge.of(c), LineEdge.line.of(c), LineWords.words.of(c), LineWords.quiet.of(c),
        LineWords.grip.of(c), LineFill.button.of(c), LineFill.tint.of(c), LineWords.words.of(c),
        LineWords.buttonWords.of(c))

    @JvmStatic fun type(view: TextView, role: Role) {
        val style = when (role) {
            Role.HEADING -> LineTypes.sheet
            Role.STATUS, Role.LABEL -> LineTypes.section
            Role.PRIMARY, Role.TONAL, Role.OUTLINE -> LineTypes.button
            Role.MUTED -> LineTypes.second
            else -> LineTypes.read
        }
        view.typeface = LineFonts(view.context, R.font.line_anek_latin, R.font.line_stix_two,
            R.font.line_stix_two_italic).of(style)
        view.textSize = style.size
        view.letterSpacing = style.spacing / style.size
    }

    fun available(c: Context) = BrowserSurfaceOptions.from(c).line

    fun historyRow(text: TextView) {
        if (!available(text.context)) return
        type(text, Role.BODY)
        text.setTextColor(LineWords.words.of(text.context))
    }

    fun sheet(context: Context, dialog: Dialog) {
        val window = dialog.window ?: return
        val dp = context.resources.displayMetrics.density
        window.setBackgroundDrawable(GradientDrawable().apply {
            setColor(LineFill.sheet.of(context))
            val radius = dp * 24
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        })
        window.setGravity(Gravity.BOTTOM)
        val width = minOf(context.resources.displayMetrics.widthPixels, (540 * dp).roundToInt())
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun action(button: Button, primary: Boolean) {
        val c = button.context
        val scale = c.resources.displayMetrics.density
        type(button, if (primary) Role.PRIMARY else Role.TONAL)
        button.isAllCaps = false
        button.isSingleLine = false
        button.minHeight = (52 * scale).roundToInt()
        button.background = GradientDrawable().apply {
            cornerRadius = 26 * scale
            setColor((if (primary) LineFill.button else LineFill.tint).of(c))
        }
        button.setTextColor((if (primary) LineWords.buttonWords else LineWords.words).of(c))
    }
}
