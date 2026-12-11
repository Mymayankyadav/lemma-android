package io.github.mymayankyadav.lemma.browser.features

import org.lemma.browser.shell.media.MediaSaveAttachment
import org.lemma.browser.shell.media.MediaSaveHooks

internal fun installMediaAndProvenance(c: BrowserFeatureContext): AutoCloseable {
    val media = MediaSaveAttachment(c.activity, c.shell, MediaSaveHooks())
    c.mediaForeground = media::setForeground
    // B37 needs a Personal audit destination and live publisher rules for both reads and uploads.
    // The installed Drive/Watch binding owns its audit and verified policy only inside an approved session.
    return AutoCloseable {
        c.mediaForeground = null
        media.close()
    }
}
