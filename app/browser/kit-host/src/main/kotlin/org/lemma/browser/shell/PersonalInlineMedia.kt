package org.lemma.browser.shell

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.lemma.browser.shell.features.geckoWebAddress
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.net.URI
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture

/** Connects the fixed playback observer to registered, ordinary Gecko sessions on the Personal runtime. */
internal class PersonalInlineMedia(runtime: GeckoRuntime) {
    private val ui = Handler(Looper.getMainLooper())
    private val active = IdentityHashMap<GeckoSession, Document>()
    private var extension: WebExtension? = null
    val ready = CompletableFuture<Unit>()

    init {
        val timeout = Runnable { ready.complete(Unit) }
        ui.postDelayed(timeout, 5_000)
        try {
            runtime.webExtensionController.ensureBuiltIn(ASSET, ID).accept({ installed ->
                ui.post {
                    if (installed != null && installed.id == ID && !installed.metaData.allowedInPrivateBrowsing) {
                        extension = installed
                        active.values.forEach { it.install(installed) }
                    }
                    ui.removeCallbacks(timeout)
                    ready.complete(Unit)
                }
            }, {
                ui.removeCallbacks(timeout)
                ready.complete(Unit)
            })
        } catch (_: RuntimeException) {
            ui.removeCallbacks(timeout)
            ready.complete(Unit)
        }
    }

    fun observe(session: GeckoSession, location: String, report: (Boolean?) -> Unit): Document {
        check(session.settings.contextId == "personal" && !session.settings.usePrivateMode)
        check(!active.containsKey(session))
        return Document(session, location, report).also { document ->
            active[session] = document
            extension?.let(document::install)
        }
    }

    inner class Document internal constructor(
        private val session: GeckoSession, location: String, private val report: (Boolean?) -> Unit,
    ) : WebExtension.MessageDelegate, WebExtension.PortDelegate, AutoCloseable {
        private var address = checkedAddress(location)
        private var committed = false
        private var started = false
        private var candidate: WebExtension.Port? = null
        private var port: WebExtension.Port? = null
        private var installed: WebExtension? = null

        fun install(addon: WebExtension) {
            session.webExtensionController.setMessageDelegate(addon, this, APP)
            installed = addon
        }

        fun navigationStarted(location: String) {
            address = checkedAddress(location)
            val firstUncommittedLoad = !started && !committed
            started = true
            committed = false
            if (!firstUncommittedLoad) resetPorts()
        }

        fun locationChanged(location: String?) {
            val next = checkedAddress(location)
            if (committed && port != null && origin(next) != origin(address)) resetPorts()
            address = next
            committed = next != null
            beginObservation()
        }

        fun pageStopped(location: String?, success: Boolean) {
            if (success) locationChanged(location)
            else {
                committed = false
                resetPorts()
            }
        }

        override fun onConnect(candidate: WebExtension.Port) {
            val sender = candidate.sender
            if (active[session] !== this || sender.session !== session || !session.isOpen ||
                session.settings.contextId != "personal" || session.settings.usePrivateMode || sender.webExtension.id != ID ||
                !sender.isTopLevel || sender.environmentType != WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT ||
                checkedAddress(sender.url) == null || (committed && checkedAddress(sender.url) != address)) {
                closePeer(candidate)
                return
            }
            if (port != null) {
                closePeer(candidate)
                return
            }
            closePeer(this.candidate)
            this.candidate = candidate
            candidate.setDelegate(this)
            beginObservation()
        }

        private fun beginObservation() {
            val waiting = candidate ?: return
            if (!committed) return
            candidate = null
            if (checkedAddress(waiting.sender.url) != address) {
                closePeer(waiting)
                return
            }
            port = waiting
            runCatching { waiting.postMessage(JSONObject().put("type", "observe")) }.onFailure { onDisconnect(waiting) }
        }

        override fun onPortMessage(message: Any, source: WebExtension.Port) {
            // Same-document history changes keep the admitted top-level port. A document load retires it above.
            if (active[session] !== this || port !== source || !committed ||
                origin(checkedAddress(source.sender.url)) != origin(address)) return
            when (message) {
                "1" -> report(true)
                "0" -> report(false)
            }
        }

        override fun onDisconnect(source: WebExtension.Port) {
            if (candidate === source) candidate = null
            if (port === source) {
                port = null
                report(null)
            }
        }

        override fun close() {
            if (active.remove(session) !== this) return
            val addon = installed
            installed = null
            resetPorts()
            if (addon != null) session.webExtensionController.setMessageDelegate(addon, null, APP)
        }

        private fun resetPorts() {
            val current = port
            val waiting = candidate
            port = null
            candidate = null
            closePeer(current)
            closePeer(waiting)
            report(null)
        }
    }

    private companion object {
        const val ASSET = "resource://android/assets/lemma-personal-media/"
        const val ID = "personal-playback@lemma.invalid"
        const val APP = "lemma.personal_playback"

        fun checkedAddress(raw: String?): String? = raw?.let { geckoWebAddress(it) }?.toASCIIString()?.substringBefore('#')

        fun origin(address: String?): String? = address?.let { URI(it) }?.let { uri -> "${uri.scheme}://${uri.rawAuthority}" }

        fun closePeer(port: WebExtension.Port?) {
            // Let the content side disconnect; GeckoView 145 also closes its dispatcher when a peer close is queued.
            if (port != null) runCatching { port.postMessage(JSONObject().put("type", "close")) }
        }
    }
}
