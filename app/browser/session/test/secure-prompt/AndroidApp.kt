@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.app

import android.view.View
import android.view.Window
import android.view.WindowManager

class Activity(val line: Boolean) {
    var focus = true
    fun hasWindowFocus() = focus
}

/** The host must protect the window before it can show sensitive information. */
open class Dialog(private val source: Activity) {
    val window: Window? = Window()
    var isShowing = false
    private var callback: (() -> Unit)? = null

    fun setOnDismissListener(dismiss: () -> Unit) { callback = dismiss }

    fun show() {
        check(checkNotNull(window).flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        check(last == null)
        isShowing = true
        last = this
        source.focus = false
    }

    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        last = null
        window?.decorView?.focused = false
        callback?.invoke()
    }

    companion object { var last: Dialog? = null }
}

class AlertDialog(activity: Activity) : Dialog(activity) {
    companion object {
        const val BUTTON_POSITIVE = 1
        const val BUTTON_NEUTRAL = 2
        const val BUTTON_NEGATIVE = 3
    }

    private val buttons = List(3) { View() }
    var messageText = ""
    fun getButton(which: Int) = buttons[which - 1]
    fun setMessage(next: String) { messageText = next }

    class Builder(private val source: Activity) {
        fun setTitle(s: String) = this
        fun setMessage(s: String) = this
        fun setPositiveButton(s: String, none: Any?) = this
        fun setNeutralButton(s: String, none: Any?) = this
        fun setNegativeButton(s: String, none: Any?) = this
        fun create() = AlertDialog(source)
    }
}
