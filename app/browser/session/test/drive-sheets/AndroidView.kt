@file:Suppress("PackageDirectoryMismatch")
package android.view

open class View {
    var focused = false
    val isAttachedToWindow = false
    fun hasWindowFocus() = focused
}

class Window(val decorView: View)
