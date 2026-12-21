package io.github.mymayankyadav.lemma.browser.journey

import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.features.BrowserFeatureContext

/** B52 has neither site signals nor a native resource switcher. Preserve the original browser. */
@Suppress("UNUSED_PARAMETER")
object InstalledJourneySources {
    /** Build-time: this adapter keeps the landed Drive workflow behaviour. */
    const val LEGACY_KIT = true
    @JvmStatic fun install() = Unit
    @JvmStatic fun ready() = false
    internal fun mount(
        activity: BrowserActivity, context: BrowserFeatureContext, root: LinearLayout,
        page: FrameLayout, retired: () -> Unit, covered: (Boolean) -> Unit,
    ): AutoCloseable? = null
}
