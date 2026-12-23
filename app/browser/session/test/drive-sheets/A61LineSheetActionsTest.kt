package org.lemma.browser.shell.companion.drive

import android.view.WindowManager
import org.lemma.browser.approvals.look.LineSheet
import org.lemma.browser.shell.omnibox.BrowserChromePreferences

/** The same six queued-tap checks with the real Line task sheet wiring and stand-in views. */
object A61LineSheetActionsTest {
    @JvmStatic fun main(args: Array<String>) {
        BrowserChromePreferences.line = true
        try {
            A51SheetActionsTest.main(args)
            check(LineSheet.created.size == 6)
            for (sheet in LineSheet.created) {
                check(checkNotNull(sheet.window).flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        } finally {
            BrowserChromePreferences.line = false
            LineSheet.created.clear()
        }
        println("A61_LINE_SHEET_ACTIONS_PASS")
    }
}
