@file:Suppress("PackageDirectoryMismatch")
package android.view

open class View {
    var parent: Any? = null
    var importantForAutofill = 0

    companion object {
        const val IMPORTANT_FOR_AUTOFILL_YES = 1
        const val IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS = 8
    }
}

open class ViewGroup : View() {
    fun removeView(view: View) { view.parent = null }
}
