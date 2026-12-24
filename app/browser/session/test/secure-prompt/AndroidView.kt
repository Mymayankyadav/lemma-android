package android.view
open class View {
    var isEnabled = true
    var filterTouchesWhenObscured = false
    var focused = true
    fun hasWindowFocus() = focused
    private var click: (() -> Unit)? = null
    fun setOnClickListener(next: () -> Unit) { click = next }
    fun touch(obscured: Boolean = false) {
        if (isEnabled && (!obscured || !filterTouchesWhenObscured)) click?.invoke()
    }
    fun directly() = checkNotNull(click).invoke()
}
class Window {
    val decorView = View()
    var flags = 0
    fun addFlags(value: Int) { flags = flags or value }
}
class WindowManager { class LayoutParams { companion object { const val FLAG_SECURE = 8192 } } }
