@file:Suppress("unused", "UNUSED_PARAMETER", "ClassName", "PackageDirectoryMismatch")
package io.github.mymayankyadav.lemma.browser

import android.content.Context
import java.util.function.BooleanSupplier
import java.util.function.Consumer

class R { class bool { companion object { const val lemma_browser_enabled = 1 } } }
class BuildConfig { companion object { const val NEW_TABS_PRIVATE = false } }
class BrowserActivity
abstract class BrowserEntrance : Context()
class BrowserSearch {
    companion object {
        @JvmStatic fun openAskHandoff(context: Context, text: String?, jpeg: ByteArray?, current: BooleanSupplier?,
            delivered: Consumer<Boolean>?) = Unit
    }
}
