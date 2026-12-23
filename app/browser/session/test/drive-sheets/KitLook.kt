@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell.omnibox

class BrowserChromePreferences(context: android.content.Context) {
    val lineLook get() = line
    companion object { var line = false }
}
