package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.Context
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.PrivateTabsActivity
import java.lang.reflect.Modifier

/** Temporary until the browser update is pinned. Resolve the complete, fixed contract once or keep the current UI. */
internal object RunningHooks {
    private const val PREFIX = "org.lemma.browser.approvals.look."

    private class Hooks {
        val host = Class.forName(PREFIX + "LineHost")
        val service = Class.forName(PREFIX + "LineServices")
        val pull = Class.forName(PREFIX + "PullAside")
        val follow = Class.forName(PREFIX + "FollowPage")
        private val fn0 = Function0::class.java
        private val fn1 = Function1::class.java
        private val fn2 = Function2::class.java
        private val fn3 = Function3::class.java
        val create = service.getConstructor(fn0, pull, follow, fn1, fn0, fn1, fn2, fn2, fn1, fn4(), fn3, fn3,
            fn1, fn1, fn1, fn0, fn0, fn0, fn2, fn3)
        private fun fn4() = Function4::class.java
        val bind = host.getMethod("setServices", service).also {
            check(it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers))
        }
        val previewGate = runCatching {
            ManualTabView::class.java.getMethod("setCanShowPersonalPreview", fn0).also {
                check(it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers))
            }
        }.getOrNull()
        val preview = runCatching {
            ManualTabView::class.java.getMethod("personalPreview", String::class.java).also {
                check(it.returnType == android.graphics.Bitmap::class.java && !Modifier.isStatic(it.modifiers))
            }
        }.getOrNull()
        val back = ManualTabView::class.java.getMethod("setOnLeavePersonal", fn0).also {
            check(it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers))
        }
        val leave = PrivateTabsActivity::class.java.getMethod("setOnLeave", fn1).also {
            check(it.returnType == Void.TYPE && Modifier.isStatic(it.modifiers))
        }
    }

    private val hooks by lazy { runCatching { Hooks() }.getOrNull() }
    private var installed = false

    fun enabled(context: Context): Boolean {
        if (!installed) return false
        val settings = context.getSharedPreferences("lemma.browser.chrome", Context.MODE_PRIVATE)
        return settings.getBoolean("v12_look", false) && settings.getBoolean("line_look", false)
    }

    fun preview(activity: Activity, shell: ManualTabView, id: String): android.graphics.Bitmap? {
        if (hooks?.previewGate == null || !enabled(activity) || !activity.hasWindowFocus() || !shell.isShown) return null
        return runCatching { hooks?.preview?.invoke(shell, id) as? android.graphics.Bitmap }.getOrNull()
    }

    fun install(onLeave: (Activity) -> Boolean) {
        val api = hooks ?: return
        installed = runCatching { api.leave.invoke(null, onLeave) }.isSuccess
    }

    fun bind(activity: Activity, host: Any, putAside: () -> Unit, back: () -> Boolean): Boolean {
        val api = hooks ?: return false
        if (!enabled(activity) || !api.host.isInstance(host)) return false
        return runCatching {
            val parameters = arrayOfNulls<Any>(api.create.parameterCount)
            parameters[0] = putAside
            if (host is ManualTabView && activity is BrowserActivity) {
                val gate = { activity.allowsPersonalPreview(host) }
                api.previewGate?.invoke(host, gate)
            }
            api.back.invoke(host, back)
            api.bind.invoke(host, api.create.newInstance(*parameters))
        }.isSuccess
    }
}
