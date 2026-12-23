@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.app

import android.content.Context
import android.view.View
import android.view.Window

open class Activity : Context()

/** A shown dialog takes the window focus at once. After it closes, the browser window gets the focus back only later. */
open class Dialog(content: View) {
    val window: Window? = Window(content)
    var isShowing = false
        private set
    fun show() { isShowing = true; window?.decorView?.focused = true; browserFocused = false }
    fun dismiss() { isShowing = false; window?.decorView?.focused = false }

    companion object { var browserFocused = true }
}
