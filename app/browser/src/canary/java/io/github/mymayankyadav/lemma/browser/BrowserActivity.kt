package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.ActivityManager
import io.github.mymayankyadav.lemma.browser.activity.LocalSites
import io.github.mymayankyadav.lemma.browser.activity.SiteWindow
import io.github.mymayankyadav.lemma.browser.activity.ledger.WindowState
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Insets
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import io.github.mymayankyadav.lemma.browser.drive.AndroidWorkflowHost
import io.github.mymayankyadav.lemma.browser.drive.WorkflowRuntime
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowAuthority
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowBinding
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowProgram
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowRunner
import io.github.mymayankyadav.lemma.browser.features.CompanionPersonalWatch
import io.github.mymayankyadav.lemma.browser.features.DriveTaskController
import io.github.mymayankyadav.lemma.browser.features.DriveTasksRow
import io.github.mymayankyadav.lemma.browser.features.BrowserFeatureContext
import io.github.mymayankyadav.lemma.browser.features.BrowserFeatures
import io.github.mymayankyadav.lemma.browser.features.LemmaCaptures
import io.github.mymayankyadav.lemma.browser.journey.InstalledJourneySources
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess
import io.github.mymayankyadav.lemma.browser.journey.WorkflowGates
import io.github.mymayankyadav.lemma.browser.local.AndroidLocalFiles
import io.github.mymayankyadav.lemma.browser.local.resource.LocalTabPort
import io.github.mymayankyadav.lemma.browser.local.resource.MediaKind
import io.github.mymayankyadav.lemma.browser.local.resource.PickerAdmission
import io.github.mymayankyadav.lemma.browser.local.resource.PickerReplies
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPolicy
import io.github.mymayankyadav.lemma.browser.session.RetainedSessionSeat
import io.github.mymayankyadav.lemma.browser.session.V12DriveColors
import io.github.mymayankyadav.lemma.browser.session.GeckoKitCommands
import io.github.mymayankyadav.lemma.browser.session.GeckoKitHistory
import io.github.mymayankyadav.lemma.browser.session.GeckoKitSeat
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway.BrowserBinding
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBinding
import io.github.mymayankyadav.lemma.browser.session.NotificationRequestDelivery
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.agent.PauseReason
import org.lemma.browser.approvals.DriveSetupPreset
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledDriveRuntime.SeatRuntime
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuHost
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.PrivateWindowActivity
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.companion.CompanionFilePicker
import org.lemma.browser.shell.history.HistoryStore
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.profiles.PersonalHandoff
import org.lemma.browser.shell.settings.BrowserSettingsHost
import org.mozilla.geckoview.GeckoSession
import java.lang.ref.WeakReference
import java.net.URI
import java.time.Duration
import java.time.Instant
import io.github.mymayankyadav.lemma.browser.features.CompanionRequest
import io.github.mymayankyadav.lemma.browser.features.CompanionCore
import org.lemma.browser.approvals.BrowserSurfaceHost
import org.lemma.browser.approvals.look.Assistant
import org.lemma.browser.approvals.BrowserSurfaceOptions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Owns the Kit's personal browser and the phone's supervised session surface. */
class BrowserActivity : Activity(), BrowserSurfaceHost {
    private var lineLook = false
    private var sessionName: CompanionRequest? = null
    private var refreshPersonal = false

    override val browserSurfaceOptions: BrowserSurfaceOptions
        get() = BrowserSurfaceOptions(enabled = lineLook, v12 = lineLook, line = lineLook)

