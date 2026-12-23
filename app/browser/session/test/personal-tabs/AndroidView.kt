@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package android.view

import android.content.Context
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeProvider
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

open class View(val context: Context = Context()) {
    var parent: Any? = null
    var importantForAutofill = 0
    val isAttachedToWindow = true
    val windowToken: Any? = null
    val isShown = true
    val width = 0
    val height = 0
    fun hasFocus() = false
    fun hasWindowFocus() = true
    fun getLocationInWindow(place: IntArray) {}
    open fun dispatchTouchEvent(event: MotionEvent): Boolean = true
    open fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = true
    open fun dispatchKeyEvent(event: KeyEvent): Boolean = true
    open fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean = false
    open fun autofill(values: SparseArray<AutofillValue>) {}
    open fun onDragEvent(event: DragEvent): Boolean = false
    open fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? = null
    open fun onWindowFocusChanged(hasWindowFocus: Boolean) {}
    open fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = null

    companion object {
        const val IMPORTANT_FOR_AUTOFILL_YES = 1
        const val IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS = 8
    }
}

open class ViewGroup : View() {
    fun removeView(view: View) { view.parent = null }
}

class DragEvent(val action: Int) { companion object { const val ACTION_DROP = 3 } }

class KeyEvent(val action: Int = ACTION_DOWN) { companion object { const val ACTION_DOWN = 0 } }

class Window(var callback: Callback?) {
    interface Callback {
        fun dispatchTouchEvent(event: MotionEvent) = true
        fun dispatchGenericMotionEvent(event: MotionEvent) = true
        fun dispatchKeyEvent(event: KeyEvent) = true
        fun onWindowFocusChanged(hasFocus: Boolean) {}
    }
    val decorView = View()
}

class MotionEvent(val actionMasked: Int, val x: Float, val y: Float, val downTime: Long, val eventTime: Long) {
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_SCROLL = 8
        const val ACTION_BUTTON_PRESS = 11
    }
}

class ViewConfiguration {
    val scaledTouchSlop = 8
    val scaledDoubleTapSlop = 100

    companion object {
        @JvmStatic fun get(context: Context) = ViewConfiguration()
        @JvmStatic fun getLongPressTimeout() = 400
    }
}
