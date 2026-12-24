@file:Suppress("PackageDirectoryMismatch")
package android.view

open class View {
    var focused = false
    val isAttachedToWindow = false
    fun hasWindowFocus() = focused
}

class Window(val decorView: View) {
    var flags = 0
        private set
    fun addFlags(value: Int) { flags = flags or value }
}
