package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.PrivateTabsActivity

/** The Android task that hosts the Kit's personal browsing shell. */
class BrowserActivity : Activity() {
    private var browser: ManualTabView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launch = BrowserIntent.parse(intent?.action, intent?.dataString)
        if (launch == null || !isAvailable(this)) {
            finish()
            return
        }

        val controls = if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            listOf(Button(this).apply {
                setText(R.string.lemma_browser_picture_in_picture)
                isAllCaps = false
                setOnClickListener { enterBrowserPictureInPicture() }
            })
        } else emptyList()

        val shell = ManualTabView.personal(this, START_PAGE, { PrivateTabsActivity.open(this, START_PAGE) }, controls)
        browser = shell
        setContentView(shell)
        shell.setChromeVisible(!isInPictureInPictureMode)
        if (savedInstanceState == null) launch.address()?.let(shell::openExternalAddress)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val launch = BrowserIntent.parse(intent.action, intent.dataString)
        launch?.address()?.let { browser?.openExternalAddress(it) }
    }

    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, configuration: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, configuration)
        browser?.setChromeVisible(!inPictureInPicture)
    }

    override fun onDestroy() {
        try {
            browser?.close()
            browser = null
        } finally {
            super.onDestroy()
        }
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

        @JvmStatic
        fun isAvailable(context: Context): Boolean = context.resources.getBoolean(R.bool.lemma_browser_enabled)

        /** Opens the same task as the launcher and the Android default-browser intent. */
        @JvmStatic
        fun open(context: Context, url: String?): Boolean {
            if (!isAvailable(context)) return false
            val intent = Intent(context, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (url == null) {
                intent.action = Intent.ACTION_MAIN
            } else {
                val address = BrowserIntent.webAddress(url) ?: return false
                intent.setAction(Intent.ACTION_VIEW).data = Uri.parse(address)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }
}
