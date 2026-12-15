// SPDX-License-Identifier: MPL-2.0
package io.github.mymayankyadav.lemma.browser

import org.lemma.browser.shell.PrivateTabsActivity

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import java.lang.ref.WeakReference
import java.net.URI
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.security.auth.x500.X500Principal

/**
 * Instrumentation APK only. The real private Activity runs in another process from instrumentation.
 * Keep a weak reference to its resumed window so the fixture can pin its one synthetic TLS origin,
 * without changing BrowserRuntime or the production navigation delegate.
 */
class A37PrivateFixtureApplication : Application(), Application.ActivityLifecycleCallbacks {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is PrivateTabsActivity) resumed = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    internal companion object {
        var resumed: WeakReference<PrivateTabsActivity>? = null
            private set
    }
}

/**
 * Parcelable receipt class lives in the self-targeting instrumentation APK, so the
 * isolated Private process can unmarshall its framework ResultReceiver endpoint.
 * The callback stays only on the originating test process's Binder instance.
 */
class A37PrivatePinReceipt(handler: Handler, private val onResult: (Int) -> Unit) : ResultReceiver(handler) {
    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) = onResult(resultCode)
}

/**
 * Non-exported debug fixture component, registered only by the instrumentation manifest.
 * The supplied certificate is used solely for the randomly named loopback test document,
 * never as a general CA or a certificate override for another URL.
 */
class A37PrivateFixtureReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            context.packageName != "io.github.mymayankyadav.lemma.browser.test" ||
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
            Application.getProcessName() != context.packageName + ":lemma_private") return
        val receipt = intent.getParcelableExtra<ResultReceiver>("receipt") ?: return
        val installed = runCatching {
            val activity = checkNotNull(A37PrivateFixtureApplication.resumed?.get())
            check(activity.hasWindowFocus())
            val address = checkNotNull(intent.getStringExtra("page"))
            val uri = URI(address)
            check(uri.scheme == "https" && uri.host == HOST && uri.port in 1024..65535 &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                PAGE.matches(uri.rawPath))
            val bytes = checkNotNull(intent.getByteArrayExtra("certificate"))
            check(bytes.size in 1..8192)
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
            check(cert.subjectX500Principal == X500Principal("CN=$HOST") && cert.encoded.contentEquals(bytes))
            val view = activity.window.decorView.descendants().filterIsInstance<GeckoView>()
                .single { it.isShown && it.session?.settings?.usePrivateMode == true }
            val session = checkNotNull(view.session)
            pinFixturePage(session, address, cert.encoded)
        }.isSuccess
        receipt.send(if (installed) Activity.RESULT_OK else Activity.RESULT_CANCELED, null)
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private fun pinFixturePage(session: GeckoSession, address: String, certificate: ByteArray) {
        val original = checkNotNull(session.navigationDelegate)
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        var offered = false
        // Keep all of the real native page delegates. This is the same exact-certificate,
        // temporary test-document pin as A37ImageLoopback, in the separate test process.
        session.navigationDelegate = object : GeckoSession.NavigationDelegate by original {
            override fun onLoadError(current: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (current !== session || offered || SystemClock.elapsedRealtime() >= deadline ||
                    uri != address || error.code != WebRequestError.ERROR_SECURITY_BAD_CERT) {
                    return original.onLoadError(current, uri, error)
                }
                offered = true
                session.navigationDelegate = original
                val encoded = Base64.getEncoder().encodeToString(certificate)
                val html = """<!doctype html><script>
                    const failed = document.getFailedCertSecurityInfo();
                    if (failed?.errorIsOverridable && failed.certChainStrings[0] === "$encoded") {
                      document.addCertException(true).then(() => location.reload());
                    }
                    </script>""".trimIndent()
                return GeckoResult.fromValue("data:text/html;base64," +
                    Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8)))
            }
        }
    }

    private companion object {
        const val ACTION = "io.github.mymayankyadav.lemma.browser.test.A37_PIN_PRIVATE_FIXTURE"
        const val HOST = "a37-image.localhost"
        val PAGE = Regex("/a37-image-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
