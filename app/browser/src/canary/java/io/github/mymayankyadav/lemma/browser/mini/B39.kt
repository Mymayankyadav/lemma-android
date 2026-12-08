package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import org.json.JSONObject
import org.lemma.browser.core.BrowserPage
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.history.HistoryStore
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture

/** The exact B39 declarations used by A24, resolved when they become available on the main Kit pin. */
internal object B39 {
    private const val MINI = "org.lemma.browser.shell.mini."
    private const val TABS = "org.lemma.browser.shell.tabs."
    private const val WATCH = "org.lemma.browser.agent.watch."
    private const val OMNIBOX = "org.lemma.browser.shell.omnibox."
    private val viewType by lazy { type(MINI + "MiniBrowserView") }
    private val hostType by lazy { type(MINI + "MiniBrowserHost") }
    private val omniboxType by lazy { type(MINI + "MiniOmnibox") }
    private val companionType by lazy { type(MINI + "MiniCompanion") }

    fun available() = try {
        viewType.getConstructor(Activity::class.java, hostType, omniboxType, companionType)
        true
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: LinkageError) {
        false
    }

    fun view(activity: Activity, host: InvocationHandler, omnibox: (FrameLayout, Any) -> AutoCloseable,
             companion: (Any) -> View): View = viewType.getConstructor(
        Activity::class.java, hostType, omniboxType, companionType,
    ).newInstance(activity, proxy(hostType, host), proxy(omniboxType) { _, args ->
        omnibox(args[1] as FrameLayout, args[2])
    }, proxy(companionType) { _, args -> companion(args[1]) }) as View

    fun mode(mode: MiniBrowserKit.Mode): Any = constant(MINI + "MiniState", mode.name)
    fun action(action: String): Any = constant(MINI + "MiniAction", action)
    fun origin(profile: String = "PERSONAL"): Any = constant(TABS + "TabSessionKind", profile)

    fun tab(id: String, page: BrowserPage): Any = type(TABS + "GeckoPersonalTabsKt")
        .getMethod("geckoPersonalTab", String::class.java, BrowserPage::class.java)
        .invoke(null, id, page)

    fun tab(id: String, view: GeckoView): Any = type(TABS + "GeckoPersonalTabsKt")
        .getMethod("geckoPersonalTab", String::class.java, GeckoView::class.java)
        .invoke(null, id, view)

    fun miniOpened(result: Any?) = result?.javaClass?.name == TABS + "MiniTabOpenResult\$Opened"
    fun personalId(result: Any?): String? = if (result?.javaClass?.name == MINI + "MiniLinkResult\$Personal") {
        call(result, "getTabId") as String
    } else null

    fun presentation(title: String, url: String, loading: Boolean): Any = type(MINI + "MiniTabPresentation")
        .getConstructor(String::class.java, String::class.java, android.graphics.Bitmap::class.java,
            Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaObjectType)
        .newInstance(title, url, null, loading, if (loading) 0 else 100, null)

    fun playback(media: MediaSession?, playing: Boolean, video: Boolean?): Any {
        return type(MINI + "MiniTabPlayback").getConstructor(MediaSession::class.java, type(MINI + "MiniPlaybackState"))
            .newInstance(media, playbackState(playing, video))
    }

    fun updatePlayback(view: View, tabId: String, media: MediaSession?, playing: Boolean, video: Boolean?) {
        call(view, "updateTabPlayback", tabId, media, playbackState(playing, video))
    }

    private fun playbackState(playing: Boolean, video: Boolean?) = type(MINI + "MiniPlaybackState")
        .getConstructor(Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType).newInstance(playing, video)

    fun observe(controller: Any, listener: (Any) -> Unit) = call(controller, "observe", listener) as AutoCloseable

    @Suppress("UNCHECKED_CAST")
    fun installWatch(runtime: GeckoRuntime, audit: NetworkAudit): org.mozilla.geckoview.GeckoResult<WebExtension> {
        val session = type(WATCH + "WatchSession")
        val companion = session.getField("Companion").get(null)
        return call(companion, "install", runtime, emptyList<Any>(), audit) as org.mozilla.geckoview.GeckoResult<WebExtension>
    }

