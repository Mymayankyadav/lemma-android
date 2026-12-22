@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell.omnibox

import android.app.Activity

class BrowserChromePreferences(activity: Activity) {
    val privateByDefault get() = newTabsPrivate
    companion object { var newTabsPrivate = true }
}
