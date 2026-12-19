package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import java.net.URI

/** Exercise the same two addresses and installed origin parser before a device tries to mount Gecko. */
object A36HardSitesOriginTest {
    @JvmStatic fun main(args: Array<String>) {
        val source = OwnerLinkHost.HARD_SITES.address(41231, "/source")
        val child = OwnerLinkHost.HARD_SITES.address(41232, "/catalogue")
        check(source.toString() == "https://a36-hard.localhost:41231/source")
        check(child.toString() == "https://a36-hard.localhost:41232/catalogue")
        val from = checkNotNull(Origin.parse("https://a36-hard.localhost:41231"))
        val to = checkNotNull(Origin.parse("https://a36-hard.localhost:41232"))
        check(from != to && SessionPage.origin(source) == from && SessionPage.origin(child) == to)
        check(SessionPage.origin(URI("$source?scene=booking")) == from)
        check(OwnerLinkHost.DEFAULT.address(41231, "/source").toString() == "https://127.0.0.1:41231/source")
        check(Origin.parse("https://127.0.0.1:41231") == null)

        val bundled = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml"))
            .bufferedReader().use { it.readText() }
        val defaults = RuleDefaults.parse(bundled.replace("  https://general.fixture.invalid: general",
            "  ${from.value}: general\n  ${to.value}: general"))
        val rules = RuleEngine(defaults, passkeyEnabled = true)
        fun read(origin: Origin) = rules.evaluate(RuleRequest("owner", "phone", "drive", defaults.revision,
            origin, ActionClass.READ, Preset.STANDARD))
        check(read(from) == Decision.SESSION_ONLY && read(to) == Decision.SESSION_ONLY)
        check(read(checkNotNull(Origin.parse("https://a36-hard.localhost:41233"))) == Decision.BLOCKED)
        println("A36_HARD_SITES_ORIGINS_PASS")
    }
}
