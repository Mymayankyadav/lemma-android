package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SignedRelaxation
import org.lemma.browser.rules.SiteGroup

/** Binds only the grant-aware Kit API, retaining the reviewed B27 binary contract. */
internal interface SiteAccessRuleEngine {
    data class Evaluation(val decision: Decision, val unlisted: Boolean = false)

    fun requestable(engine: RuleEngine, origin: Origin): Boolean
    fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                 relaxation: SignedRelaxation?, grants: List<SignedSiteGrant>, revoked: Set<String>): Evaluation

    companion object {
        val installed: SiteAccessRuleEngine? by lazy {
            try { B27() } catch (_: ReflectiveOperationException) { null }
        }
    }

    private class B27 : SiteAccessRuleEngine {
        private val engineType = RuleEngine::class.java
        private val requestable = engineType.methods.singleOrNull {
            // Origin is a Kotlin value class, represented here by its canonical string.
            it.name.substringBefore('-') == "requestable" &&
                it.parameterTypes.contentEquals(arrayOf(String::class.java)) && it.returnType == Boolean::class.javaPrimitiveType
        } ?: throw NoSuchMethodException("RuleEngine.requestable")
        private val evaluate = run {
            val parameters = arrayOf(RuleRequest::class.java, ByteArray::class.java, ScopedRule::class.java,
                ScopedRule::class.java, SignedRelaxation::class.java, List::class.java, Set::class.java)
            try {
                engineType.getMethod("evaluateStep", *parameters, java.lang.Boolean.TYPE)
            } catch (_: NoSuchMethodException) {
                engineType.getMethod("evaluateStep", *parameters)
            }
        }
        // A site grant conveys no media licence. The original B27 signature has no hint argument.
        private val mediaLicenceHint = if (evaluate.parameterCount == 8) arrayOf(false) else emptyArray()
        private val decision = evaluate.returnType.getMethod("getDecision")
        private val blockedReason = evaluate.returnType.getMethod("getBlockedReason")
        private val grant = rulesType("SiteGrant")
        private val duration = rulesType("SiteGrantDuration")
        private val sessionDuration = rulesType("SiteGrantDuration\$Session").getConstructor(String::class.java)
        private val untilRevoked = rulesType("SiteGrantDuration\$UntilRevoked").getField("INSTANCE").get(null)
        private val statement = grant.getConstructor(String::class.java, String::class.java, String::class.java,
            String::class.java, SiteGroup::class.java, duration, Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType, String::class.java, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"))
        private val signed = rulesType("SignedSiteGrant").getConstructor(grant, String::class.java, String::class.java)

        override fun requestable(engine: RuleEngine, origin: Origin): Boolean =
            requestable.invoke(engine, origin.value) == true

        override fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                              relaxation: SignedRelaxation?, grants: List<SignedSiteGrant>, revoked: Set<String>): Evaluation {
            val result = evaluate.invoke(engine, request, null, site, session, relaxation, grants.map(::toKit), revoked, *mediaLicenceHint)
            return Evaluation(decision.invoke(result) as Decision,
                (blockedReason.invoke(result) as? Enum<*>)?.name == "NOT_LISTED")
        }

        private fun toKit(proof: SignedSiteGrant): Any {
            val grant = proof.statement()
            val group = if (grant.group() == SiteGrant.REFERENCE) SiteGroup.REFERENCE else SiteGroup.GENERAL
            val expiry = grant.sessionId()?.let { sessionDuration.newInstance(it) } ?: untilRevoked
            val payload = statement.newInstance(grant.grantId(), grant.ownerId(), grant.phoneId(), grant.origin(), group,
                expiry, grant.issuedAtEpochSecond(), grant.expiresAtEpochSecond(), grant.defaultsRevision(), null)
            return signed.newInstance(payload, proof.signatureBase64(), proof.passkeySignatureBase64())
        }

        private fun rulesType(name: String) = Class.forName("org.lemma.browser.rules.$name")
    }
}