    fun attachWatch(controller: Any, geckoView: GeckoView, extension: WebExtension,
                    audit: (Any) -> Unit, policy: (Origin, String) -> Boolean, ownerWatching: () -> Boolean): Any {
        val auditType = type(WATCH + "WatchAudit")
        val policyType = type(WATCH + "WatchPolicy")
        return type(MINI + "MiniGeckoWatchKt").getMethod("attachGeckoWatch", type(MINI + "MiniBrowserController"),
            type(WATCH + "WatchGeckoView"), WebExtension::class.java, auditType, policyType, Function0::class.java)
            .invoke(null, controller, geckoView, extension, proxy(auditType) { _, args -> audit(args[0]); null },
                proxy(policyType) { _, args ->
                    // Origin is a Kotlin value class, passed to this JVM interface as its canonical String.
                    Origin.parse(args[0] as String)?.let { policy(it, (args[1] as Enum<*>).name) } ?: false
                }, ownerWatching)
    }

    @Suppress("UNCHECKED_CAST")
    fun readWatch(session: Any) = call(session, "read") as CompletableFuture<JSONObject>

    data class OmniboxTab(val id: String, val address: String, val title: String)

    /** Mount the same concrete B28 overlay used by ManualTabView, when the pin contains it. */
    fun sharedOmnibox(activity: Activity, parent: FrameLayout, request: Any, tabs: () -> List<OmniboxTab>): AutoCloseable? {
        val overlayType = try { type(OMNIBOX + "OmniboxOverlay") } catch (_: ClassNotFoundException) { return null }
        val chromeType = type(OMNIBOX + "BrowserChromePreferences")
        val preferences = chromeType.getConstructor(Context::class.java).newInstance(activity)
        val tab = type(OMNIBOX + "OmniboxTab").getConstructor(String::class.java, String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType)
        val listed = { tabs().map { tab.newInstance(it.id, it.address, it.title, false) } }
        @Suppress("UNCHECKED_CAST")
        val navigate = call(request, "getNavigate") as (String) -> Boolean
        @Suppress("UNCHECKED_CAST")
        val select = call(request, "getSelectTab") as (String) -> Boolean
        @Suppress("UNCHECKED_CAST")
        val dismiss = call(request, "getDismiss") as () -> Unit
        @Suppress("UNCHECKED_CAST")
        val ask = call(request, "getAsk") as (() -> Unit)?
        val share: (String) -> Unit = { address ->
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, address)
            runCatching { activity.startActivity(Intent.createChooser(intent, null)) }
        }
        val navigateFromOverlay: (String) -> Unit = { navigate(it) }
        val selectFromOverlay: (String) -> Unit = { select(it) }
        val overlay = overlayType.getConstructor(Activity::class.java, Boolean::class.javaPrimitiveType, chromeType,
            HistoryStore::class.java, Function0::class.java, Function1::class.java, Function1::class.java, Function1::class.java,
            Function0::class.java, View::class.java, Function1::class.java).newInstance(activity, false, preferences,
            HistoryStore.personal(activity), listed, navigateFromOverlay, selectFromOverlay, share, dismiss, null, { _: String -> })
        if (ask != null) {
            val askHook: (String) -> Unit = { ask() }
            val hooks = type(OMNIBOX + "OmniboxHostHooks").getConstructor(Function0::class.java, Function0::class.java,
                Function1::class.java, Function1::class.java).newInstance(null, null, askHook, null)
            call(overlay, "setHostHooks", hooks)
        }
        val view = call(overlay, "getView") as View
        parent.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        call(overlay, "show", call(request, "getAddress"), call(preferences, "getAddressBarPosition"), null)
        return AutoCloseable {
            (overlay as AutoCloseable).close()
            parent.removeView(view)
        }
    }

    // Only B39's public members are called. The argument types distinguish Kotlin's @JvmOverloads methods.
    fun call(target: Any, name: String, vararg args: Any?): Any? {
        val method = target.javaClass.methods.single { method ->
            method.name == name && method.parameterTypes.size == args.size && method.parameterTypes.zip(args).all { (type, value) ->
                if (value == null) !type.isPrimitive
                else type.isInstance(value) || type == Boolean::class.javaPrimitiveType && value is Boolean
            }
        }
        return try {
            method.invoke(target, *args)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun type(name: String): Class<*> = Class.forName(name)
    private fun constant(name: String, value: String) = type(name).enumConstants.single { (it as Enum<*>).name == value }
    private fun proxy(type: Class<*>, run: (String, Array<out Any>) -> Any?): Any = Proxy.newProxyInstance(
        type.classLoader, arrayOf(type),
    ) { instance, method, args ->
        when (method.name) {
            "equals" -> instance === args?.get(0)
            "hashCode" -> System.identityHashCode(instance)
            "toString" -> type.simpleName
            else -> run(method.name, args ?: emptyArray())
        }
    }

    private fun proxy(type: Class<*>, handler: InvocationHandler): Any = Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler)
}
