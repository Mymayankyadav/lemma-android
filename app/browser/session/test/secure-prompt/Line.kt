@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.approvals.look

import android.app.Activity
import android.app.Dialog
import android.view.View

class Label(var text: String) : View()
class Action(val words: String) : View()
object LineTypes {
    val second = 1
    val read = 2
}
object LineWords { val quiet = 3 }
fun Activity.lineWords(text: String, style: Int, color: Int = 0) = Label(text)
object LineRows { fun fact(a: Activity, k: String, v: String) = Label("$k $v") }
object LineButtons {
    enum class Style { MAIN, SECOND, NOTE }
    fun button(a: Activity, s: String, style: Style = Style.MAIN, press: () -> Unit): View =
        Action(s).apply { setOnClickListener(press) }
}

class LineSheet(a: Activity, val title: String, val content: View) : Dialog(a) {
    var acceptingInput = true
    fun dismissImmediately() {
        acceptingInput = false
        dismiss()
    }
}
