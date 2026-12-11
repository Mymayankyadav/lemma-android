package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.shell.companion.CompanionAttachment
import org.lemma.browser.shell.companion.CompanionEvent
import java.util.concurrent.CompletableFuture

/** Main-thread delivery. Never start the next effect before the Kit answers for this index. */
internal class CompanionLiveDelivery {
    private var observer: ((CompanionEvent) -> Unit)? = null
    private var group: String? = null
    private var tab: String? = null
    private var attachment: CompanionAttachment? = null
    private var cancelBatch: (() -> Unit)? = null

    fun observe(receive: (CompanionEvent) -> Unit) {
        check(observer == null)
        observer = receive
        attachment?.let { receive(CompanionEvent.Attachment(checkNotNull(group), it)) }
    }

    fun unobserve() { observer = null }

    fun confirmed(group: String, tab: String, value: CompanionAttachment) {
        check(attachment == null)
        this.group = group
        this.tab = tab
        attachment = value
        observer?.invoke(CompanionEvent.Attachment(group, value))
    }

    fun matches(group: String, value: CompanionAttachment) = this.group == group && attachment == value

    fun end() {
        val previous = attachment ?: return
        val previousGroup = checkNotNull(group)
        attachment = null
        group = null
        tab = null
        cancelBatch?.invoke()
        observer?.invoke(CompanionEvent.Attachment(previousGroup, null, previous))
    }

    private fun refusedViewStep() = Outcome("refused", JSONObject().put("kind", "steps").put("results",
        JSONArray().put(JSONObject().put("step_index", 0).put("outcome", "refused"))))

    fun execute(steps: JSONArray, live: () -> Boolean, audit: (String, Boolean) -> Unit,
                scheduleExpiry: (Runnable) -> AutoCloseable): CompletableFuture<Outcome> {
        val sink = observer
        val bound = attachment
        val route = group
        val tabId = tab
        if (sink == null || bound == null || route == null || tabId == null || cancelBatch != null ||
            steps.length() !in 1..5) {
            return try {
                audit("RESULT", false)
                CompletableFuture.completedFuture(refusedViewStep())
            } catch (failure: Exception) {
                CompletableFuture<Outcome>().apply { completeExceptionally(failure) }
            }
        }
        val answer = CompletableFuture<Outcome>()
        val rows = JSONArray()
        fun finish(status: String) {
            answer.complete(Outcome(status, JSONObject().put("kind", "steps").put("results", rows)))
        }
        fun refuse(index: Int, secure: Boolean = false) {
            if (answer.isDone || index != rows.length()) return
            try { audit("RESULT", false) } catch (failure: Exception) {
                answer.completeExceptionally(failure)
                return
            }
            rows.put(JSONObject().put("step_index", index).put("outcome", "refused").also {
                if (secure) it.put("code", "secure_field")
            })
            finish("refused")
        }
        fun permitted() = attachment === bound && observer === sink && live()
        fun dispatch() {
            val index = rows.length()
            if (answer.isDone) return
            try {
                if (!permitted()) { refuse(index); return }
                val step = steps.getJSONObject(index)
                val wire = step.toString()
                audit("ATTEMPT", false)
                if (!permitted()) { refuse(index); return }
                fun record(result: String) {
                    if (answer.isDone || index != rows.length()) return
                    val applied = result == "applied" && permitted()
                    if (!applied) { refuse(index, result == "refused:secure_field"); return }
                    try { audit("RESULT", true) } catch (failure: Exception) {
                        answer.completeExceptionally(failure)
                        return
                    }
                    rows.put(JSONObject().put("step_index", index).put("outcome", "applied"))
                    if (rows.length() == steps.length()) finish("done") else dispatch()
                }
                if (step.getString("kind") == "say") {
                    sink(CompanionEvent.Say(route, bound.sessionId, null, wire))
                    record("applied")
                } else {
                    sink(CompanionEvent.ViewStep(route, tabId, bound.sessionId, bound.version, wire, ::record))
                }
            } catch (_: Exception) {
                refuse(index)
            }
        }
        val retire = { refuse(rows.length()) }
        cancelBatch = retire
        val timer = scheduleExpiry(Runnable(retire))
        answer.whenComplete { _, _ ->
            timer.close()
            if (cancelBatch === retire) cancelBatch = null
        }
        dispatch()
        return answer
    }
}
