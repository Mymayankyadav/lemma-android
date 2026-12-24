package org.lemma.browser.guard

import java.net.URI
import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.GuardLease
import org.lemma.browser.agent.openApproved
import org.lemma.browser.agent.staysInDocument
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest

/** An approved `go` gets one load of its exact address. Run the installed Kit's own ticket, policy and load order. */
object A51ApprovedGoTest {
    private val page = URI("https://shop.example.org/start?from=home#top")
    private val address = URI("https://shop.example.org/trails")

    @JvmStatic fun main(args: Array<String>) {
        rules()
        ticket()
        authority()
        addresses(JSONArray(java.io.File(args.single()).readText()))
        loads()
        println("A51_APPROVED_GO_PASS")
    }

    private fun rules() {
        val general = origin("https://shop.example.org")
        val other = origin("https://other.example.org")
        val asks = origin("https://bank.example.org")
        val stranger = origin("https://stranger.example.org")
        val bundled = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml"))
            .bufferedReader().use { it.readText() }
        val defaults = RuleDefaults.parse(bundled.replace("  https://general.fixture.invalid: general",
            "  ${general.value}: general\n  ${other.value}: general\n  ${asks.value}: transaction"))
        val engine = RuleEngine(defaults, passkeyEnabled = true)
        var watching = true
        var readable = setOf(general, other, asks)
        fun request(origin: Origin, action: ActionClass) =
            RuleRequest("owner", "phone", "drive", defaults.revision, origin, action, Preset.STANDARD)
        InstalledRuleEvaluation.bind(engine, { rules, request, site, session, relaxation, _ ->
            // The bundled table asks before it reads a transaction site. The owner allowed that read in setup.
            if (request.action == ActionClass.READ) org.lemma.browser.rules.Decision.SESSION_ONLY
            else rules.evaluate(request, site, session, relaxation)
        }, { false }, { watching })
        val policy = DrivePolicy(engine, request(general, ActionClass.READ))
        fun step(from: Origin, to: Origin) = policy.allowsStepOpen(from.value, to.value)
        check(!step(general, general)) { "Site access is off" }
        InstalledRuleEvaluation.bindOriginInputs(engine) { origin, action ->
            if (origin == stranger) null else DriveRuleInputs(request(origin, action), approvedInSetup = origin in readable)
        }
        check(step(general, general) && step(general, other) && step(other, general))
        check(!step(general, stranger) && !step(stranger, general)) { "A site without rules" }
        // StepRunner has the owner's answer before it asks for the ticket. The owner's own link has no such answer.
        check(step(asks, asks) && !policy.allowsOwnerOpen(asks.value, general.value))
        check(policy.allowsOwnerOpen(general.value, other.value))
        readable = setOf(general)
        check(step(general, general) && !step(general, other)) { "A site that Setup did not approve for reading" }
        watching = false
        check(!step(general, general)) { "The owner looked away" }
        InstalledRuleEvaluation.unbind(engine)
    }

