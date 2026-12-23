@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.approvals.look

import android.app.Dialog
import android.content.Context
import android.view.View

class LineSheet(context: Context, title: String, content: View) : Dialog(content) {
    val acceptingInput get() = isShowing
    init { created += this }
    fun dismissImmediately() { dismiss() }
    companion object { val created = mutableListOf<LineSheet>() }
}
