@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package android.view.accessibility

import android.os.Bundle

/** What a screen reader calls. Android's own class does nothing on the host. */
open class AccessibilityNodeProvider {
    open fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? = null
    open fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean = false
    open fun findAccessibilityNodeInfosByText(text: String, virtualViewId: Int): List<AccessibilityNodeInfo>? = null
    open fun findFocus(focus: Int): AccessibilityNodeInfo? = null
    open fun addExtraDataToAccessibilityNodeInfo(
        virtualViewId: Int, info: AccessibilityNodeInfo, extraDataKey: String, arguments: Bundle?,
    ) {}
}
