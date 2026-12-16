package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import org.lemma.browser.agent.tabs.DriveOpenSource
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabIdentity
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.agent.tabs.DriveTabRules

/** The only caller with an override is the native profile picker. No such field exists on the wire. */
internal object DriveTabOpening {
    private val fields = setOf("source_kind", "opener_ref", "opener_version")
    private fun parse(args: JSONObject, native: Boolean): Triple<DriveOpenSource?, String?, Long?> {
        require(args.keys().asSequence().toSet() == fields)
        val source = if (native && args.isNull("source_kind")) null else
            requireNotNull(DriveOpenSource.entries.singleOrNull { it.wireName == args.opt("source_kind") })
        val ref = if (args.isNull("opener_ref")) null else WireValues.text(args, "opener_ref").also {
            require(it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")))
        }
        val version = if (args.isNull("opener_version")) null else
            WireValues.integer(args, "opener_version").also { require(it in 1..Int.MAX_VALUE.toLong()) }
        if (source == DriveOpenSource.STANDALONE) require(ref == null && version == null)
        else require(ref != null && version != null)
        return Triple(source, ref, version)
    }

    fun bind(steps: List<DriveStep>, opening: JSONObject?): List<DriveStep> {
        val count = steps.count { it is DriveStep.OpenTab }
        require(count == if (opening == null) 0 else 1)
        if (opening == null) return steps
        val (source, ref, version) = parse(opening, false)
        return steps.map { if (it is DriveStep.OpenTab) it.copy(sourceKind = requireNotNull(source),
            openerRef = ref, openerVersion = version) else it }
    }

    /**
     * Gecko's prepare reports stale_tab for both a rejected opener and a changed active tab.
     * Refine only the rejected opening with the same Kit registry on both sides of dispatch.
     * No command is admitted or repeated here. A changed binding keeps the Kit's refusal.
     */
    fun distinguishOpener(
        steps: List<DriveStep>, results: List<StepResult>, binding: DriveTabBinding?,
        unchanged: () -> List<DriveTabBinding>?,
    ): List<StepResult> {
        val row = results.lastOrNull() ?: return results
        val open = steps.getOrNull(results.lastIndex) as? DriveStep.OpenTab ?: return results
        if (row.kind != open.kind || row.outcome != StepOutcome.BLOCKED || row.code != "stale_tab" ||
            open.sourceKind == DriveOpenSource.STANDALONE || binding == null || results.any { it.page != binding }) return results
        val live = unchanged() ?: return results
        if (live.singleOrNull { it.tabRef == binding.tabRef } != binding ||
            live.distinctBy { it.tabRef }.size != live.size) return results
        val opener = live.singleOrNull { it.tabRef == open.openerRef }
        val code = when {
            opener == null -> "missing_opener"
            opener.tabVersion != open.openerVersion -> "stale_opener"
            else -> return results
        }
        return results.dropLast(1) + row.copy(code = code)
    }

    fun native(args: JSONObject, profile: DriveTabProfile, live: List<DriveTabIdentity>,
               freshContext: String): DriveTabRules.Resolution {
        val (source, ref, version) = parse(args, true)
        return DriveTabRules.resolve(source, ref, version, live, freshContext, profile)
    }
}
