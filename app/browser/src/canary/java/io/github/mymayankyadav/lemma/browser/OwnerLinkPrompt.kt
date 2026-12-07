package io.github.mymayankyadav.lemma.browser

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.URI

/** Native confirmation over the current page, preserving the Gecko viewport used to screen the link. */
internal class OwnerLinkPrompt(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        visibility = GONE
        isClickable = true
        val padding = (12 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
        val colors = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        try { setBackgroundColor(colors.getColor(0, Color.WHITE)) } finally { colors.recycle() }
    }

    fun show(address: URI, open: () -> Unit) {
        dismiss()
        addView(TextView(context).apply {
            text = address.toASCIIString()
            textDirection = View.TEXT_DIRECTION_LTR
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        addView(LinearLayout(context).apply {
            addView(Button(context).apply {
                setText(R.string.lemma_browser_open_owner_link)
                isAllCaps = false
                setOnClickListener {
                    dismiss()
                    open()
                }
            })
            addView(Button(context).apply {
                setText(android.R.string.cancel)
                isAllCaps = false
                setOnClickListener { dismiss() }
            })
        })
        visibility = VISIBLE
    }

    fun dismiss() {
        visibility = GONE
        removeAllViews()
    }
}
