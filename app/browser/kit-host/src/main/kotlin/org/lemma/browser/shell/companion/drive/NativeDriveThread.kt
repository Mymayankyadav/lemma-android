package org.lemma.browser.shell.companion.drive

import android.content.Context
import android.widget.FrameLayout
import java.time.Instant

/** Same kit thread while the guarded seat has parked the Personal shell. */
class NativeDriveThread(
    context: Context, host: DriveTaskCompanionHost, available: () -> Boolean, close: () -> Unit,
) : FrameLayout(context) {
    private val pane = DriveTaskPane(context, host, available, close = close, stop = host.stopTask)

    init {
        isSaveFromParentEnabled = false
        addView(pane)
    }

    fun render(snapshot: DriveTaskSnapshot) = pane.render(snapshot, Instant.now())
    fun clear() = pane.clear()
}
