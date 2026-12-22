@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell

import android.app.Activity
import android.content.ComponentName

/** The Kit's windows run in the Private process. Here only their place in Android's tasks counts. */
open class PrivateTabsActivity : Activity() {
    companion object { fun open(activity: Activity, url: String, personalHost: ComponentName?) = Unit }
}

class PrivateWindowActivity : PrivateTabsActivity()
