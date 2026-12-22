@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.widget

import android.content.Context
import android.view.View

open class TextView(var text: String) : View()
class Button(text: String, val press: () -> Unit) : TextView(text)

class LinearLayout(context: Context) : View() {
    val children = mutableListOf<View>()
    var orientation = 0
    fun addView(view: View) { children += view }
    fun removeAllViews() = children.clear()
    /** Every button below this view. One that is held here can still be pressed after it is removed, as a queued tap can. */
    fun buttons(): List<Button> = children.flatMap { if (it is LinearLayout) it.buttons() else listOfNotNull(it as? Button) }

    companion object { const val VERTICAL = 1 }
}
