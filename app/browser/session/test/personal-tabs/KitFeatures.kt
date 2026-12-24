@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package org.lemma.browser.shell.features

import android.content.Context
import org.lemma.browser.shell.webAddress
import org.mozilla.geckoview.MediaSession

internal fun geckoWebAddress(location: String) = webAddress(location)
object MediaPlaybackService { fun clear(session: MediaSession) {} }
class BrowserMedia(context: Context) : MediaSession.Delegate { fun close() {} }
