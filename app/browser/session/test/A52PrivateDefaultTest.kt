package io.github.mymayankyadav.lemma.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import java.lang.reflect.Proxy
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuRegistry
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.OpenSource
import org.lemma.browser.shell.profiles.ProfileLinkActions
import org.lemma.browser.shell.profiles.ProfileLinkRows
import org.lemma.browser.shell.profiles.ProfileLinkTarget
import org.lemma.browser.shell.profiles.TabProfileKind
import org.lemma.browser.shell.settings.BrowserSettingsHost
import org.lemma.browser.shell.settings.privateByDefaultRow

/** The switch "Open new tabs in Private" from the owner's tap to the link rows, and the way of Lemma's own links. */
object A52PrivateDefaultTest {
    private const val PAGE = "https://example.invalid/lesson?part=2#notes"
    private const val START = 1_000_000L

    @JvmStatic fun main(arguments: Array<String>) {
        listOf(
            "a new installation keeps every link Personal" to ::startsOff,
            "the host and the Kit read one setting" to ::oneSetting,
            "a preview build starts on and the owner's Off stays" to ::previewDefault,
            "with the switch off an own link starts the browser as before" to ::ownLinkWithTheSwitchOff,
            "with the switch on an own link leaves no address in the Intent" to ::ownLinkWithTheSwitchOn,
            "an own link opens once and soon, or not at all" to ::oneUse,
            "Android 9 keeps the earlier way" to ::earlierAndroid,
            "a browser that cannot start leaves no link behind" to ::failedStart,
            "the row is there for this host on Android 10 and later" to ::rowIsOffered,
            "the row turns the setting on and Undo turns it off" to ::rowSwitches,
            "the link rows follow the switch in an open browser" to ::linkRowsFollow,
        ).forEach { (name, case) ->
            SystemClock.now = START
            Build.VERSION.SDK_INT = 35
            BrowserLinks.takeOwn(START)
            try { case() } catch (failure: Throwable) { throw AssertionError("$name: ${failure.message}", failure) }
        }
        println("A52_PRIVATE_DEFAULT_PASS")
    }

    private fun startsOff() {
        val phone = Phone()
        check(!BuildConfig.NEW_TABS_PRIVATE && !BrowserLinks.newTabsPrivate(phone) && !phone.kit.privateByDefault)
        check(phone.saved.isEmpty()) { "Reading the switch wrote it" }
    }

    private fun oneSetting() {
        check(BrowserLinks.KIT_PREFERENCES == BrowserChromePreferences.FILE_NAME)
        check(BrowserLinks.KIT_KEY == BrowserChromePreferences.KEY_B49_PRIVATE_BY_DEFAULT)
        val phone = Phone()
        phone.kit.privateByDefault = true
        check(BrowserLinks.newTabsPrivate(phone))
        phone.kit.privateByDefault = false
        check(!BrowserLinks.newTabsPrivate(phone))
    }

    private fun previewDefault() {
        val phone = Phone()
        check(BrowserLinks.newTabsPrivate(phone, true) && phone.kit.privateByDefault) { "The Kit does not see the preview's value" }
        phone.kit.privateByDefault = false
        check(!BrowserLinks.newTabsPrivate(phone, true) && !phone.kit.privateByDefault) { "The preview undid the owner's choice" }
    }

    private fun ownLinkWithTheSwitchOff() {
        val phone = Phone()
        check(BrowserEntry.open(phone, PAGE))
        val start = phone.started.single()
        check(start.getAction() == Intent.ACTION_VIEW && start.getData().toString() == PAGE && start.target() == "BrowserActivity") { "$start" }
        check(BrowserLinks.takeOwn(START) == null) { "A second copy of the link was left behind" }
    }

    private fun ownLinkWithTheSwitchOn() {
        val phone = Phone(on = true)
        check(BrowserEntry.open(phone, PAGE))
        val start = phone.started.single()
        check(start.toString() == "Intent(${Intent.ACTION_MAIN}, null, {})") { "Android saw $start" }
        check(start.target() == "BrowserActivity" && start.flags == Intent.FLAG_ACTIVITY_NEW_TASK)
        check(BrowserLinks.takeOwn(START + 1) == PAGE) { "The browser did not get the link" }
        check(!BrowserEntry.open(phone, "javascript:alert(1)") && BrowserLinks.takeOwn(START) == null) { "A script was kept as a link" }
        check(BrowserEntry.open(phone, null) && BrowserLinks.takeOwn(START) == null) { "The browser icon left a link" }
    }

    private fun oneUse() {
        BrowserLinks.keepOwn(PAGE, START)
        check(BrowserLinks.takeOwn(START) == PAGE && BrowserLinks.takeOwn(START) == null) { "A link opened twice" }
        BrowserLinks.keepOwn(PAGE, START)
        check(BrowserLinks.takeOwn(START + BrowserLinks.OWN_LINK_MS - 1) == PAGE)
        for (late in listOf(START + BrowserLinks.OWN_LINK_MS, START - 1)) {
            BrowserLinks.keepOwn(PAGE, START)
            check(BrowserLinks.takeOwn(late) == null && BrowserLinks.takeOwn(START) == null) { "A link waited too long" }
        }
    }

    private fun earlierAndroid() {
        Build.VERSION.SDK_INT = 28
        val fresh = Phone()
        check(!BrowserLinks.newTabsPrivate(fresh, true) && fresh.saved.isEmpty()) { "A preview stored a setting that has no switch" }
        val phone = Phone(on = true)
        check(BrowserEntry.open(phone, PAGE) && phone.started.single().getAction() == Intent.ACTION_VIEW)
        check(BrowserLinks.takeOwn(START) == null)
    }

