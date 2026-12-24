package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import io.github.mymayankyadav.lemma.browser.Phone.Caller
import java.util.UUID
import org.lemma.browser.shell.PrivateWindowActivity
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.PersonalHandoff

/** One browser window: every start reaches it, each request opens once, and other apps reach neither window. */
object A54OneWindowTest {
    private const val PAGE = "https://example.invalid/lesson?part=2#notes"
    private const val SECOND = "https://example.invalid/second"
    private const val NEW = Intent.FLAG_ACTIVITY_NEW_TASK
    private const val CLEAR = Intent.FLAG_ACTIVITY_CLEAR_TASK
    private val VERSIONS = listOf(29, 30, 31, 35)

    @JvmStatic fun main(arguments: Array<String>) {
        listOf(
            "a link from another app opens once and leaves no address with Android" to ::linkFromOutside,
            "each workspace entry preserves the two browser windows" to ::workspaceDoors,
            "every start brings the open window forward from behind Private" to ::startsReachTheWindow,
            "a window in another app's task passes its request on" to ::windowInAnotherTask,
            "a window above the open one passes its request on" to ::windowBesideTheOpenOne,
            "a start while Android rebuilds the window opens once" to ::windowIsRebuilt,
            "a window that Android opens again does not repeat its request" to ::nothingRunsTwice,
            "a window that Android rebuilds gets no request" to ::rebuiltWindowHasNoRequest,
            "a cleared task opens the link in its new window at once" to ::clearedTask,
            "another app cannot start or clear the window by name" to ::otherAppsByName,
            "forged requests do nothing" to ::forgedRequests,
            "the entrance passes nothing of the caller on but the address" to ::entranceTakesTheAddressOnly,
            "a Private window that outlives its setting can still open a page in Personal" to ::settingIsTurnedOff,
            "a request is passed on at most once" to ::noCircle,
            "a kept request has one use" to ::oneUse,
            "field transitions launch once and only after handoff" to ::fieldHandoff,
            "a browser that cannot start says so" to ::cannotStart,
        ).forEach { (name, case) ->
            for (oneWindow in listOf(true, false)) {
                PersonalHandoff.oneWindow = oneWindow
                Log.lines.clear()
                try { case() } catch (failure: Throwable) { throw AssertionError("$name: ${failure.message}", failure) }
            }
        }
        println("A54_ONE_WINDOW_PASS")
    }

    // Requests

    private fun link(address: String = PAGE, target: Class<*> = BrowserEntrance::class.java, flags: Int = NEW) =
        Intent(Intent.ACTION_VIEW, Uri.parse(address)).apply { component = ComponentName("lemma", target.name); addFlags(flags) }

    private fun plain(target: Class<*> = BrowserEntrance::class.java, flags: Int = NEW) =
        Intent(Intent.ACTION_MAIN).apply { component = ComponentName("lemma", target.name); addFlags(flags) }

    /** Each way in which Lemma itself starts the browser with a request, and what the browser then has to open. */
    private val requests: Map<String, Pair<String, (Phone, Activity) -> Unit>> = mapOf(
        "a link from another app" to (PAGE to { phone, _ -> phone.startFrom(Caller.OTHER_APP, link()) }),
        "an own link" to (PAGE to { _, from -> check(BrowserEntry.open(from, PAGE)) }),
        "an own link with Private as default" to (PAGE to { phone, from ->
            phone.saved[BrowserLinks.KIT_KEY] = true
            check(BrowserEntry.open(from, PAGE))
        }),
        "a request of the workspace" to ("search" to { _, from ->
            BrowserActivity.waiting += "search"
            BrowserEntry.start(from, Intent(from, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN).addFlags(NEW)
                .putExtra(BrowserActivity.HOST_REQUEST, "search"))
        }),
        "a page from Private" to (PAGE to { phone, from ->
            phone.start(Intent(from, PersonalHandoffReceiver::class.java).setAction(PersonalHandoff.ACTION).addFlags(NEW)
                .putExtras(Bundle().apply { putBinder(PersonalHandoff.EXTRA, PersonalHandoff.Source(PAGE)) }), from)
        }),
        "a notification" to (REQUEST.toString() to { phone, from -> phone.startFrom(Caller.LEMMA, BrowserEntry.accessIntent(from, REQUEST)) }),
    )

