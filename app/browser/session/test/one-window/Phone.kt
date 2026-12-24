package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.os.Binder
import android.os.Build
import android.os.Bundle
import java.lang.reflect.Proxy
import org.lemma.browser.shell.PrivateWindowActivity

class OtherAppActivity : Activity()

/**
 * Android's tasks, as far as a browser start needs them. The rules follow ActivityStarter of Android 14 and 15. Before
 * Android 12 a start with NEW_TASK does not reorder. Nothing runs before [settle], as on a phone.
 */
class Phone(private val android: Int = 35) {
    class Rules(val affinity: String?, val exported: Boolean, val permission: Boolean = false)
    class Record(val type: Class<*>, val launched: Intent) {
        var activity: Activity? = null
        var saved: Bundle? = null
        var finishing = false
        var began = false
    }
    class Task(val id: Int, val affinity: String?) {
        val records = mutableListOf<Record>()
        val top get() = records.lastOrNull { !it.finishing }
    }

    private val rules: Map<Class<*>, Rules> = mapOf(
        BrowserActivity::class.java to Rules("lemma", exported = true, permission = true),
        BrowserEntrance::class.java to Rules(null, exported = true),
        PersonalHandoffReceiver::class.java to Rules(null, exported = false),
        PrivateWindowActivity::class.java to Rules("lemma", exported = false),
        LemmaEntrance::class.java to Rules(null, exported = true),
        MainActivity::class.java to Rules("lemma", exported = true),
        OtherAppActivity::class.java to Rules("other", exported = true),
    )
    /** The last one is in front. */
    val tasks = mutableListOf<Task>()
    var owner: MainActivity? = null
    /** What Android keeps and shows of every start: Intents without the objects of this process. */
    val seen = mutableListOf<Intent>()
    var missing = false
    private val work = ArrayDeque<() -> Unit>()
    private var ids = 0

    init { Build.VERSION.SDK_INT = android }

    val front get() = tasks.lastOrNull { it.top != null }?.top?.activity
    fun windows() = tasks.flatMap { it.records }.filter { it.type == BrowserActivity::class.java && !it.finishing }
    fun privateWindow() = tasks.flatMap { it.records }.singleOrNull { it.type == PrivateWindowActivity::class.java && !it.finishing }
    fun taskOf(activity: Activity) = tasks.firstOrNull { task -> task.records.any { it.activity === activity } }

    /** A start by an app with no window here, by adb, or by Android for a notification that Lemma made. */
    fun startFrom(caller: Caller, intent: Intent) {
        val target = rules.getValue(Class.forName(checkNotNull(intent.component).className))
        if (caller == Caller.OTHER_APP && (!target.exported || target.permission)) throw SecurityException("not exported to this app")
        start(if (caller == Caller.LEMMA) intent else foreign(intent), null)
    }

    enum class Caller { LEMMA, ADB, OTHER_APP }

    fun start(intent: Intent, source: Activity?) {
        if (missing) throw ActivityNotFoundException()
        seen += foreign(intent)
        val type = Class.forName(checkNotNull(intent.component).className)
        val rule = rules.getValue(type)
        work += {
            val from = source?.let(::taskOf)
            val newTask = has(intent, Intent.FLAG_ACTIVITY_NEW_TASK) || from == null || source.isFinishing
            val task = (if (newTask) tasks.lastOrNull { it.affinity != null && it.affinity == rule.affinity && it.top != null } else from)
                ?: Task(++ids, rule.affinity)
            if (newTask && has(intent, Intent.FLAG_ACTIVITY_CLEAR_TASK)) task.records.toList().forEach(::drop)
            tasks.remove(task)
            tasks += task
            val found = task.records.lastOrNull { it.type == type && !it.finishing }
            val top = task.top
            val root = task.records.firstOrNull { !it.finishing }
            when {
                found != null && has(intent, Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) && (android >= 31 || !newTask) -> {
                    task.records.remove(found)
                    task.records += found
                    deliver(found, intent)
                }
                top != null && top.type == type && type != BrowserEntrance::class.java -> deliver(top, intent)
                // Android takes this for "show the task again" and drops the Intent.
                newTask && root != null && root.type == type && same(root.launched, intent) -> Unit
                else -> task.records += Record(type, intent)
            }
            resume()
        }
    }

