@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell.companion.drive

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Instant

internal fun driveCard(context: Context) = LinearLayout(context)
internal fun LinearLayout.line(value: String, heading: Boolean = false) = TextView(value).also(::addView)
internal fun LinearLayout.control(value: String, run: () -> Unit) = Button(value, run).also(::addView)
internal fun View.retireWhen(unavailable: () -> Boolean) = Unit
internal fun timeLeft(now: Instant, ends: Instant) = "soon"

/** Only the case card is used here. SecurityPreview is the Kit's own. */
internal object SecurityCards {
    fun view(context: Context, event: DriveTaskEvent, host: DriveTaskHost, now: () -> Instant = Instant::now, current: () -> Boolean,
        claim: () -> Boolean, takeOver: (() -> Unit)?, cancel: (() -> Unit)?, keepLocal: (() -> Unit)?): LinearLayout =
        SecurityPreview.view(context, (event as DriveTaskEvent.SecurityCase).preview, host, now, current, claim, keepLocal)
}

internal fun DriveParticipant.roleTitle(context: Context, assistant: org.lemma.browser.approvals.look.Assistant) =
    RolePicker.label(this)