    private fun phone(android: Int = 35): Pair<Phone, Activity> {
        val phone = Phone(android)
        phone.endProcess()
        BrowserActivity.all.clear()
        BrowserActivity.waiting.clear()
        BrowserChromePreferences.newTabsPrivate = true
        BrowserLinks.takeOwn(0)
        phone.startFrom(Caller.LEMMA, plain(MainActivity::class.java))
        phone.settle()
        return phone to checkNotNull(phone.front)
    }

    private fun Phone.open(from: Activity): BrowserActivity {
        check(BrowserEntry.open(from, null))
        settle()
        return checkNotNull(front as? BrowserActivity) { "The browser did not open" }
    }

    private fun Phone.openPrivate(from: Activity) {
        start(Intent(from, PrivateWindowActivity::class.java), from)
        settle()
        check(front is PrivateWindowActivity)
    }

    private fun Phone.browserStarts() = seen.count { it.component?.className == BrowserActivity::class.java.name }

    private fun Phone.check(done: List<String>, what: String) {
        check(BrowserActivity.all == done) { "$what: opened ${BrowserActivity.all}, not $done" }
        check(windows().size == 1) { "$what: ${windows().size} browser windows" }
        check(front is BrowserActivity) { "$what: ${front?.javaClass?.simpleName} is in front" }
        check(taskOf(checkNotNull(front))?.affinity == "lemma") { "$what: the browser is in another task" }
    }

    // Cases

    private fun fieldHandoff() {
        for (delay in listOf(false, true)) {
            val (phone, workspace) = phone()
            var action: Runnable? = null
            BrowserEntry.pageTransition { from, launch ->
                check(from === workspace)
                if (delay) action = launch
                delay
            }
            try {
                check(BrowserEntry.open(workspace, PAGE))
                if (delay) {
                    phone.settle()
                    check(phone.front === workspace && phone.browserStarts() == 0)
                    check(BrowserLinks.takeOwn(android.os.SystemClock.elapsedRealtime()) == null)
                    checkNotNull(action).run()
                }
                phone.settle()
                phone.check(listOf(PAGE), "Field handoff")
                check(phone.browserStarts() == 1)
            } finally {
                BrowserEntry.pageTransition(null)
            }
        }
    }

    private fun linkFromOutside() {
        val (phone, _) = phone()
        phone.startFrom(Caller.OTHER_APP, link())
        phone.settle()
        phone.check(listOf(PAGE), "cold")
        phone.startFrom(Caller.OTHER_APP, link(SECOND))
        phone.settle()
        phone.check(listOf(PAGE, SECOND), "warm")
        val starts = phone.seen.filter { it.component?.className == BrowserActivity::class.java.name }
        check(starts.size == 2 && starts.none { "example" in "${it.data} ${it.extras?.values}" }) { "Android saw an address" }
        check((phone.front as BrowserActivity).intent.run { action == Intent.ACTION_MAIN && data == null }) { "The window kept an address" }
        check(Log.lines.none { "example" in it }) { "An address was written to the log" }
    }

    private fun Phone.returnToWorkspace() {
        startFrom(Caller.LEMMA, plain(LemmaEntrance::class.java))
        settle()
        check(front === owner && owner != null)
    }

