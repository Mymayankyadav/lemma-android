package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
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
            WireValues.integer(args, "opener_version").also { require(it in 1..9007199254740991L) }
        require(source != DriveOpenSource.STANDALONE || ref == null && version == null)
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

    fun native(args: JSONObject, profile: DriveTabProfile, live: List<DriveTabIdentity>,
               freshContext: String): DriveTabRules.Resolution {
        val (source, ref, version) = parse(args, true)
        return DriveTabRules.resolve(source, ref, version, live, freshContext, profile)
    }
}
