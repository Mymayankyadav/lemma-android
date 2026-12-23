package org.lemma.browser.approvals

import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.RuleScope
import org.lemma.browser.rules.ScopedRule

/** The approved file rule gives the Kit's answer. */
object A58ApprovedFileRuleTest {
    private const val SHOP = "https://shop.example.org"
    private const val FRAME = "https://frame.example.org"
    private const val BANK = "https://bank.example.org"
    private const val UNKNOWN = "https://unknown.example.org"
    private val defaults = RuleDefaults.parse(checkNotNull(RuleDefaults::class.java
        .getResourceAsStream("/site-rules.defaults.yaml")).bufferedReader().use { it.readText() } +
        "  $SHOP: general\n  $FRAME: general\n  $BANK: transaction\n")
    private val engine = RuleEngine(defaults, passkeyEnabled = true)

    private var session = "drive"
    private var preset = Preset.STANDARD
    private var given = ActionClass.entries.toSet()
    private var site: Decision? = null
    private var run: Decision? = null
    private var readable = true

    private fun inputs(origin: Origin, action: ActionClass): DriveRuleInputs? {
        check(readable) { "The rules cannot be read" }
        if (action !in given || origin.value == UNKNOWN) return null
        fun rule(decision: Decision?, scope: RuleScope) = decision?.takeIf { action == ActionClass.UPLOAD }?.let {
            ScopedRule("owner", origin, action, scope, session.takeIf { scope == RuleScope.SESSION }, it)
        }
        return DriveRuleInputs(RuleRequest("owner", "phone", session, defaults.revision, origin, action, preset),
            rule(site, RuleScope.SITE), rule(run, RuleScope.SESSION), approvedInSetup = true)
    }

    private val installed = approvedFileRule(engine, "drive", ::inputs)
    private val kit = DriveRulePolicy(engine, inputs = ::inputs) { null }
    private val lists = listOf(listOf(SHOP), listOf(SHOP, FRAME), listOf(SHOP, SHOP), listOf(BANK), listOf(SHOP, BANK),
        listOf(UNKNOWN), listOf(SHOP, UNKNOWN), listOf("not an origin"), listOf("$SHOP/upload"), emptyList())

    @JvmStatic fun main(args: Array<String>) {
        answers()
        // The host that the app binds adds its own decision. The rule asks it for an answer, never for a step.
        val steps = mutableListOf<Boolean>()
        InstalledRuleEvaluation.bind(engine, { rules, request, own, task, relaxation, step ->
            steps += step
            rules.evaluate(request, own, task, relaxation)
        }, { false }, { true })
        answers()
        check(steps.isNotEmpty() && steps.none { it })
        InstalledRuleEvaluation.bind(engine, { _, _, _, _, _, _ -> Decision.BLOCKED }, { false }, { true })
        check(!installed(listOf(SHOP))) { "The host's decision holds" }
        InstalledRuleEvaluation.unbind(engine)
        println("A58_APPROVED_FILE_RULE_PASS")
    }

    private fun answers() {
        same()
        expect(true, listOf(SHOP), listOf(SHOP, FRAME))
        expect(false, listOf(BANK), listOf(SHOP, BANK), listOf(UNKNOWN), listOf("not an origin"), emptyList())
        someActions()
        withoutAnAnswer()
        same()
    }

    /** Every pair of site and session rule, both presets and each missing input, against the Kit's own policy. */
    private fun same() {
        val decisions = listOf(null) + Decision.entries
        val missing = listOf(emptySet(), setOf(ActionClass.UPLOAD), setOf(ActionClass.FIELD_EDIT), setOf(ActionClass.READ))
        var yes = 0
        var no = 0
        for (mode in Preset.entries) for (own in decisions) for (task in decisions) for (left in missing) {
            preset = mode; site = own; run = task; given = ActionClass.entries.toSet() - left
            for (origins in lists) {
                val expected = kit.allowsApprovedUpload(origins)
                check(installed(origins) == expected) { "$mode $own $task without $left: $origins" }
                if (expected) yes++ else no++
            }
        }
        check(yes > 0 && no > 0)
        reset()
    }

    /** The answers when only some of the actions have a rule, for the page and for a frame in it. */
    private fun someActions() {
        given = setOf(ActionClass.READ)
        expect(false, listOf(SHOP), listOf(SHOP, FRAME))
        given = setOf(ActionClass.READ, ActionClass.NAVIGATE, ActionClass.FIELD_EDIT)
        expect(false, listOf(SHOP))
        given = setOf(ActionClass.READ, ActionClass.UPLOAD)
        expect(false, listOf(SHOP))
        given = setOf(ActionClass.UPLOAD, ActionClass.FIELD_EDIT)
        expect(true, listOf(SHOP))
        reset()
        preset = Preset.READ_ONLY
        expect(false, listOf(SHOP))
        reset()
        for (decision in listOf(Decision.BLOCKED, Decision.PASSKEY)) {
            site = decision
            expect(false, listOf(SHOP))
            reset()
            run = decision
            expect(false, listOf(SHOP))
            reset()
        }
    }

    /** Rules of another session, no rules and rules that cannot be read all give a no, and the next answer is live. */
    private fun withoutAnAnswer() {
        session = "another"
        check(kit.allowsApprovedUpload(listOf(SHOP)))
        expect(false, listOf(SHOP))
        reset()
        given = emptySet()
        expect(false, listOf(SHOP))
        reset()
        readable = false
        expect(false, listOf(SHOP))
        reset()
        expect(true, listOf(SHOP))
    }

    private fun expect(allowed: Boolean, vararg origins: List<String>) =
        origins.forEach { check(installed(it) == allowed) { "$it is not $allowed" } }

    private fun reset() {
        session = "drive"; preset = Preset.STANDARD; given = ActionClass.entries.toSet()
        site = null; run = null; readable = true
    }
}