    private fun workspaceDoors() {
        val doors = mapOf("notification" to null, "widget" to "#/review", "timer" to "#/focus?finish=1",
            "link" to "#/notes/new", "sign-in" to "lemma://auth/callback", "share" to null, "icon" to null)
        for (android in VERSIONS) for ((door, data) in doors) {
            val (phone, workspace) = phone(android)
            val window = phone.open(workspace)
            phone.openPrivate(window)
            val private = checkNotNull(phone.privateWindow())
            val original = phone.taskOf(workspace)
            check(original === phone.taskOf(window) && private in checkNotNull(original).records)
            val entry = when {
                door == "icon" -> plain(MainActivity::class.java)
                door == "share" -> plain(LemmaEntrance::class.java).setAction("android.intent.action.SEND")
                data == null -> plain(LemmaEntrance::class.java)
                else -> link(if (data.startsWith("#")) "https://mymayankyadav.github.io/lemma/$data" else data,
                    LemmaEntrance::class.java)
            }
            if (door != "icon") entry.putExtra(MainActivity.DOOR, door)
            phone.startFrom(Caller.OTHER_APP, entry)
            phone.settle()
            check(phone.owner === workspace && phone.tasks.flatMap { it.records }.count {
                it.type == MainActivity::class.java && !it.finishing
            } == 1) { "$door: duplicate workspace on $android" }
            check(phone.privateWindow() === private && phone.windows().single().activity === window)
            check(phone.tasks.single { it.top != null } === original)
            if (door != "icon") {
                check(phone.front === workspace && (workspace as MainActivity).received == listOf(door))
                check(phone.seen.last().flags == (Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else check((workspace as MainActivity).received.isEmpty())
        }
    }

    private fun startsReachTheWindow() {
        for (android in VERSIONS) for ((name, request) in requests) {
            val (phone, workspace) = phone(android)
            val window = phone.open(workspace)
            phone.openPrivate(window)
            phone.returnToWorkspace()
            val before = phone.browserStarts()
            request.second(phone, workspace)
            phone.settle()
            phone.check(listOf(request.first), "$name, Android $android")
            // Android itself sends the start of a notification, so the open window cannot help with that one.
            check(name == "a notification" || phone.browserStarts() == before + 1) { "$name, Android $android: it took a second window" }
            check(phone.front === window) { "$name, Android $android: another window took it" }
            checkNotNull(phone.privateWindow()) { "$name, Android $android: the Private window closed" }
            phone.returnToWorkspace()
            phone.startFrom(Caller.OTHER_APP, plain())
            phone.settle()
            phone.check(listOf(request.first), "a plain start after $name, Android $android")
        }
    }

    private fun windowInAnotherTask() {
        for (open in listOf(false, true)) {
            val (phone, workspace) = phone()
            val window = if (open) phone.open(workspace) else null
            phone.startFrom(Caller.OTHER_APP, plain(OtherAppActivity::class.java))
            phone.settle()
            val other = checkNotNull(phone.front)
            // Without the permission this is what Android would do for another app.
            phone.start(link(target = BrowserActivity::class.java, flags = 0), other)
            phone.settle()
            phone.check(listOf(PAGE), "open=$open")
            check(window == null || phone.front === window) { "A second window opened beside the first" }
            check(phone.taskOf(other)?.records?.size == 1) { "The other app kept a browser window" }
        }
    }

    private fun windowBesideTheOpenOne() {
        for (android in VERSIONS) {
            val (phone, workspace) = phone(android)
            val window = phone.open(workspace)
            phone.openPrivate(window)
            // adb and Android start it by name with NEW_TASK alone, so Android puts a second one above Private.
            phone.startFrom(Caller.ADB, link(target = BrowserActivity::class.java))
            phone.settle()
            phone.check(listOf(PAGE), "Android $android")
            check(phone.front === window) { "Android $android: the second window stayed" }
            checkNotNull(phone.privateWindow())
        }
    }

    private fun windowIsRebuilt() {
        for (android in VERSIONS) for (privateAbove in listOf(true, false)) for ((name, request) in requests) {
            val what = "$name, Android $android, Private above: $privateAbove"
            val (phone, workspace) = phone(android)
            // An own link with the switch off stays in the first Intent of the window, which Android keeps.
            check(BrowserEntry.open(workspace, SECOND))
            phone.settle()
            if (privateAbove) phone.openPrivate(checkNotNull(phone.front))
            phone.returnToWorkspace()
            phone.endProcess()
            phone.show(MainActivity::class.java)
            request.second(phone, checkNotNull(phone.front))
            phone.settle()
            check(BrowserActivity.all == listOf(SECOND, request.first)) { "$what: opened ${BrowserActivity.all}" }
            check(phone.front is BrowserActivity) { "$what: ${phone.front?.javaClass?.simpleName} is in front" }
            // An older window that Android had not rebuilt closes by itself once its turn comes.
            phone.rebuildOlderWindows()
            check(phone.windows().size == 1 && BrowserActivity.all == listOf(SECOND, request.first)) { "$what: the older window stayed or repeated" }
            check(!privateAbove || phone.privateWindow() != null) { "$what: the Private window closed" }
        }
    }

    private fun nothingRunsTwice() {
        for (saved in listOf(true, false)) for ((name, request) in requests) {
            // Without a saved state Android repeats the first start. As before, that asks for the same review again, and
            // an own link with the switch off is still in that Intent.
            if (!saved && (name == "an own link" || name == "a notification")) continue
            val (phone, workspace) = phone()
            request.second(phone, workspace)
            phone.settle()
            phone.endProcess(saved)
            phone.show(BrowserActivity::class.java)
            check(BrowserActivity.all.size == 1 && phone.windows().size == 1) { "$name, saved=$saved: ${BrowserActivity.all}" }
            check(phone.front is BrowserActivity) { "$name, saved=$saved: the browser closed" }
        }
    }

    private fun rebuiltWindowHasNoRequest() {
        val (_, workspace) = phone()
        val back = object : BrowserWindows.Window {
            override val context get() = workspace
            override val task = 7
            override val first = true
            override val inBrowserTask = true
            override fun start(intent: Intent) = error("It started something")
            override fun close() = error("It closed")
        }
        val request = checkNotNull(BrowserWindows.created(back, link().putExtra(BrowserActivity.HOST_REQUEST, "search"), rebuilt = true))
        check(request.action == Intent.ACTION_MAIN && request.data == null && request.extras?.keySet().isNullOrEmpty()) { "It got its request again" }
        BrowserWindows.closed(back)
    }

    private fun clearedTask() {
        val (phone, workspace) = phone()
        val window = phone.open(workspace)
        val before = phone.seen.size
        phone.startFrom(Caller.ADB, link(target = BrowserActivity::class.java, flags = NEW or CLEAR))
        phone.settle()
        phone.check(listOf(PAGE), "cleared")
        check(phone.front !== window && phone.seen.size == before + 1) { "The link took a second start" }
        phone.startFrom(Caller.OTHER_APP, link(SECOND, flags = NEW or CLEAR))
        phone.settle()
        phone.check(listOf(PAGE, SECOND), "after")
    }

    private fun otherAppsByName() {
        val (phone, workspace) = phone()
        val window = phone.open(workspace)
        phone.openPrivate(window)
        val front = phone.front
        for (target in listOf(BrowserActivity::class.java, PrivateWindowActivity::class.java, PersonalHandoffReceiver::class.java)) {
            for (intent in listOf(plain(target), link(target = target), plain(target, NEW or CLEAR), link(target = target, flags = NEW or CLEAR))) {
                check(runCatching { phone.startFrom(Caller.OTHER_APP, intent) }.exceptionOrNull() is SecurityException) { "$target started" }
            }
        }
        // Through the entrance it can open a link and show Personal, and close nothing.
        for (intent in listOf(plain(flags = NEW or CLEAR), link(flags = NEW or CLEAR))) {
            phone.startFrom(Caller.OTHER_APP, intent)
            phone.settle()
            check(phone.front === window && phone.privateWindow()?.activity === front) { "The entrance changed the windows" }
        }
        phone.check(listOf(PAGE), "through the entrance")
    }

    private fun forgedRequests() {
        val forged = listOf(PersonalHandoff.EXTRA, PersonalHandoffPayload.TICKET.key, BrowserRequest.KEY).flatMap { name ->
            listOf(Intent.ACTION_MAIN, PersonalHandoff.ACTION, null).map { action ->
                Intent(action).putExtras(Bundle().apply { putBinder(name, Binder()) })
            }
        } + Intent(PersonalHandoff.ACTION) + Intent(PersonalHandoff.ACTION, Uri.parse(PAGE)) +
            Intent(Intent.ACTION_VIEW, Uri.parse("javascript:alert(1)")) + Intent(Intent.ACTION_VIEW, Uri.parse("content://lemma/x")) +
            Intent(Intent.ACTION_VIEW)
        for (open in listOf(false, true)) for (intent in forged) for (target in listOf(BrowserActivity::class.java, BrowserEntrance::class.java)) {
            val (phone, workspace) = phone()
            val window = if (open) phone.open(workspace).also { phone.openPrivate(it) } else null
            val waiting = BrowserRequest.keep(workspace, Intent(Intent.ACTION_VIEW, Uri.parse(SECOND)), false)
            // Even a caller that gets past the permission reaches no page, no waiting request and no Private window.
            phone.startFrom(Caller.ADB, Intent(intent.action, intent.data).apply {
                intent.extras?.let(::putExtras)
                component = ComponentName("lemma", target.name)
                addFlags(NEW)
            })
            phone.settle()
            val what = "${intent.action} ${intent.data} ${intent.extras?.keySet()} to ${target.simpleName}, open=$open"
            check(BrowserActivity.all.isEmpty()) { "$what opened ${BrowserActivity.all}" }
            check(phone.windows().size <= 1 && (window == null || phone.windows().single().activity === window)) { "$what: windows" }
            check(!open || phone.privateWindow() != null) { "$what closed the Private window" }
            check(BrowserRequest.take(waiting) != null) { "$what used a waiting request" }
        }
    }

    private fun entranceTakesTheAddressOnly() {
        val (phone, workspace) = phone()
        BrowserActivity.waiting += "search"
        phone.startFrom(Caller.OTHER_APP, link().putExtra(BrowserActivity.HOST_REQUEST, "search")
            .putExtra("io.github.mymayankyadav.lemma.life.ACCESS_REQUEST", REQUEST.toString()))
        phone.settle()
        phone.startFrom(Caller.OTHER_APP, plain().putExtra(BrowserActivity.HOST_REQUEST, "search")
            .putExtra("io.github.mymayankyadav.lemma.life.ACCESS_REQUEST", REQUEST.toString()))
        phone.settle()
        phone.check(listOf(PAGE), "with extras")
        check("search" in BrowserActivity.waiting && phone.taskOf(workspace) != null) { "It used a request of the workspace" }
    }

    private fun settingIsTurnedOff() {
        val (phone, workspace) = phone()
        val window = phone.open(workspace)
        phone.openPrivate(window)
        BrowserChromePreferences.newTabsPrivate = false
        // The Kit answers with its flags while both windows are open. Without them Private is a separate window, as in A52.
        requests.getValue("a page from Private").second(phone, checkNotNull(phone.front))
        phone.settle()
        if (PersonalHandoff.oneWindow) phone.check(listOf(PAGE), "setting off") else check(BrowserActivity.all.isEmpty()) { "It opened a page" }
        checkNotNull(phone.privateWindow())
    }

    private fun noCircle() {
        val (phone, _) = phone()
        // A window that Android always puts into a strange task may not send its request round for ever.
        var starts = 0
        val lost = object : BrowserWindows.Window {
            override val context get() = checkNotNull(phone.front)
            override val task = 99
            override val first = false
            override val inBrowserTask = false
            override fun start(intent: Intent) = Unit
            override fun close() { starts++ }
        }
        check(BrowserWindows.created(lost, link(), rebuilt = false) == null && starts == 1)
        val passed = BrowserRequest.keep(lost.context, link(), true)
        check(BrowserWindows.created(lost, passed, rebuilt = false)?.dataString == PAGE && starts == 1) { "It passed the request on again" }
        BrowserWindows.closed(lost)
    }

    private fun oneUse() {
        val (_, workspace) = phone()
        val first = BrowserRequest.keep(workspace, link(), false)
        check(BrowserRequest.take(first)?.intent?.dataString == PAGE && BrowserRequest.take(first) == null) { "A request opened twice" }
        val kept = List(BrowserRequest.LIMIT + 1) { BrowserRequest.keep(workspace, link("$SECOND/$it"), false) }
        check(BrowserRequest.take(kept.first()) == null) { "Requests that no window took are kept for ever" }
        check(kept.drop(1).mapIndexed { index, it -> BrowserRequest.take(it)?.intent?.dataString == "$SECOND/${index + 1}" }.all { it })
    }

    private fun cannotStart() {
        val (phone, workspace) = phone()
        phone.missing = true
        check(!BrowserEntry.open(workspace, PAGE) && !BrowserEntry.open(workspace, null))
    }

    private val REQUEST: UUID get() = UUID.fromString("00000000-0000-4000-8000-000000000054")
}
