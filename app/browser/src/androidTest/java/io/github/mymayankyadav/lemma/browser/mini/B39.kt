package io.github.mymayankyadav.lemma.browser.mini

import org.lemma.browser.agent.watch.WatchSession
import org.lemma.browser.shell.mini.MiniState
import org.lemma.browser.shell.tabs.MiniTabOpenResult
import org.lemma.browser.shell.tabs.geckoPersonalTab
import org.mozilla.geckoview.GeckoView
import java.lang.reflect.InvocationTargetException

/** Shared introspection for the existing on-device adapter assertions. */
internal object B39 {
    fun mode(mode: MiniBrowserKit.Mode) = MiniState.valueOf(mode.name)
    fun tab(id: String, view: GeckoView) = geckoPersonalTab(id, view)
    fun miniOpened(result: Any?) = result is MiniTabOpenResult.Opened<*>
    fun readWatch(session: Any) = (session as WatchSession).read()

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
}