    private class Guarded(
        val ticket: CompletableFuture<Unit>,
        var binding: BrowserBinding,
        val policy: AtomicReference<BrowserSessionPolicy?>,
        val retained: RetainedSessionSeat<GeckoKitSeat>,
        val runtime: SeatRuntime,
        var commands: GeckoKitCommands,
        var activated: Boolean = false,
    ) {
        val seat get() = retained.value
        var confirmedAssistant: (() -> Assistant)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var page: FrameLayout
    private lateinit var ownerLink: OwnerLinkPrompt
    private lateinit var whatItSaw: Button
    private lateinit var pane: BrowserSessionPane
    private lateinit var gateway: InstalledBrowserGateway
    private var browser: ManualTabView? = null
    private var features: AutoCloseable? = null
    private var featureContext: BrowserFeatureContext? = null
    private var siteWindow: SiteWindow? = null
    private var started = false
    private var resumeFromWorkspace = false
    private var asideAvailable = false
    private var asideSession: java.util.UUID? = null
    private var puttingAside = false
    private var awaitingPicture = false
    private var preview: PagePull? = null
    private var previewRequested = false
    private var pullDistance = 0f
    private var startShare = 0f
    private var menuRowWhenFocused: Runnable? = null
    private lateinit var fileRequests: BrowserFileRequests
    private var localFiles: AndroidLocalFiles? = null
    private var journeySources: AutoCloseable? = null
    private var journeySubscription: AutoCloseable? = null
    private var localTabVisible = false
    private var parkedBrowser: ManualTabView? = null
    private var guarded: Guarded? = null
    private var workflow: AndroidWorkflowHost? = null
    internal var driveController: DriveTaskController? = null
        private set
    private var companionWatch: CompanionPersonalWatch? = null
    private val companionSetup = BrowserSessionHost.Setup(Mode.WATCH, null, null, "Watch this tab with Companion", "research", false)
    private var guardMode = DriveMode.STOPPED
    private var mounting: CompletableFuture<Unit>? = null
    private var openingGuard = false
    private var restoringManual = false
    private var destroyed = false
    private var incomingAddress: String? = null
    private var incomingFromLemma = false
    private var incomingPersonal: PersonalOpen<PersonalHandoff.ReceivedPersonalOpen>? = null
    private var personalTabs: SharedPersonalTabs? = null
    private val releasedPersonal = linkedMapOf<GeckoSession, String?>()
    private var incomingPersonalTab: String? = null
    private var fromMini = false
    private var miniBack: AutoCloseable? = null
    private val hostRequests = linkedSetOf<String>()
    private lateinit var accessDelivery: NotificationRequestDelivery<InstalledBrowserGateway.PendingRequest?>
    // A32: the kit's v12 look (A28 copies Beta testing into it). The kit redraws its own chrome when it changes.
    private var v12Look = false
    private var chromeLook: SharedPreferences? = null
    private val lookChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == BrowserChromePreferences.KEY_V12_LOOK ||
            key == BrowserChromePreferences.KEY_LINE_LOOK) applyLook()
    }
    private var pictureInPictureButton: View? = null
    private var pictureInPictureRow: ManualTabView? = null
    private var driveTasksRow: ManualTabView? = null
    private var sessionRows: MenuHost? = null
    private val thisWindow = object : BrowserWindows.Window {
        override val context get() = this@BrowserActivity
        override val task get() = taskId
        override val first get() = isTaskRoot
        override val inBrowserTask get() = inBrowserTask()
        override fun start(intent: Intent) {
            startActivity(intent)
            @Suppress("DEPRECATION")
            if (intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0) overridePendingTransition(0, 0)
        }
        override fun close() = finish()
    }
    private val watchRow: (MenuContext) -> Unit = { openMenuSetup(Mode.WATCH) }
    private val driveRow: (MenuContext) -> Unit = { openMenuSetup(Mode.DRIVE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileRequests = BrowserFileRequests(savedInstanceState?.getInt(STATE_FILE_PICKER, BrowserFileRequests.FIRST)
            ?: BrowserFileRequests.FIRST)
        val request = BrowserWindows.created(thisWindow, intent, rebuilt = savedInstanceState != null) ?: return
        val launch = parseLaunch(request)
        if (launch == null || !BrowserEntry.isAvailable(this)) {
            finish()
            return
        }

        BrowserLinks.newTabsPrivate(this) // Before the Kit reads the setting.
        // This window is singleTop, so Private tabs can share its task (B60).
        BrowserChromePreferences(this).run { if (!oneWindow) oneWindow = true }
        PersonalHandoff.registerHost(this, PersonalHandoffReceiver.component(this))

        // A one-use handoff was minted by an already enabled live mini host. Finish that
        // transfer even when this Activity has a different resource configuration.
        resumeFromWorkspace = savedInstanceState?.getBoolean(RETURN_TO_BUTTON) ?: BrowserEntry.fromWorkspace(request)
        val transferred = PersonalBrowserSession.takeFull(request)
        if (transferred != null || PersonalBrowserSession.enabled(this)) {
            personalTabs = PersonalBrowserSession.registry(this)
            incomingPersonalTab = transferred ?: savedInstanceState?.getString(MINI_RETURN_TAB)
            if (incomingPersonalTab != null || savedInstanceState?.getBoolean(RETURN_TO_MINI) == true) enableMiniBack()
            PersonalBrowserSession.parksMiniForFull()
        }

        page = FrameLayout(this)
        ownerLink = OwnerLinkPrompt(this)
        gateway = InstalledBrowserGateway(this, { browser?.selectedPersonalTab()?.address },
            { binding, current ->
                if (binding.setup !== companionSetup) mountGuarded(binding, current)
                else {
                    val mounted = CompletableFuture<Unit>()
                    main.post {
                        val watch = companionWatch
                        if (watch == null || !current()) mounted.completeExceptionally(IllegalStateException("Watch ended"))
                        else watch.mount(binding, current).whenComplete { value, error ->
                            if (error == null) mounted.complete(value) else mounted.completeExceptionally(error)
                        }
                    }
                    mounted
                }
            }, ::cancelGuarded, ::pauseGuarded)
        pane = BrowserSessionPane(this, gateway, object : BrowserSessionHost.Kit {
            override fun execute(work: Work): CompletableFuture<Outcome> {
                companionWatch?.let { return it.execute(work) }
                if (work.command().kind() == Kind.ACT) dismissOwnerLink()
                return guarded?.commands?.execute(work) ?: CompletableFuture.completedFuture(Outcome.refused("offline"))
            }

            override fun offered(permit: Permit, line: BrowserSessionHost.Attach) {
                companionWatch?.offered(permit, line)
            }

            override fun confirmKnownAttach(work: Work): CompletableFuture<Boolean>? =
                companionWatch?.let { pane.confirmKnownChat() }

            override fun mayAttach(work: Work): Boolean = companionWatch?.mayAttach(work) ?: true

            override fun attachAccepted(work: Work) { companionWatch?.accepted(work) }

            override fun pause() {
                companionWatch?.paused() ?: pauseGuarded()
            }

            override fun end() {
                companionWatch?.ended() ?: cancelGuarded()
            }
        }, gateway::hasStartPage)
        accessDelivery = NotificationRequestDelivery(gateway::pendingRequest, { !destroyed && pane.visibleAndUnlocked() },
            { request, failure ->
                if (request != null && request.current()) pane.request(request.access)
                else pane.requestUnavailable(failure)
            }, main::post)
        whatItSaw = Button(this).apply {
            setText(R.string.lemma_browser_what_it_saw)
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener {
                if (pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage()) SiteAccessBinding.openAudit(this@BrowserActivity)
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(whatItSaw, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(pane, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnApplyWindowInsetsListener(::browserInsets)
        }
        pane.setNotificationsAvailable(AndroidLifeGateway.instance()?.notificationsConfigured() == true)
        pane.setOnLaunchChanged { syncSessionRows() }
        chromeLook = applicationContext.getSharedPreferences(BrowserChromePreferences.FILE_NAME, Context.MODE_PRIVATE).also {
            it.registerOnSharedPreferenceChangeListener(lookChanged)
        }
        applyLook()
        setContentView(root)
        if (savedInstanceState == null) {
            takeLink(launch)
            accessDelivery.request(BrowserEntry.accessRequest(request))
        }
        savedInstanceState?.getStringArrayList(STATE_HOST_REQUESTS)?.let { hostRequests.addAll(it) }
        BrowserSearch.requestId(request)?.let { hostRequests.add(it) }
        activeBrowser = WeakReference(this)
        driveController = DriveTaskController.create(this, pane, page, {
            guarded?.takeIf { it.activated && guardMode == DriveMode.DRIVING }?.seat
        }) {
            val shell = browser
            if (shell != null && features != null && !openingGuard && guarded == null && companionWatch == null) {
                closeFeatures()
                attachFeatures(shell)
            }
        }
        restoreBrowser()
    }

    /** The window's own Intent never keeps an address. */
    private fun parseLaunch(launch: Intent): BrowserIntent? {
        if (launch.action != PersonalHandoff.ACTION) return BrowserIntent.parse(launch.action, launch.dataString)?.also {
            setIntent(if (it.standalone()) Intent(this, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN) else launch)
        }
        val transfer = PersonalHandoffReceiver.take(launch) ?: return null
        if (!PersonalHandoffReceiver.accepts(this)) {
            transfer.cancel()
            return null
        }
        incomingPersonal?.cancel()
        incomingPersonal = transfer
        incomingAddress = null
        setIntent(Intent(this, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN))
        return BrowserIntent(null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        menuRowWhenFocused = null
        if (!::pane.isInitialized) return
        val request = BrowserWindows.startedAgain(intent)
        val launch = parseLaunch(request) ?: return
        resumeFromWorkspace = BrowserEntry.fromWorkspace(request)
        if (request.action == PersonalHandoff.ACTION) {
            pane.ownerTookOver()
            deliverHostRequests()
            return
        }
        if (personalTabs != null) {
            val incoming = PersonalBrowserSession.takeFull(request)
            if (incoming != null) {
                incomingPersonalTab = incoming
                enableMiniBack()
                PersonalBrowserSession.parksMiniForFull()
                pane.ownerTookOver()
                openIncomingTab()
            }
        }
        if (takeLink(launch)) {
            incomingPersonal?.cancel()
            incomingPersonal = null
            pane.ownerTookOver()
            openIncomingAddress()
        }
        BrowserSearch.requestId(request)?.let {
            pane.ownerTookOver()
            hostRequests.add(it)
        }
        accessDelivery.request(BrowserEntry.accessRequest(request))
        deliverAccessRequest()
        deliverHostRequests()
    }

    override fun onStart() {
        super.onStart()
        started = true
        featureContext?.mediaForeground?.invoke(true)
    }

    override fun onLowMemory() {
        localFiles?.releasePreviews()
        super.onLowMemory()
    }

    override fun onStop() {
        started = false
        featureContext?.mediaForeground?.invoke(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (::pane.isInitialized) pane.returned()
        refreshPersonalLook()
        if (RunningHooks.enabled(this)) {
            if (::page.isInitialized) RunningHost.returned(page) {
                val active = personalTabs?.activePersonalId()
                val shown = active?.let { personalTabs?.knownPage(it) }
                destroyed || isFinishing || guarded != null || localTabVisible ||
                    browser != null && incomingPersonalTab == null && (shown == null || !shown.loading)
            }?.let { incomingPersonalTab = it }
            asideSession = null
            puttingAside = false
        }
        if (personalTabs != null) {
            PersonalBrowserSession.parksMiniForFull()
            browser?.refreshSharedTabs()
            openIncomingTab()
        }
        if (::pane.isInitialized) {
            pane.setResumed(true)
            attachJourneySources()
            localFiles?.foreground(hasWindowFocus() && pane.visibleAndUnlocked())
            siteWindow?.refresh()
            driveController?.resume()
            deliverAccessRequest()
            deliverHostRequests()
        }
    }

    override fun onPause() {
        if (awaitingPicture) cancelAside()
        clearPull()
        RunningHost.hidden()
        localFiles?.foreground(false)
        workflow?.close()
        featureContext?.stopProvenance?.invoke()
        menuRowWhenFocused = null
        driveController?.pause()
        if (::pane.isInitialized) pane.setResumed(false)
        siteWindow?.refresh()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        (browser ?: parkedBrowser)?.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity) workflow?.close()
        if (!isTopResumedActivity) featureContext?.stopProvenance?.invoke()
        if (::pane.isInitialized) {
            pane.setTopResumed(isTopResumedActivity)
            localFiles?.foreground(isTopResumedActivity && hasWindowFocus() && pane.visibleAndUnlocked())
            siteWindow?.refresh()
            if (isTopResumedActivity) {
                deliverAccessRequest()
                deliverHostRequests()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        localFiles?.foreground(hasFocus && ::pane.isInitialized && pane.visibleAndUnlocked())
        if (!hasFocus) workflow?.close()
        siteWindow?.refresh()
        if (hasFocus && ::pane.isInitialized) main.post {
            refreshPersonalLook()
            attachJourneySources()
            deliverAccessRequest()
            deliverHostRequests()
            val pending = menuRowWhenFocused
            menuRowWhenFocused = null
            pending?.run()
        }
    }

    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, configuration: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, configuration)
        if (!::pane.isInitialized) return
        if (inPictureInPicture) {
            localFiles?.foreground(false)
            workflow?.close()
            featureContext?.stopProvenance?.invoke()
            pane.enteredPictureInPicture()
        }
        pane.visibility = if (inPictureInPicture) View.GONE else View.VISIBLE
        browser?.onPictureInPictureModeChanged(inPictureInPicture)
    }

    @Deprecated("Use Android's back dispatcher where available")
    override fun onBackPressed() {
        if (handleBrowserBack()) return
        if (browser != null || parkedBrowser != null) leave() else super.onBackPressed()
    }

    /** Private tabs can stand behind this window. While they do, the whole browser steps back and none is uncovered. */
    private fun leave() = (browser ?: parkedBrowser)?.leaveBrowser() ?: finish()

    override fun finish() {
        BrowserWindows.closed(thisWindow)
        super.finish()
    }

    /** Any of the three windows can be the first one in Lemma’s task. */
    private fun inBrowserTask(): Boolean {
        if (isTaskRoot) return true
        @Suppress("DEPRECATION") // Android 10 renamed it to taskId.
        val task = getSystemService(ActivityManager::class.java)?.appTasks.orEmpty()
            .mapNotNull { runCatching { it.taskInfo }.getOrNull() }.firstOrNull { it.id == taskId }
        return task?.baseActivity in setOf(ComponentName(packageName, LemmaCaptures.WORKSPACE_ACTIVITY),
            ComponentName(this, BrowserActivity::class.java),
            ComponentName(this, PrivateWindowActivity::class.java))
    }

    private fun handleBrowserBack(): Boolean {
        if (::ownerLink.isInitialized && ownerLink.visibility == View.VISIBLE) {
            dismissOwnerLink()
            return true
        }
        if (localFiles?.back() == true) return true
        if (driveController?.returnToSearch() == true) return true
        if (driveController?.dismiss() == true) return true
        if (guarded?.seat?.view?.dismissSheet() == true) {
            if (mounting != null) pane.ownerTookOver()
            return true
        }
        if (resumeFromWorkspace && !fromMini && asideAvailable && RunningHooks.enabled(this)) return putAside()
        if (!fromMini || openingGuard || guarded != null) return false
        val id = incomingPersonalTab ?: browser?.selectedOrdinaryTabId() ?: return false
        return returnToMini(id)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (hostRequests.isNotEmpty()) outState.putStringArrayList(STATE_HOST_REQUESTS, ArrayList(hostRequests))
        outState.putInt(STATE_FILE_PICKER, fileRequests.nextCode)
        outState.putBoolean(RETURN_TO_MINI, fromMini)
        outState.putBoolean(RETURN_TO_BUTTON, resumeFromWorkspace)
        if (fromMini) outState.putString(MINI_RETURN_TAB, incomingPersonalTab ?: browser?.selectedOrdinaryTabId())
    }

    override fun onDestroy() {
        destroyed = true
        workflow?.close()
        workflow = null
        discardReleasedPersonal()
        incomingPersonal?.cancel()
        incomingPersonal = null
        if (activeBrowser.get() === this) activeBrowser.clear()
        BrowserWindows.closed(thisWindow)
        try {
            chromeLook?.unregisterOnSharedPreferenceChangeListener(lookChanged)
            miniBack?.close()
            miniBack = null
            if (!isChangingConfigurations) hostRequests.forEach(BrowserSearch::abandon)
            hostRequests.clear()
            if (::accessDelivery.isInitialized) accessDelivery.close()
            driveController?.close()
            driveController = null
            if (::pane.isInitialized) pane.close()
            cancelGuarded()
        } finally {
            try {
                try { closeFeatures() } finally {
                    val active = browser
                    val parked = parkedBrowser
                    browser = null
                    parkedBrowser = null
                    try { active?.close() } finally { parked?.close() }
                }
            } finally {
                try { if (::gateway.isInitialized) gateway.close() } finally { super.onDestroy() }
            }
        }
    }

    private fun deliverAccessRequest() {
        if (::accessDelivery.isInitialized) accessDelivery.visibilityChanged()
        if (::whatItSaw.isInitialized) {
            whatItSaw.visibility = if (SiteAccessBinding.auditAvailable()) View.VISIBLE else View.GONE
            whatItSaw.isEnabled = pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage()
        }
    }

    private fun deliverHostRequests() {
        if (!destroyed && pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage()) driveController?.deliverInbox()
        if (destroyed || openingGuard || mounting != null || parkedBrowser != null) return
        val shell = browser ?: return
        if (pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage() && personalTabs?.canDisplay != false) {
            incomingPersonal?.let { transfer ->
                incomingPersonal = null
                val opened = transfer.select(SystemClock.elapsedRealtime()) { request ->
                    // The Kit checks the original deadline and coordinates both trays for a switch.
                    PersonalHandoffReceiver.accepts(this) && request.openIn(shell)
                }
                if (!opened) PersonalHandoffReceiver.rejected()
            }
        }
        while (hostRequests.isNotEmpty() && pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage()) {
            val id = hostRequests.first()
            hostRequests.remove(id)
            BrowserSearch.deliver(id, shell)
        }
    }

    // Kit can release a tab during close or after secure-delivery teardown. Never attach
    // an ordinary view before the guard has been disabled and the manual shell resumed.
    private fun receivePersonalTab(session: GeckoSession, location: URI?) {
        if (destroyed || isFinishing) {
            if (session.isOpen) session.close()
            return
        }
        releasedPersonal[session] = location?.toASCIIString()
        browser?.let(::attachReleasedPersonal)
    }

    private fun attachReleasedPersonal(shell: ManualTabView) {
        val registry = personalTabs ?: return
        if (guarded != null || !registry.canDisplay || browser !== shell) return
        for ((session, location) in releasedPersonal.toMap()) {
            releasedPersonal.remove(session)
            val attached = runCatching { registry.adoptPersonal(session, location, shell) }.getOrDefault(false)
            if (!attached && session.isOpen) session.close()
        }
    }

    private fun discardReleasedPersonal() {
        releasedPersonal.keys.forEach { if (it.isOpen) it.close() }
        releasedPersonal.clear()
    }

    private fun restoreBrowser() {
        if (destroyed || isFinishing || browser != null || restoringManual || openingGuard || guarded != null) return
        restoringManual = true
        InstalledDriveRuntime.enableManualBrowsing(this).thenCompose {
            personalTabs?.mediaReady ?: CompletableFuture.completedFuture(Unit)
        }.whenComplete { _, failure ->
            main.post {
                restoringManual = false
                if (destroyed || isFinishing) return@post
                if (failure != null) {
                    discardReleasedPersonal()
                    page.addView(TextView(this).apply { text = "The browser could not open" })
                    hostRequests.forEach(BrowserSearch::abandon)
                    hostRequests.clear()
                    return@post
                }
                val shell = parkedBrowser?.also {
                    it.resumeAfterSession()
                    parkedBrowser = null
                } ?: run {
                    val controls = pictureInPictureControls()
                    personalTabs?.let { registry ->
                        ManualTabView.sharedPersonal(this, START_PAGE, registry, { PersonalHandoffReceiver.openPrivate(this, START_PAGE) },
                            controls, ::returnToMini)
                    } ?: ManualTabView.personal(this, START_PAGE, { PersonalHandoffReceiver.openPrivate(this, START_PAGE) }, controls)
                }
                browser = shell
                bindRunningPage(shell)
                shell.setBrowserSettingsHost(BrowserSettingsHost(privateByDefaultAvailable = true))
                if (v12Look) takePictureInPictureRow(shell)
                takeDriveTasksRow(shell)
                shell.workspaceDestination = workspaceDestination()
                page.removeAllViews()
                page.addView(shell, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                attachFeatures(shell)
                shell.onPictureInPictureModeChanged(isInPictureInPictureMode)
                attachReleasedPersonal(shell)
                openIncomingTab()
                openIncomingAddress()
                deliverHostRequests()
            }
        }
    }

    internal fun attachFeatures(shell: ManualTabView) {
        if (featureContext?.shell === shell) return
        check(features == null)
        val context = BrowserFeatureContext(this, shell, ::pickFile, personalTabs)
        features = BrowserFeatures.attach(context)
        featureContext = context
        siteWindow = LocalSites.track(shell) {
            val selected = shell.selectedOrdinaryTabId()
            WindowState(
                personal = !destroyed && !isFinishing && browser === shell && context === featureContext &&
                    !openingGuard && guarded == null && mounting == null && companionWatch == null &&
                    personalTabs?.canDisplay != false && !gateway.siteAccessObscuresPage(),
                // Kit additionally checks the profile and attended page. No address leaves the shell.
                selected = selected != null && !localTabVisible,
                visible = started && !isInPictureInPictureMode && shell.isShown,
                focused = hasWindowFocus(),
                unlocked = ::pane.isInitialized && pane.visibleAndUnlocked(),
            )
        }
        journeySubscription = JourneyAccess.observe {
            main.post {
                if (featureContext !== context) return@post
                journeySources?.close()
                journeySources = null
                siteWindow?.refresh()
                attachJourneySources()
            }
        }
        context.mediaForeground?.invoke(started)
        attachJourneySources()
        syncSessionRows()
    }

    private fun attachJourneySources() {
        val context = featureContext ?: return
        if (!started || !hasWindowFocus() || journeySources != null || !::pane.isInitialized) return
        val root = pane.parent as? LinearLayout ?: return
        journeySources = InstalledJourneySources.mount(this, context, root, page, {
            if (featureContext === context) {
                journeySources = null
                localFiles = null
            }
        }) { visible ->
            localTabVisible = visible
            if (visible) context.stopProvenance?.invoke()
            siteWindow?.refresh()
        }
    }

    internal fun startCompanionWatch(watch: CompanionPersonalWatch): Boolean {
        if (localTabVisible || companionWatch != null || featureContext == null) return false
        companionWatch = watch
        siteWindow?.refresh()
        val started = pane.startCompanionWatch(companionSetup) {
            if (companionWatch === watch) {
                companionWatch = null
                pane.sessionSurface(false)
                watch.ended()
                main.post(::refreshPersonalLook)
            }
        }
        if (!started) companionWatch = null
        return started
    }

    internal fun endCompanionWatch(watch: CompanionPersonalWatch) {
        if (companionWatch === watch) pane.sessionEnded()
    }

    internal fun watchSurface(watch: CompanionPersonalWatch, ready: Boolean) {
        if (companionWatch === watch) pane.sessionSurface(ready)
    }

    internal fun stopCompanionWatch(watch: CompanionPersonalWatch) {
        if (companionWatch === watch) pane.stopSession()
    }

    /** Synchronous Personal-page check shared by Send admission, cancellation and reply delivery. */
    internal fun companionPage(context: BrowserFeatureContext): Pair<String, String>? {
        if (localTabVisible || destroyed || isFinishing || !started || openingGuard || guarded != null || mounting != null ||
            context !== featureContext || browser !== context.shell || features == null ||
            personalTabs?.canDisplay == false || !pane.visibleAndUnlocked() || gateway.siteAccessObscuresPage()) return null
        val selected = context.shell.selectedPersonalTab() ?: return null
        if (context.shell.selectedOrdinaryTabId() != selected.id) return null
        return selected.id to selected.address
    }

    /** Kit's own consent/progress dialog can hold focus. The underlying Personal seat must stay visible and unlocked. */
    internal fun provenanceTab(context: BrowserFeatureContext): ManualTabView.SelectedTab? {
        if (localTabVisible || context !== featureContext || !started || destroyed || openingGuard || guarded != null ||
            mounting != null || browser !== context.shell || personalTabs?.canDisplay == false ||
            !pane.foregroundForPicker() || gateway.siteAccessObscuresPage()) return null
        return context.shell.selectedPersonalTab()?.takeIf { it.id == context.shell.selectedOrdinaryTabId() }
    }

    internal fun closeFeatures() {
        journeySubscription?.close()
        journeySubscription = null
        journeySources?.close()
        journeySources = null
        localFiles?.close()
        localFiles = null
        siteWindow?.close()
        siteWindow = null
        menuRowWhenFocused = null
        fileRequests.abandon()
        featureContext = null
        val previous = features
        features = null
        previous?.close()
        syncSessionRows()
    }

    /**
     * A33 (B43): the v12 tablet rail's Today, Study, Calendar, Life and Progress rows open their route in the web
     * workspace. With the look off the kit has no rail, and no destination leaves it to Back to workspace.
     */
    private fun workspaceDestination(): ((String) -> Unit)? = if (!v12Look) null else { row ->
        val url = WorkspaceRoutes.url(row)
        if (url != null && !destroyed && !isFinishing) {
            val opened = try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .setClassName(packageName, LemmaCaptures.WORKSPACE_ACTIVITY)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                true
            } catch (_: RuntimeException) {
                false
            }
            if (opened) leave()
        }
    }

    /** A32: the host's part of the v12 look follows the kit's switch without a reload, as the kit's chrome does. */
    private fun applyLook() {
        if (destroyed || !::pane.isInitialized) return
        val preferences = BrowserChromePreferences(this)
        val look = preferences.v12Look
        val next = preferences.lineLook
        val changed = next != lineLook
        v12Look = look
        lineLook = next
        pictureInPictureButton?.visibility = if (look) View.GONE else View.VISIBLE
        if (look) browser?.let(::takePictureInPictureRow)
        browser?.workspaceDestination = workspaceDestination()
        pane.setLook(look, lineLook)
        if (changed) {
            refreshPersonal = true
            refreshPersonalLook()
            guarded?.let { current ->
                current.seat.view.refreshSurfaceOptions()
                if (current.activated) showSessionName(current)
            }
        }
        syncSessionRows()
    }

    private fun bindRunningPage(shell: ManualTabView) {
        refreshPersonal = false
        asideAvailable = RunningHooks.bind(this, shell, { putAside() }, ::followAside, ::releaseAside) {
            resumeFromWorkspace && !fromMini && started && hasWindowFocus() && browser === shell && putAside()
        }
    }

    /** A pending task, picker or Watch session retains its current owner until it is closed. */
    private fun refreshPersonalLook() {
        val shell = browser ?: return
        if (!refreshPersonal || destroyed || !hasWindowFocus() || openingGuard || guarded != null || companionWatch != null ||
            mounting != null || localTabVisible || featureContext?.shell !== shell) return
        closeFeatures()
        bindRunningPage(shell)
        attachFeatures(shell)
    }

    internal fun taskAssistant(task: String, session: String?, generation: Long?): Assistant {
        val owner = guarded ?: return Assistant.OTHER
        val live = owner.seat.driveTask ?: return Assistant.OTHER
        if (!lineLook || !owner.activated || owner.binding.permit.session() != live.session ||
            live.task != task || live.session.toString() != session || live.generation.toLong() != generation ||
            !live.current()) return Assistant.OTHER
        return owner.confirmedAssistant?.invoke() ?: Assistant.OTHER
    }

    private fun showSessionName(owner: Guarded) {
        owner.confirmedAssistant = null
        owner.seat.view.setTaskAssistant(null)
        sessionName?.cancel()
        sessionName = null
        if (!lineLook || guarded !== owner || !owner.activated) return
        val binding = owner.binding
        val connection = binding.connection
        val account = connection.binding().owner()
        val login = connection.binding().sessionId()
        val core = CompanionCore.access ?: return
        val request = CompanionRequest()
        sessionName = request
        val live = { request.current && binding.gateway.current(connection) &&
            Instant.now().isBefore(binding.permit.ends()) }
        CompletableFuture.supplyAsync {
            request.assistant(core, account, login, binding.permit.session(), connection.keys().device(), live)
        }.whenComplete { result, _ -> main.post {
            if (sessionName !== request) return@post
            sessionName = null
            if (destroyed || !lineLook || guarded !== owner || owner.binding !== binding || !live() ||
                core.current(account, login) == null) return@post
            val assistant = result ?: Assistant.OTHER
            owner.confirmedAssistant = {
                if (owner.binding === binding && live() && core.current(account, login) != null) assistant
                else Assistant.OTHER
            }
            owner.seat.view.setTaskAssistant(assistant)
            driveController?.refreshAssistant()
        } }
    }

    /**
     * The page's Picture in picture button, built for a new shell. It sits in a slot of its own: the kit hides and
     * restores the slot in fullscreen, and the v12 look hides the button inside it (A32).
     */
    private fun pictureInPictureControls(): List<View> {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            pictureInPictureButton = null
            return emptyList()
        }
        val button = Button(this).apply {
            setText(R.string.lemma_browser_picture_in_picture)
            isAllCaps = false
            setOnClickListener { enterBrowserPictureInPicture() }
            visibility = if (v12Look) View.GONE else View.VISIBLE
        }
        pictureInPictureButton = button
        return listOf(FrameLayout(this).apply { addView(button, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) })
    }

    /**
     * A32: with the v12 look the Menu's Picture-in-picture row does what the page's button did. The row replaces the
     * kit's handler once per shell; if the look is turned off again, it keeps the kit's rule of web pages only.
     */
    private fun takePictureInPictureRow(shell: ManualTabView) {
        if (pictureInPictureRow === shell || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        pictureInPictureRow = shell
        shell.menuRegistry.register(MenuIds.PagePictureInPicture, { v12Look || shell.selectedPersonalTab() != null }) {
            if (browser === shell) enterBrowserPictureInPicture()
        }
    }

    /** The v12 Menu has no Let Claude drive row, so its Drive tasks row leads to Drive from any page. */
    private fun takeDriveTasksRow(shell: ManualTabView) {
        if (driveTasksRow === shell) return
        driveTasksRow = shell
        DriveTasksRow({ v12Look }, ::afterMenu, {
            browser === shell && driveController?.openTasks(shell.parent) == true
        }) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }.register(shell.menuRegistry)
    }

    /**
     * A32: with the v12 look the Menu's Watch with Claude and Let Claude drive rows stand in for the pane's buttons.
     * They show on the mounted Personal shell exactly while a tap on those buttons would open setup.
     */
    private fun syncSessionRows() {
        val host = browser?.menuHost?.takeIf {
            v12Look && !destroyed && features != null && ::pane.isInitialized && pane.launchAvailable()
        }
        val previous = sessionRows
        if (previous != null && previous !== host) {
            if (previous.watchWithClaude === watchRow) previous.watchWithClaude = null
            if (previous.letClaudeDrive === driveRow) previous.letClaudeDrive = null
        }
        host?.watchWithClaude = watchRow
        host?.letClaudeDrive = driveRow
        sessionRows = host
    }

    /** The kit dismisses its menu dialog just before it runs a row, so the setup waits for this window's focus. */
    private fun openMenuSetup(mode: Mode) = afterMenu { pane.startSetup(mode) }

    private fun afterMenu(action: () -> Unit) {
        val shell = browser ?: return
        val mount = features ?: return
        fun current() = !destroyed && !isFinishing && features === mount && browser === shell
        if (!current()) return
        if (pane.visibleAndUnlocked()) {
            action()
            return
        }
        if (hasWindowFocus()) return
        val pending = Runnable { if (current() && pane.visibleAndUnlocked()) action() }
        menuRowWhenFocused = pending
        main.postDelayed({ if (menuRowWhenFocused === pending) menuRowWhenFocused = null }, 1_000L)
    }

    /** B54 supplies the installed local switcher capability. Never pass these grants to task upload. */
    internal fun bindLocalFiles(
        tabs: LocalTabPort, workflows: () -> Boolean, owner: () -> Boolean, expiresAtElapsed: Long,
    ): AndroidLocalFiles? {
        val admission = PickerAdmission(workflows, tabs::available, owner)
        if (destroyed || isFinishing || !started || !hasWindowFocus() || features == null ||
            !pane.visibleAndUnlocked() || openingGuard || guarded != null || gateway.siteAccessObscuresPage() ||
            android.os.SystemClock.elapsedRealtime() >= expiresAtElapsed || !admission.enabled()) return null
        localFiles?.close()
        return AndroidLocalFiles(this, tabs, admission, expiresAtElapsed, ::pickLocalFile).also {
            localFiles = it
            it.foreground(true)
        }
    }

    private fun pickLocalFile(receive: (Uri?, Int) -> Unit) {
        if (destroyed || isFinishing || !pane.visibleAndUnlocked()) return receive(null, 0)
        val id = fileRequests.beginLocal(receive) ?: return receive(null, 0)
        try {
            val types = MediaKind.entries.flatMap { it.types }.toTypedArray()
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, types).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), id)
        } catch (_: ActivityNotFoundException) {
            fileRequests.deliver(id, null)
        } catch (_: SecurityException) {
            fileRequests.deliver(id, null)
        }
    }

    internal fun pickTaskFile(receive: (Uri?) -> Unit) {
        if (destroyed || isFinishing || !pane.visibleAndUnlocked()) return receive(null)
        val id = fileRequests.begin(receive) ?: return receive(null)
        try {
            val types = arrayOf("application/pdf", "image/png", "image/jpeg", "image/webp", "text/plain")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, types), id)
        } catch (_: ActivityNotFoundException) {
            fileRequests.deliver(id, null)
        } catch (_: SecurityException) {
            fileRequests.deliver(id, null)
        }
    }

    internal fun pickFile(kind: CompanionFilePicker, receive: (Uri?) -> Unit) {
        if (features == null || openingGuard || destroyed || isFinishing) {
            receive(null)
            return
        }
        val requestCode = fileRequests.begin(receive) ?: return receive(null)
        val photo = kind == CompanionFilePicker.PHOTO
        val mime = if (photo) "image/*" else "application/pdf"
        try {
            if (photo && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ||
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)) {
                try {
                    startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType(mime), requestCode)
                    return
                } catch (_: ActivityNotFoundException) {
                    // Fall back to the Storage Access Framework on devices without a photo picker.
                }
            }
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime), requestCode)
        } catch (_: ActivityNotFoundException) {
            fileRequests.deliver(requestCode, null)
        } catch (_: SecurityException) {
            fileRequests.deliver(requestCode, null)
        }
    }

    @Deprecated("Platform Activity result delivery")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val grantFlags = if (data != null && (data.clipData?.itemCount ?: 0) <= 1)
            data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION else 0
        fileRequests.deliver(requestCode, data?.data?.takeIf { resultCode == RESULT_OK && it.scheme == "content" }, grantFlags)
    }

    private fun openIncomingTab() {
        if (openingGuard || mounting != null || parkedBrowser != null) return
        val id = incomingPersonalTab ?: return
        val shell = browser ?: return
        if (shell.selectSharedTab(id)) incomingPersonalTab = null
    }

    private fun enableMiniBack() {
        fromMini = true
        registerReturnBack()
    }

    private fun registerReturnBack() {
        if (miniBack == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val dispatcher = onBackInvokedDispatcher
            val callback = android.window.OnBackInvokedCallback { if (!handleBrowserBack()) leave() }
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            miniBack = AutoCloseable { dispatcher.unregisterOnBackInvokedCallback(callback) }
        }
    }

    private fun followAside(distance: Float) {
        pullDistance = distance.coerceAtLeast(0f)
        if (!android.animation.ValueAnimator.areAnimatorsEnabled() || puttingAside || !started || !hasWindowFocus() ||
            guarded != null || companionWatch != null || openingGuard || pane.hasSession() || localTabVisible ||
            gateway.siteAccessObscuresPage() || !RunningHooks.enabled(this)) return
        val shell = browser ?: return
        val share = (pullDistance / 170f).coerceIn(0f, 1f)
        preview?.let { it.follow(share); return }
        if (previewRequested || share <= 0f) return
        val id = shell.selectedOrdinaryTabId() ?: return
        val state = RunningHost.personal(this, id) ?: return
        val target = RunningHost.pullTarget() ?: return
        previewRequested = true
        RunningHost.capture(this, shell, state, true) {
            if (!previewRequested || destroyed || !started || puttingAside || shell !== browser ||
                shell.selectedOrdinaryTabId() != id || pane.hasSession()) return@capture
            val image = RunningHost.picture() ?: return@capture
            preview = PagePull(page, image, target).also { it.follow(pullDistance / 170f) }
        }
    }

    private fun clearPull() {
        preview?.close()
        preview = null
        previewRequested = false
        pullDistance = 0f
    }

    private fun releaseAside(speed: Float) {
        val distance = pullDistance
        val layer = preview
        previewRequested = false
        if (FlightFrame.minimise(distance, speed)) {
            startShare = if (layer == null) 0f else (distance / 170f).coerceIn(0f, 1f)
            if (!putAside()) {
                startShare = 0f
                clearPull()
            } else performTick()
        } else if (layer != null) {
            layer.returnToPage { if (preview === layer) { clearPull(); RunningHost.discardPicture() } }
        } else {
            clearPull()
            RunningHost.discardPicture()
        }
    }

    private fun performTick() { page.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }

    internal fun allowsPersonalPreview(shell: ManualTabView): Boolean {
        val lock = getSystemService(android.app.KeyguardManager::class.java) ?: return false
        return !destroyed && !isFinishing && started && hasWindowFocus() && !isInPictureInPictureMode &&
            browser === shell && shell.isShown && ::pane.isInitialized && !pane.hasSession() &&
            !openingGuard && guarded == null && companionWatch == null &&
            !localTabVisible && !gateway.siteAccessObscuresPage() && !lock.isKeyguardLocked && !lock.isDeviceLocked &&
            getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0 &&
            !getSharedPreferences("lemma.app.security", MODE_PRIVATE).getBoolean("secureWindow", false)
    }

    private fun putAside(): Boolean {
        if (puttingAside || !asideAvailable || !RunningHooks.enabled(this) || destroyed || isFinishing ||
            !started || isInPictureInPictureMode || openingGuard || gateway.siteAccessObscuresPage() || localTabVisible) return false
        val shell = browser ?: parkedBrowser ?: return false
        val id = shell.selectedOrdinaryTabId() ?: personalTabs?.activePersonalId() ?: return false
        val waiting = pane.waitingForOwner()
        val task = guarded?.binding?.setup?.task()
        puttingAside = true
        asideSession = pane.minimise()
        driveController?.pause()
        workflow?.close()
        siteWindow?.refresh()
        val session = asideSession
        val state = RunningHost.personal(this, id, if (session != null) task ?: "Task" else null, waiting && session != null)
        if (state == null) {
            cancelAside()
            return false
        }
        // A supervised page, a local file and a protected window never supply an image.
        val share = startShare
        startShare = 0f
        if (share > 0f && preview != null && session == null && guarded == null && companionWatch == null) {
            if (!RunningHost.showWorkspace(this, state, share)) cancelAside()
            return true
        }
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            RunningHost.discardPicture()
            if (!RunningHost.showWorkspace(this, state)) cancelAside()
            return true
        }
        awaitingPicture = true
        RunningHost.capture(this, shell, state, session == null && guarded == null && companionWatch == null) {
            awaitingPicture = false
            if (destroyed || !puttingAside) return@capture
            if (!started || isFinishing || !RunningHooks.enabled(this) || !RunningHost.showWorkspace(this, state)) cancelAside()
        }
        return true
    }

    private fun cancelAside() {
        clearPull()
        awaitingPicture = false
        puttingAside = false
        asideSession = null
        pane.returned()
        if (started) driveController?.resume()
        RunningHost.discardPicture()
    }

    internal fun stopAsideTask() {
        if (pane.waitingFor(asideSession)) pane.stopSession()
        asideSession = null
    }

    internal fun waitingAsideTask() = ::pane.isInitialized && pane.waitingFor(asideSession)

    internal fun releaseAsideToMini(id: String, mount: () -> Boolean): Boolean {
        if (!puttingAside || destroyed || openingGuard || guarded != null || asideSession != null) return false
        val shell = browser ?: return false
        if (shell.selectedOrdinaryTabId() != id) return false
        return transferToMini(shell, id, mount)
    }

    private fun returnToMini(id: String): Boolean {
        if (destroyed || isFinishing || openingGuard || guarded != null) return false
        val shell = browser
        if (shell == null && incomingPersonalTab != id) return false
        return transferToMini(shell, id) { PersonalBrowserSession.returnWorkspace(this, id) }
    }

    internal fun openMenuMini(startWorkspace: () -> Boolean): Boolean {
        val shell = browser ?: return false
        val mount = features ?: return false
        val selected = shell.selectedPersonalTab() ?: return false
        fun current() = !destroyed && !isFinishing && !openingGuard && guarded == null && mounting == null &&
            personalTabs?.canDisplay == true && features === mount && browser === shell && shell.selectedPersonalTab() == selected &&
            !gateway.siteAccessObscuresPage()
        if (!current()) return false
        if (pane.visibleAndUnlocked()) return transferToMini(shell, selected.id, startWorkspace)
        if (hasWindowFocus()) return false

        // The Kit dismisses its menu dialog immediately before invoking the row. Wait for the
        // Activity's own window to regain focus, while this exact page and mount remain current.
        val pending = Runnable {
            if (current() && pane.visibleAndUnlocked()) transferToMini(shell, selected.id, startWorkspace)
        }
        menuRowWhenFocused = pending
        main.postDelayed({ if (menuRowWhenFocused === pending) menuRowWhenFocused = null }, 1_000L)
        return true
    }

    private fun transferToMini(shell: ManualTabView?, id: String, startWorkspace: () -> Boolean): Boolean {
        val launched = try {
            closeFeatures()
            shell?.prepareMiniTransfer(id)
            startWorkspace()
        } catch (_: Exception) {
            false
        }
        if (!launched) {
            shell?.refreshSharedTabs()
            if (shell != null) attachFeatures(shell)
            return false
        }
        incomingPersonalTab = null
        finish()
        return true
    }

    /** Any app can send a VIEW. A link of Lemma's own waits in this process instead. */
    private fun takeLink(launch: BrowserIntent): Boolean {
        val own = if (launch.standalone()) null else BrowserLinks.takeOwn(SystemClock.elapsedRealtime())
        incomingAddress = launch.address() ?: own ?: return false
        incomingFromLemma = own != null
        if (incomingFromLemma) resumeFromWorkspace = true
        return true
    }

    private fun openIncomingAddress() {
        if (openingGuard || mounting != null || parkedBrowser != null) return
        val address = incomingAddress ?: return
        val shell = browser ?: return
        incomingAddress = null
        if (BrowserLinks.opensPrivate(BrowserLinks.newTabsPrivate(this), Build.VERSION.SDK_INT, incomingFromLemma)) {
            PersonalHandoffReceiver.openPrivate(this, address)
        } else shell.openPersonalLink(address)
    }

    private fun networkPolicy(policy: BrowserSessionPolicy, origin: Origin): DrivePolicy {
        val selected = policy.inputs(origin, ActionClass.READ)
        return DrivePolicy(policy.engine, selected.request,
            siteRule = { policy.inputs(origin, it).site }, sessionRule = { policy.inputs(origin, it).session },
            relaxation = { policy.inputs(origin, it).relaxation })
    }

    internal fun releaseWorkflow(run: String, stop: Boolean) {
        val active = workflow?.takeIf { it.run == run } ?: return
        workflow = null
        if (stop) active.stop() else active.close()
    }

    /** A42 is available only through a live, authenticated task. Never restore it on focus alone. */
    internal fun bindWorkflow(
        run: String, target: WorkflowBinding, program: WorkflowProgram,
        authority: WorkflowAuthority, runtime: WorkflowRuntime?,
    ): WorkflowRunner? {
        if (Looper.myLooper() != Looper.getMainLooper() || destroyed || !hasWindowFocus() ||
            runtime == null || workflow?.let { !it.detached || it.run != run } == true) return null
        val owner = guarded ?: return null
        val task = owner.seat.driveTask ?: return null
        val controller = driveController ?: return null
        val companion = controller.companion() ?: return null
        val commands = owner.commands
        fun current(): GeckoKitSeat? {
            val active = owner.binding
            val phone = active.connection.phone()
            return owner.seat.takeIf {
                guarded === owner && owner.activated && owner.commands === commands && guardMode == DriveMode.DRIVING &&
                    !destroyed && hasWindowFocus() && !gateway.siteAccessObscuresPage() && pane.visibleAndUnlocked() &&
                    active.commandsActive() && active.gateway.current(active.connection) && active.permit.mode() == Mode.DRIVE &&
                    active.permit.session() == task.session && Instant.now() < active.permit.ends() &&
                    target.owner == phone.owner().toString() && target.device == phone.device().toString()
            }
        }
        if (current() == null) return null
        val host = AndroidWorkflowHost(this, run, target, program, authority, runtime, pane, companion, task, ::current, commands)
        val state = runCatching { host.live() }.getOrNull() ?: return null
        if (state.ownerPaused || state.serviceVersion == null || !state.workflows || !state.runtime ||
            !state.ownerPresent || !state.visibleWatch ||
            !state.activeDevice || state.selectedCount != 1 || state.binding != target ||
            state.programDigest != program.digest || System.currentTimeMillis() >= target.expiresAt) return null
        workflow = host
        host.controls = runCatching {
            current()?.mountWorkflowControls(controller.controls, companion, runtime, host, target)
        }.getOrNull() ?: WorkflowGates.withoutControls(InstalledJourneySources.LEGACY_KIT)
        if (host.controls == null) {
            workflow = null
            host.close()
            return null
        }
        host.observeSchedule()
        return host.runner
    }

    private fun commands(seat: GeckoKitSeat, policy: BrowserSessionPolicy, setup: BrowserSessionHost.Setup): GeckoKitCommands {
        val history = if (setup.history()) GeckoKitHistory(HistoryStore.personal(this), policy.engine, policy::inputs, policy.audit) else null
        return GeckoKitCommands({ seat }, ::pauseGuarded, history) { guardMode == DriveMode.DRIVING }
    }

    private fun mountGuarded(binding: BrowserBinding, current: () -> Boolean): CompletableFuture<Unit> {
        val reply = CompletableFuture<Unit>()
        main.post {
            val retained = guarded
            if (retained != null) {
                if (!mayMount(current) || !retained.activated || retained.binding.connection !== binding.connection ||
                    retained.binding.permit != binding.permit) {
                    reply.completeExceptionally(IllegalStateException("The retained session changed"))
                    return@post
                }
                mounting = reply
                val stillCurrent = { mounting === reply && guarded === retained && mayMount(current) }
                val origin = checkNotNull(retained.binding.address?.let(SessionPage::origin))
                retained.retained.resume(stillCurrent, {
                    retained.runtime.resume(networkPolicy(binding.policy, origin), binding.policy.networkAudit, stillCurrent)
                }, { seat ->
                    retained.policy.set(binding.policy)
                    retained.commands = commands(seat, binding.policy, binding.setup)
                    seat.resumeRetainedPage()
                }).whenComplete { _, failure ->
                    if (mounting === reply) mounting = null
                    if (failure == null) reply.complete(Unit) else reply.completeExceptionally(failure)
                }
                return@post
            }
            val address = binding.address
            val origin = address?.let(SessionPage::origin)
            val manual = browser
            if (!mayMount(current) || manual == null || openingGuard || address == null || origin == null) {
                reply.completeExceptionally(IllegalStateException("Open an HTTPS page before starting a session"))
                return@post
            }
            mounting = reply
            openingGuard = true
            val expire = Runnable { if (mounting === reply) pauseGuarded() }
            main.postDelayed(expire, Duration.between(Instant.now(), binding.permit.ends()).toMillis().coerceAtLeast(0))
            reply.whenComplete { _, _ -> main.removeCallbacks(expire) }
            val stillMounting = { mounting === reply && !reply.isDone && mayMount(current) }
            try {
                if (personalTabs != null) PersonalBrowserSession.beforeFullGuard()
                closeFeatures()
                manual.suspendForSession().whenComplete { _, captureFailure -> main.post {
                    if (captureFailure != null) {
                        openingGuard = false
                        if (mounting === reply) mounting = null
                        reply.completeExceptionally(captureFailure)
                        if (!destroyed && !isFinishing && browser === manual) attachFeatures(manual)
                        openIncomingAddress()
                        deliverHostRequests()
                    } else {
                        browser = null
                        parkedBrowser = manual
                        page.removeAllViews()
                        if (!stillMounting()) {
                            openingGuard = false
                            reply.completeExceptionally(IllegalStateException("Session canceled"))
                            restoreBrowser()
                        } else InstalledDriveRuntime.open(this, networkPolicy(binding.policy, origin),
                            binding.policy.networkAudit, stillMounting, {
                                if (guarded?.ticket === reply || mounting === reply) pane.stopSession()
                            }, address).whenComplete { runtime, failure -> main.post {
                            openingGuard = false
                            if (failure != null || runtime == null || !stillMounting()) {
                                runtime?.close()
                                reply.completeExceptionally(failure ?: IllegalStateException("Session canceled"))
                                if (mounting === reply) mounting = null
                                restoreBrowser()
                            } else try {
                                showGuarded(binding, runtime, address, origin, reply, stillMounting)
                            } catch (failure: RuntimeException) {
                                runtime.close()
                                reply.completeExceptionally(failure)
                                cancelGuarded()
                            }
                        } }
                    }
                } }
            } catch (failure: RuntimeException) {
                openingGuard = false
                if (mounting === reply) mounting = null
                reply.completeExceptionally(failure)
                if (!destroyed && !isFinishing && browser === manual && features == null) attachFeatures(manual)
                restoreBrowser()
            }
        }
        return reply
    }

    private fun mayMount(current: () -> Boolean) = !destroyed && pane.visibleAndUnlocked() && current()

    private fun showGuarded(binding: BrowserBinding, runtime: SeatRuntime, address: URI, origin: Origin,
                            reply: CompletableFuture<Unit>, current: () -> Boolean) {
        val policy = binding.policy
        val policies = AtomicReference<BrowserSessionPolicy?>(policy)
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        // A34: the v12 tokens with the v12 look on (frames native-drive-*), the warm palettes otherwise.
        val colors = V12DriveColors.forWindow(v12Look, lineLook, night)
        val setup = binding.setup
        val task = driveController?.binding(setup, binding.permit.session())
        val privateTabs = driveController?.takeIf {
            task == null && setup.mode() == Mode.DRIVE && it.tabProfilesAvailable()
        }
        val seat = GeckoKitSeat(this, runtime.runtime, runtime.pageMap, address, colors, policy.engine,
            { site, action -> policies.get()?.inputs(site, action) }, { target -> policies.get()?.classify(target) },
            runtime.driveGuard, policy.audit, { SessionPage.origin(it) == origin }, { false }, { _, _ -> },
            {
                if (guarded?.runtime === runtime) {
                    pane.sessionEnded()
                    if (guarded?.runtime === runtime) cancelGuarded()
                }
            }, onOwnerOpen = if (setup.mode() == Mode.DRIVE && policy.siteAccess != null) {
                { offer -> showOwnerLink(runtime, offer) }
            } else null, driveTask = task, privateProfiles = privateTabs?.let { it::tabProfilesAvailable },
            personalHandoff = if (task != null && personalTabs != null) {
                { _, session, location -> receivePersonalTab(session, location) }
            } else null,
            verifyPersonalScreenLock = if (task != null && personalTabs != null) {
                { site, grant ->
                    driveController?.verifyPersonalRead(task, site) {
                        if (guarded?.runtime === runtime && !gateway.siteAccessObscuresPage()) grant()
                    }
                }
            } else null)
        val retained = RetainedSessionSeat(seat, { currentSeat ->
            policies.set(null)
            currentSeat.pauseRetainingPage()
            runtime.pause()
        }, { currentSeat ->
            policies.set(null)
            try { currentSeat.close() } finally { runtime.close() }
        })
        val owned = Guarded(reply, binding, policies, retained, runtime, commands(seat, policy, setup))
        guarded = owned
        seat.observeState({ state ->
            if (guarded?.seat !== seat) return@observeState
            guardMode = state.mode
            if (state.mode != DriveMode.DRIVING) workflow?.close()
            if (state.mode != DriveMode.DRIVING) dismissOwnerLink()
            if (state.mode == DriveMode.YOU_ARE_DRIVING &&
                state.pauseReason in setOf(PauseReason.TOUCH, PauseReason.KEY, PauseReason.KEYBOARD, PauseReason.TAKE_OVER)) {
                pane.ownerTookOver()
            }
        }, pane::resumeSession, pane::stopSession)
        page.addView(seat.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        page.addView(ownerLink, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        pane.guardReady()
        val preset = DriveSetupPreset(setup.preset(), setup.preset().replaceFirstChar(Char::uppercase), emptyList())
        seat.showSetup(DriveSetupRequest("Claude", origin.value, setup.task(), listOf(preset), preset.id, 15, setup.history())) { choice ->
            val matches = choice.preset == setup.preset() && choice.minutes == 15 && choice.task.trim() == setup.task() &&
                choice.historySearch == setup.history()
            if (!matches || !current()) false else {
                main.post {
                    if (current() && guardMode == DriveMode.DRIVING) {
                        owned.activated = true
                        pane.sessionSurface(true)
                        showSessionName(owned)
                        task?.activate?.invoke()
                        mounting = null
                        reply.complete(Unit)
                    }
                }
                true
            }
        }
    }

    private fun showOwnerLink(runtime: SeatRuntime, offer: GeckoDriveBrowser.OwnerOpen) {
        val session = guarded?.takeIf { it.runtime === runtime } ?: return
        fun current() = guarded === session && session.activated && guardMode == DriveMode.DRIVING &&
            !destroyed && pane.visibleAndUnlocked() && !gateway.siteAccessObscuresPage() &&
            Instant.now().isBefore(session.binding.permit.ends())
        if (!current()) return
        ownerLink.show(offer.address) {
            session.seat.openOwnerLink(runtime, offer, ::current).whenComplete { opened, _ ->
                if (opened != true && current()) {
                    Toast.makeText(this, R.string.lemma_browser_owner_link_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun dismissOwnerLink() {
        if (::ownerLink.isInitialized) ownerLink.dismiss()
    }

    private fun pauseGuarded() {
        workflow?.close()
        dismissOwnerLink()
        val old = guarded
        if (old == null || !old.activated || !Instant.now().isBefore(old.binding.permit.ends())) {
            cancelGuarded()
            return
        }
        val pending = mounting
        mounting = null
        pending?.completeExceptionally(IllegalStateException("Session paused"))
        old.retained.pause()
    }

    private fun cancelGuarded() {
        workflow?.stop()
        workflow = null
        dismissOwnerLink()
        val pending = mounting
        mounting = null
        val old = guarded
        driveController?.dismiss()
        sessionName?.cancel()
        sessionName = null
        // A second window closes before it has a pane.
        if (::pane.isInitialized) pane.sessionSurface(false)
        guarded = null
        guardMode = DriveMode.STOPPED
        pending?.completeExceptionally(IllegalStateException("Session canceled"))
        if (old != null) {
            try { old.retained.close() } finally { page.removeAllViews() }
        }
        if ((pending != null || old != null || parkedBrowser != null) && !destroyed) restoreBrowser()
    }

    /**
     * The Personal toolbar can arrive after the first inset dispatch or move into a Companion wrapper.
     * Reserve the visible top bar here, alongside the navigation bar below the session pane (#50).
     * Decor may already have inset this host. Pass only the remaining space to the shell and wrapper.
     */
    private fun browserInsets(view: View, insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return insets
        val top = if (isInPictureInPictureMode) 0 else insets.getInsets(WindowInsets.Type.systemBars()).top
        val remaining = insets.inset(0, top, 0, 0)
        val nav = remaining.getInsets(WindowInsets.Type.navigationBars())
        val ime = remaining.getInsets(WindowInsets.Type.ime())
        view.setPadding(nav.left, top, nav.right, nav.bottom)
        return WindowInsets.Builder(remaining)
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, nav.top, 0, 0))
            .setInsets(WindowInsets.Type.ime(), Insets.of(ime.left, ime.top, ime.right, (ime.bottom - nav.bottom).coerceAtLeast(0)))
            .build()
    }

    private fun enterBrowserPictureInPicture() {
        val shell = browser ?: return
        val rect = Rect()
        val params = PictureInPictureParams.Builder()
        if (shell.pageBounds(rect)) params.setSourceRectHint(rect)
        try {
            enterPictureInPictureMode(params.build())
        } catch (_: IllegalStateException) {
            // Android can revoke foreground PiP eligibility between the click and this call.
        }
    }

    companion object {
        private const val START_PAGE = "about:blank"
        private const val RETURN_TO_BUTTON = "return-to-button"
        private const val RETURN_TO_MINI = "return-to-mini"
        private const val MINI_RETURN_TAB = "mini-return-tab"
        private const val STATE_FILE_PICKER = "lemma.browser.filePicker"
        private const val STATE_HOST_REQUESTS = "lemma.browser.hostRequests"
        private var activeBrowser = WeakReference<BrowserActivity>(null)

        internal fun runningWindow(): BrowserActivity? = activeBrowser.get()?.takeUnless { it.destroyed || it.isFinishing }

        internal fun personalShell(): ManualTabView? {
            val activity = activeBrowser.get()?.takeUnless { it.destroyed || it.isFinishing } ?: return null
            return activity.browser ?: activity.parkedBrowser
        }

        @JvmStatic
        fun isAvailable(context: Context): Boolean = BrowserEntry.isAvailable(context)

        /** Opens the same task as the launcher and the Android default-browser intent. */
        @JvmStatic
        fun open(context: Context, url: String?): Boolean = BrowserEntry.open(context, url)
    }
}

/** A late result from a parked shell or a destroyed Activity cannot claim a new mount's callback. */
internal class BrowserFileRequests(firstCode: Int) {
    private val replies = PickerReplies<Uri>(firstCode, FIRST)
    val nextCode get() = replies.nextCode
    fun begin(receive: (Uri?) -> Unit) = replies.begin(receive)
    fun beginLocal(receive: (Uri?, Int) -> Unit) = replies.beginLocal(receive)
    fun deliver(code: Int, uri: Uri?, grantFlags: Int = 0) = replies.deliver(code, uri, grantFlags)
    fun abandon() = replies.abandon()

    companion object {
        // The lower range includes the Kit browser-role request (0x4B32).
        const val FIRST = 0x8000
    }
}
