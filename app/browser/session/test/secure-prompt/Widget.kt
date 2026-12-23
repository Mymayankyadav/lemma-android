@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.widget

import android.app.Activity
import android.view.View

class LinearLayout(activity: Activity) : View() {
    var orientation = 0
    companion object { const val VERTICAL = 1 }

    class LayoutParams(w: Int, h: Int) {
        var topMargin = 0
        companion object {
            const val MATCH_PARENT = -1
            const val WRAP_CONTENT = -2
        }
    }

    val resources = Resources()
    class Resources { val displayMetrics = Metrics() }
    class Metrics { val density = 1f }
    val children = mutableListOf<View>()
    fun addView(view: View, params: LayoutParams? = null) { children.add(view) }
}
