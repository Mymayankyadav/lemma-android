@file:Suppress("PackageDirectoryMismatch")
package org.lemma.browser.shell

import android.content.Context

/** The Private window fixes the setting for its lifetime. */
abstract class PrivateTabsActivity : Context() {
    internal var launchLineLook: Boolean? = null
    internal var launchLook: Boolean? = null
    internal var launchPrivateByDefault: Boolean? = null
}