    private fun failedStart() {
        val phone = Phone(on = true, missing = true)
        check(!BrowserEntry.open(phone, PAGE) && BrowserLinks.takeOwn(START) == null) { "The next browser start would open an old link" }
    }

    private fun row(phone: Phone, host: BrowserSettingsHost = BrowserSettingsHost(privateByDefaultAvailable = true), api: Int = 29,
        change: (String, Boolean, (Boolean) -> Unit) -> Unit = { _, value, apply -> apply(value) }) =
        privateByDefaultRow(host, phone.kit, api, "Open new tabs in Private", { if (it) "On" else "Off" }, change)

    private fun rowIsOffered() {
        check(row(Phone()) != null && row(Phone(), api = 28) == null) { "The row does not follow the Android version" }
        check(row(Phone(), BrowserSettingsHost()) == null) { "The row appeared for a host that did not ask for it" }
    }

    private fun rowSwitches() {
        val phone = Phone()
        var undo: (() -> Unit)? = null
        val row = checkNotNull(row(phone) { title, value, apply ->
            check(title == "Open new tabs in Private")
            apply(value)
            undo = { apply(!value) }
        })
        val open = checkNotNull(row.open)
        val checked = checkNotNull(row.checked)
        check(!checked() && row.summary() == "Off" && row.canOpen())
        open()
        check(checked() && row.summary() == "On" && BrowserLinks.newTabsPrivate(phone)) { "The tap did not turn it on" }
        checkNotNull(undo)()
        check(!checked() && !BrowserLinks.newTabsPrivate(phone)) { "Undo left it on" }
        open()
        open()
        check(!checked() && row.summary() == "Off") { "A second tap did not turn it off" }
    }

    private fun linkRowsFollow() {
        val phone = Phone()
        val registry = MenuRegistry()
        val opened = mutableListOf<String>()
        val rows = ProfileLinkRows(registry, {
            ProfileLinkActions.register(registry, object : ProfileLinkTarget {
                override fun openLink(url: String, inGroup: Boolean, kind: TabProfileKind, source: OpenSource) { opened += "${kind.wire} $url" }
            }) { _, _ -> true }
        }) {
            for (id in listOf(MenuIds.OpenLinkNewTab, MenuIds.OpenLinkInGroup, MenuIds.OpenLinkPrivateTab, MenuIds.OpenImageNewTab)) {
                registry.register(id) { opened += "ordinary ${it.linkUrl}" }
            }
        }
        val link = MenuContext(MenuTarget.LINK, isPrivate = false, linkUrl = PAGE)
        fun follow() = rows.follow(phone.kit.profileRoutingEnabled(35))
        fun destinations() = registry.actions(link).filter { it.id.startsWith("link.") }.map { it.destination }.toSet()
        fun tap(): String { opened.clear(); check(registry.perform(MenuIds.OpenLinkNewTab, link)); return opened.single() }
        registry.register(MenuIds.NewTab) {}
        registry.register(MenuIds.NewPrivateTab) {}
        fun menu() = registry.actions(MenuContext(MenuTarget.PAGE, isPrivate = false)).map { it.label to it.destination }

        follow()
        val before = menu()
        check(destinations() == setOf(null) && tap() == "ordinary $PAGE" && before.all { it.second == null }) { "The rows did not start as today" }
        phone.kit.privateByDefault = true
        follow()
        check(TabProfileKind.PRIVATE in destinations() && TabProfileKind.PERSONAL in destinations()) { "The link rows kept the old choice" }
        check(tap() == "personal $PAGE" && menu().any { it.second == TabProfileKind.PRIVATE }) { "The Menu kept the old choice" }
        phone.kit.privateByDefault = false
        follow()
        check(destinations() == setOf(null) && tap() == "ordinary $PAGE") { "The link rows stayed after Off" }
        check(menu() == before) { "The Menu kept its Private names after Off: ${menu()}" }
        // A repeat of the same choice must not replace a row that a feature has taken over since.
        registry.register(MenuIds.OpenLinkNewTab) { opened += "feature" }
        follow()
        check(tap() == "feature") { "The rows were replaced without a change" }
    }

    private class Phone(on: Boolean = false, private val missing: Boolean = false) : Context() {
        val saved = mutableMapOf<String, Any?>()
        val started = mutableListOf<Intent>()
        private val store = preferences(saved)
        val kit = BrowserChromePreferences(this)

        init { if (on) kit.privateByDefault = true }

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "lemma.browser.chrome" && mode == MODE_PRIVATE)
            return store
        }
        override fun startActivity(intent: Intent) {
            if (missing) throw ActivityNotFoundException()
            started += intent
        }
        override val resources = object : Resources { override fun getBoolean(id: Int) = true }
    }

    private fun preferences(saved: MutableMap<String, Any?>): SharedPreferences {
        val editor = proxy(SharedPreferences.Editor::class.java) { self, name, values ->
            if (name == "putBoolean") saved[values[0] as String] = values[1]
            else check(name == "apply") { "Unexpected $name" }
            self.takeIf { name != "apply" }
        }
        return proxy(SharedPreferences::class.java) { _, name, values ->
            when (name) {
                "getBoolean" -> saved[values[0]] ?: values[1]
                "contains" -> values[0] in saved
                "edit" -> editor
                else -> error("Unexpected $name")
            }
        }
    }

    private fun <T> proxy(type: Class<T>, answer: (Any, String, Array<Any?>) -> Any?): T = type.cast(
        Proxy.newProxyInstance(type.classLoader ?: javaClass.classLoader, arrayOf(type)) { self, method, values ->
            answer(self, method.name, values ?: emptyArray())
        })
}