    private fun request(changes: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
        .put("method", "GET").put("source", "tab").put("initiator", JSONObject.NULL)
        .put("destination", "https://shop.example.org")
        .put("ownerOpen", JSONObject().put("tabId", 7).put("address", address.toString())).apply(changes)

    private fun go(current: (String, String) -> Boolean = { _, _ -> true }) = checkNotNull(DirectOpen.step(7, page, address, current))

    private fun ticket() {
        val refused = mapOf<String, JSONObject.() -> Unit>(
            "another address" to { getJSONObject("ownerOpen").put("address", "$address?page=2") },
            "another tab" to { getJSONObject("ownerOpen").put("tabId", 8) },
            "no tab" to { getJSONObject("ownerOpen").remove("tabId") },
            "a write" to { put("method", "POST") },
            "a worker" to { put("source", "no-tab") },
            "a request from a page" to { put("initiator", "https://shop.example.org") },
            "another site" to { put("destination", "https://other.example.org") },
            "no proof" to { remove("ownerOpen") },
        )
        for ((name, change) in refused) {
            val open = go()
            check(!open.take("r1", request(change))) { name }
            // A refused request does not spend the ticket.
            check(open.take("r2", request())) { "after $name" }
            check(!open.holds("r2", request(change))) { "$name after the hold" }
        }
        val open = go()
        check(!open.holds("r1", request()) && open.take("r1", request()) && open.holds("r1", request()))
        check(!open.take("r1", request()) && !open.take("r2", request()) && !open.holds("r2", request()))
        check(!open.released && open.release() && open.released)
        check(!open.release() && !open.holds("r1", request()) && !open.take("r3", request())) { "a second load" }
        check(open.reason == "approved-step" && open.from == "https://shop.example.org")
    }

    private fun authority() {
        var allowed = false
        val open = go { from, to -> allowed && from == "https://shop.example.org" && to == from }
        check(!open.live() && !open.take("r1", request()))
        allowed = true
        check(open.take("r1", request()))
        allowed = false
        check(!open.holds("r1", request()) && !open.release() && !open.released) { "stopped before the release" }
        check(!go { _, _ -> error("The rules cannot be read") }.live())
    }

    private fun addresses(spellings: JSONArray) {
        check(spellings.length() > 5)
        for (index in 0 until spellings.length()) {
            val entry = spellings.getJSONObject(index)
            val open = checkNotNull(DirectOpen.step(0, page, URI(entry.getString("go"))) { _, _ -> true })
            check(open.address == entry.getString("sent")) { "${open.address} is not ${entry.getString("sent")}" }
        }
        for (address in listOf("http://shop.example.org/", "https://owner@shop.example.org/", "https://shop.example.org/#menu",
            "about:blank", "https:///trails", "data:text/html,x")) {
            check(DirectOpen.step(7, page, URI(address)) { _, _ -> true } == null) { address }
            if ('#' !in address) check(DirectOpen.step(7, URI(address), page.resolve("/")) { _, _ -> true } == null) { "from $address" }
        }
        check(DirectOpen.step(-1, page, address) { _, _ -> true } == null)
        // The owner's own link still needs another site.
        check(DirectOpen.owner(7, page, address) { _, _ -> true } == null)
        check(DirectOpen.owner(7, page, URI("https://other.example.org/a")) { _, _ -> true }?.reason == "owner-open")
        check(URI("${address}#menu").staysInDocument(address) && URI("${address}#menu").staysInDocument(URI("$address#top")))
        check(!address.staysInDocument(address) && !URI("$address?page=2#menu").staysInDocument(address))
    }

    private fun loads() {
        class Run(tab: Int? = 7, granted: Boolean = true, proved: Boolean = true, load: () -> CompletableFuture<Boolean>) {
            val log = mutableListOf<String>()
            val result = openApproved(CompletableFuture.completedFuture(tab), { id ->
                log += "ask $id"
                if (!granted) null else object : GuardLease {
                    override fun finish() = CompletableFuture.completedFuture(proved).also { log += "finish" }
                    override fun cancel() { log += "cancel" }
                }
            }, { log += "load"; load() }, { log += "stop" })
        }
        fun loaded(value: Boolean) = { CompletableFuture.completedFuture(value) }
        fun expect(run: Run, done: Boolean, vararg log: String) =
            check(run.result.join() == done && run.log == log.toList()) { "${run.result} ${run.log}" }
        expect(Run(load = loaded(true)), true, "ask 7", "load", "finish", "cancel")
        expect(Run(tab = null, load = loaded(true)), false)
        expect(Run(granted = false, load = loaded(true)), false, "ask 7")
        expect(Run(load = loaded(false)), false, "ask 7", "load", "cancel", "stop")
        expect(Run(proved = false, load = loaded(true)), false, "ask 7", "load", "finish", "cancel", "stop")
        val broken = Run { throw IllegalStateException("The session closed") }
        check(broken.result.isCompletedExceptionally && broken.log == listOf("ask 7", "load", "cancel", "stop")) { broken.log }
        val waiting = CompletableFuture<Boolean>()
        val held = Run { waiting }
        check(!held.result.isDone && held.log == listOf("ask 7", "load")) { "The ticket is held while the page loads" }
        waiting.completeExceptionally(IllegalStateException("The load ended"))
        check(held.result.isCompletedExceptionally && held.log == listOf("ask 7", "load", "cancel", "stop"))
    }

    private fun origin(value: String) = checkNotNull(Origin.parse(value))
}