    fun finish(activity: Activity) {
        val task = taskOf(activity) ?: return
        drop(task.records.single { it.activity === activity })
        work += ::resume
    }

    fun settle() { while (work.isNotEmpty()) work.removeFirst()() }

    /** Lemma's process ends without a word. Android keeps the tasks; a window that it had stopped has its saved state. */
    fun endProcess(saved: Boolean = true) {
        work.clear()
        tasks.flatMap { it.records }.filter { it.type != PrivateWindowActivity::class.java }.forEach {
            it.activity = null
            it.saved = if (saved) Bundle() else null
        }
        owner = null
        BrowserEntry::class.java.set("workspace", null)
        BrowserEntry::class.java.set("window", null)
        BrowserWindows::class.java.set("open", null)
        BrowserWindows::class.java.set("taker", null)
        (BrowserRequest::class.java.get("WAITING") as MutableMap<*, *>).clear()
        (PersonalHandoffReceiver::class.java.get("pending") as MutableMap<*, *>).clear()
    }

    /** The owner goes to another task, or back to one, from Recents. */
    fun show(type: Class<*>) {
        val task = tasks.single { task -> task.records.any { it.type == type && !it.finishing } }
        tasks.remove(task)
        tasks += task
        resume()
        settle()
    }

    /** Android rebuilds the windows that are still behind the open one, each when its turn comes. */
    fun rebuildOlderWindows() {
        windows().filter { it.activity == null }.forEach(::live)
        settle()
    }

    private fun drop(record: Record) {
        record.finishing = true
        // The window hears of it later, after a start that is already on its way.
        work += {
            tasks.forEach { it.records.remove(record) }
            record.activity?.destroy()
        }
    }

    private fun resume() { tasks.lastOrNull { it.top != null }?.top?.let(::live) }

    private fun live(record: Record): Activity = record.activity ?: (record.type.getDeclaredConstructor().newInstance() as Activity).also {
        record.activity = it
        // Android keeps the first Intent of a window. What this process put into it ended with the process.
        val launched = if (record.began) foreign(record.launched) else record.launched
        record.began = true
        it.create(this, launched, record.saved)
    }

    private fun deliver(record: Record, intent: Intent) {
        val activity = live(record)
        if (!activity.isFinishing) activity.again(intent)
    }

    private fun foreign(intent: Intent) = Intent(intent.action, intent.data).also { copy ->
        copy.component = intent.component
        copy.flags = intent.flags
        copy.setIdentifier(intent.identifier)
        intent.extras?.let { extras ->
            copy.putExtras(Bundle().also { into ->
                extras.values.forEach { (key, value) -> into.values[key] = if (value is Binder) Binder.Proxy() else value }
            })
        }
    }

    private fun same(one: Intent, other: Intent) = one.action == other.action && one.data == other.data &&
        one.component == other.component && one.identifier == other.identifier

    private fun has(intent: Intent, flag: Int) = intent.flags and flag != 0

    private fun Class<*>.set(name: String, value: Any?) = getDeclaredField(name).run { isAccessible = true; set(null, value) }
    private fun Class<*>.get(name: String): Any? = getDeclaredField(name).run { isAccessible = true; get(null) }

    val saved = mutableMapOf<String, Any?>()
    val preferences: SharedPreferences = proxy(SharedPreferences::class.java) { _, name, values ->
        when (name) {
            "getBoolean" -> saved[values[0]] ?: values[1]
            "contains" -> values[0] in saved
            else -> error("Unexpected $name")
        }
    }

    private fun <T> proxy(type: Class<T>, answer: (Any, String, Array<Any?>) -> Any?): T = type.cast(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { self, method, values -> answer(self, method.name, values ?: emptyArray()) })
}
