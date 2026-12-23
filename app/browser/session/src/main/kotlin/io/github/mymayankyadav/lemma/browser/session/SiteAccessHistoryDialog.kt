package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Dialog
import android.text.format.DateFormat
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteAccessAudit.PendingRow
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*
import java.util.Date
import java.util.concurrent.CompletableFuture

/** Local site access events include requests and decisions made before a Core request exists. */
internal class SiteAccessHistoryDialog(
    private val activity: Activity,
    private val current: () -> Boolean,
    private val history: (limit: Int, beforeId: Long) -> CompletableFuture<List<PendingRow>>,
) : Dialog(activity) {
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (20 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
    }
    private val more = Button(activity).apply {
        text = "Load earlier entries"
        setOnClickListener { load() }
    }
    private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val state = TextView(activity)
    private var before = 0L

    init {
        setTitle("What it saw")
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val scroll = ScrollView(activity).apply {
            addView(body)
            isFillViewport = false
        }
        body.addView(rows)
        body.addView(state)
        body.addView(more)
        body.addView(Button(activity).apply {
            text = "Close"
            setOnClickListener { dismiss() }
        })
        setContentView(scroll)
        setOnShowListener {
            if (LineNative.available(activity)) {
                LineNative.sheet(activity, this)
                LineNative.historyRow(state)
                LineNative.action(more, true)
                LineNative.action(body.getChildAt(body.childCount - 1) as Button, false)
            }
            load()
        }
    }

    private fun load() {
        more.isEnabled = false
        state.text = "Loading site access history"
        history(PAGE_SIZE, before).whenComplete { page, failure ->
            activity.runOnUiThread {
                if (!isShowing || activity.isDestroyed) return@runOnUiThread
                if (!current()) {
                    dismiss()
                    return@runOnUiThread
                }
                if (failure != null) {
                    state.text = "Site access history is unavailable"
                    more.isEnabled = true
                    return@runOnUiThread
                }
                if (before == 0L && page.isEmpty()) state.text = "No site access activity yet" else state.text = ""
                for (entry in page) {
                    rows.addView(TextView(activity).apply {
                        text = describe(entry.row())
                        LineNative.historyRow(this)
                        val padding = (8 * resources.displayMetrics.density).toInt()
                        setPadding(0, padding, 0, padding)
                    })
                }
                page.lastOrNull()?.let { before = it.id() }
                more.visibility = if (page.size == PAGE_SIZE) android.view.View.VISIBLE else android.view.View.GONE
                more.isEnabled = true
            }
        }
    }

    private fun describe(row: AuditRow): String {
        val event = when (row.event()) {
            Event.REQUEST -> "Site access requested"
            Event.GRANT -> "Site access granted"
            Event.REFUSAL -> "Site access refused"
            Event.REVOCATION -> "Site access revoked"
            Event.PROVENANCE_READ -> "Photo source read permitted"
            Event.PROVENANCE_UPLOAD -> "Photo upload to Google Lens permitted"
            Event.PROVENANCE_DENIED -> "Photo source lookup denied"
        }
        val time = Date(row.time().toEpochMilli())
        val details = listOfNotNull(
            when (row.level()) {
                Level.READ_ONLY -> "Read only"
                Level.EVERYDAY -> "Everyday"
                Level.TRANSACTION -> "Transactions"
                null -> null
            },
            when (row.duration()) {
                Duration.SESSION -> "This session only"
                Duration.UNTIL_REVOKED -> "Until revoked"
                Duration.INSTALLED -> "While installed"
                null -> null
            },
            when (row.source()) {
                Source.STEP -> "Drive step"
                Source.CHAT -> "Chat"
                Source.PHONE -> "Phone"
                Source.WEB -> "Web"
                Source.IPAD -> "iPad"
                null -> null
            },
            when (row.refusal()) {
                Refusal.DECLINED -> "Declined"
                Refusal.TIMEOUT -> "Timed out"
                Refusal.NEVER_ASK -> "Never ask"
                Refusal.INVALID -> "Unavailable"
                null -> null
            },
        )
        val whenItHappened = DateFormat.getDateFormat(activity).format(time) + " " + DateFormat.getTimeFormat(activity).format(time)
        return (listOfNotNull(event, row.origin()) + details.joinToString(" · ").takeIf { details.isNotEmpty() } +
            whenItHappened).filterNotNull().joinToString("\n")
    }

    private companion object { const val PAGE_SIZE = 40 }
}
