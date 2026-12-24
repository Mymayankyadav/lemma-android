// The companion script compiles these window doubles with the installed Kit lifecycle,
// pause mapping, runtime bridge and Android host observer. No Android UI or signing here.
// A38DecisionTest separately exercises the real binding, card, epoch and focus handoff.
class Context
class Bundle
class Intent(val action: String) { companion object { const val ACTION_SCREEN_OFF = "screen_off" } }
class IntentFilter(action: String)
abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
class KeyguardManager { var isKeyguardLocked = false }
class PowerManager { var isInteractive = true }
class ViewTreeObserver {
    fun interface OnGlobalLayoutListener { fun invoke() }
    fun addOnGlobalLayoutListener(observer: OnGlobalLayoutListener) {}
    fun removeOnGlobalLayoutListener(observer: OnGlobalLayoutListener) {}
}
class View {
    companion object { const val VISIBLE = 0 }
    val viewTreeObserver = ViewTreeObserver()
}
class Window { val decorView = View() }
class Looper { companion object { fun getMainLooper() = Looper() } }
class Handler(looper: Looper) {
    fun post(fn: () -> Unit) = fn()
    fun removeCallbacksAndMessages(thing: Any?) {}
}
class Application {
    interface ActivityLifecycleCallbacks {
        fun onActivityResumed(activity: Activity)
        fun onActivityPaused(activity: Activity)
        fun onActivityStopped(activity: Activity)
        fun onActivityDestroyed(activity: Activity)
        fun onActivityStarted(activity: Activity)
        fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?)
        fun onActivitySaveInstanceState(activity: Activity, outState: Bundle)
    }
    fun registerActivityLifecycleCallbacks(listener: ActivityLifecycleCallbacks) {}
    fun unregisterActivityLifecycleCallbacks(listener: ActivityLifecycleCallbacks) {}
}
class Activity {
    var isFinishing = false
    var isDestroyed = false
    var isInPictureInPictureMode = false
    var focused = true
    fun hasWindowFocus() = focused
    val application = Application()
    val window = Window()
    lateinit var receiver: BroadcastReceiver
    val power = PowerManager()
    val keyguard = KeyguardManager()
    fun registerReceiver(listener: BroadcastReceiver, filter: IntentFilter) { receiver = listener }
    fun unregisterReceiver(listener: BroadcastReceiver) {}
    fun <T> getSystemService(type: Class<T>): T =
        type.cast(if (type == KeyguardManager::class.java) keyguard else power)
}
class DriveGeckoView(val activity: Activity) {
    var ownerAction: ((PauseReason) -> Unit)? = null
    var detachedAction: (() -> Unit)? = null
    var windowFocusAction: ((Boolean) -> Unit)? = null
    var securePromptOwnsFocus: (() -> Boolean)? = null
    var isAttachedToWindow = true
    var windowVisibility = View.VISIBLE
    var isShown = true
    var isEnabled = true
    fun hasWindowFocus() = activity.focused
    fun keyboardVisible() = false
    fun focus(value: Boolean) { activity.focused = value; checkNotNull(windowFocusAction)(value) }
}
class PasskeyPrompt {
    var awaitingNativeWindow = false
    fun observeWindowFocus(focused: Boolean) {}
}
class DriveState(val mode: DriveMode)
class GeckoDriveSeat {
    var hostOwnsKeepScreenOn = false
    lateinit var hostState: (DriveState) -> Unit
    lateinit var hostResumeRequest: () -> Unit
    lateinit var hostStopRequest: () -> Unit
    lateinit var hostSiteAccessAuthenticating: () -> Boolean
}
class Task {
    var livePrompt = true
    fun authenticating() = livePrompt
}
object InstalledRuleEvaluation {
    var active = false
    fun siteAccessAuthenticating(engine: Any) = active
}

private fun checkExistingSitePrompt() {
    val view = DriveGeckoView(Activity())
    val reasons = mutableListOf<PauseReason>()
    val lifecycle = DriveLifecycle(view.activity, view, reasons::add)
    val seat = GeckoDriveSeat()
    Host(seat, null, false).observeState({}, {}, {})
    lifecycle.siteAccessAuthenticating = { seat.hostSiteAccessAuthenticating() }
    InstalledRuleEvaluation.active = true
    view.focus(false)
    check(!lifecycle.isAvailable() && reasons.isEmpty())
    InstalledRuleEvaluation.active = false
    view.focus(true)
    view.focus(false)
    check(reasons == listOf(PauseReason.LEFT))
    lifecycle.close()
}

fun main() {
    checkExistingSitePrompt()
    for (scenario in listOf("unlinked", "inactive", "closed", "screen-off", "pause", "stop", "keyguard", "PiP", "prompt")) {
        val activity = Activity()
        val view = DriveGeckoView(activity)
        val reasons = mutableListOf<PauseReason>()
        val lifecycle = DriveLifecycle(activity, view, reasons::add)
        val task = if (scenario == "unlinked") null else Task()
        if (scenario == "inactive") task!!.livePrompt = false
        val seat = GeckoDriveSeat()
        Host(seat, task, scenario == "closed").observeState({}, {}, {})
        lifecycle.siteAccessAuthenticating = { seat.hostSiteAccessAuthenticating() }
        check(lifecycle.isAvailable())
        when (scenario) {
            "screen-off" -> activity.receiver.onReceive(Context(), Intent(Intent.ACTION_SCREEN_OFF))
            "pause" -> lifecycle.onActivityPaused(activity)
            "stop" -> lifecycle.onActivityStopped(activity)
            "keyguard" -> { activity.keyguard.isKeyguardLocked = true; view.focus(false) }
            "PiP" -> lifecycle.onPictureInPictureModeChanged(true)
            else -> view.focus(false)
        }
        if (scenario == "prompt") {
            check(!lifecycle.isAvailable())
            view.focus(true)
            check(lifecycle.isAvailable())
            check(reasons.isEmpty()) { "live signed task prompt retired Drive during transient focus loss: $reasons" }
            task!!.livePrompt = false
            view.focus(false)
            check(reasons == listOf(PauseReason.LEFT))
        } else {
            val expected = when (scenario) {
                "keyguard", "screen-off" -> PauseReason.LOCKED
                "PiP" -> PauseReason.PICTURE_IN_PICTURE
                else -> PauseReason.LEFT
            }
            check(reasons == listOf(expected)) { "$scenario: $reasons" }
        }
        println("A38 native prompt $scenario ok")
        lifecycle.close()
    }
}
