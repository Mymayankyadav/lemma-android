package io.github.mymayankyadav.lemma.browser.features

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicReference
import org.lemma.browser.shell.companion.CompanionAttachOffer
import org.lemma.browser.shell.companion.CompanionAttachment
import org.lemma.browser.shell.companion.CompanionEvent
import org.lemma.browser.shell.companion.CompanionSendAuthority
import org.lemma.browser.shell.companion.CompanionTransport

/**
 * A34 · the Companion's transport on this device. The relay ([CompanionRelay]: Core identity, device key, request
 * authority) carries an attached chat and a recorded hand-off when it can. When it is missing, or a Send cannot get
 * authority from it, the question is handed to Claude on the device ([LocalHandOffs]) instead of failing, so Ask is
 * never a dead end. Attaching a chat (Keep Claude here) needs the relay; when it cannot start, the owner is told what
 * to do ([onAttachUnavailable]) rather than left with a bare status line.
 */
internal class HandOffTransport(
    private val relay: CompanionRelay?,
    private val availability: CompanionAvailability,
    private val onAttachUnavailable: (String) -> Unit,
    private val local: LocalHandOffs = LocalHandOffs(),
) : CompanionTransport {
    private enum class Route { RELAY, LOCAL }

    private val route = AtomicReference(Route.LOCAL)

    override fun observe(receive: (CompanionEvent) -> Unit): AutoCloseable = relay?.observe(receive) ?: AutoCloseable {}

    override fun ownerVisibility(visible: Boolean) { relay?.ownerVisibility(visible) }

    override fun stop(group: String, attachment: CompanionAttachment) { relay?.stop(group, attachment) }

    override fun offerAttachCode(group: String): CompletionStage<CompanionAttachOffer> {
        val live = relay
        if (live == null) {
            onAttachUnavailable(CompanionAvailability.attachMessage(availability))
            return failed(IllegalStateException("Attaching a chat is unavailable: $availability"))
        }
        val offer = live.offerAttachCode(group)
        offer.whenComplete { _, failure ->
            if (failure != null) onAttachUnavailable(CompanionAvailability.attachMessage(CompanionAvailability.READY))
        }
        return offer
    }

    override fun sendAuthority(group: String, attachment: CompanionAttachment?): CompletionStage<CompanionSendAuthority> {
        val live = relay
        if (attachment != null) {
            // An attached chat is the relay's alone. If it cannot send, the Companion reports it; the owner can detach
            // and Ask again, which hands off.
            route.set(Route.RELAY)
            return live?.sendAuthority(group, attachment) ?: failed(IllegalStateException("No relay for an attached chat"))
        }
        if (live == null) return useLocal()
        val result = CompletableFuture<CompanionSendAuthority>()
        live.sendAuthority(group, null).whenComplete { authority, failure ->
            if (failure == null && authority != null) {
                route.set(Route.RELAY)
                result.complete(authority)
            } else {
                // Not enrolled, not signed in, page not observed, Core refused: Claude still gets the question.
                useLocal().whenComplete { local, error -> if (error != null) result.completeExceptionally(error) else result.complete(local) }
            }
        }
        return result
    }

    override fun signedUpload(requestJson: String): CompletionStage<String?> {
        if (route.get() == Route.RELAY) return checkNotNull(relay).signedUpload(requestJson)
        return try {
            if (local.noteCapture(requestJson)) CompletableFuture.completedFuture(null) else CompletableFuture.completedFuture(local.turn(requestJson))
        } catch (failure: Exception) {
            failed(failure)
        }
    }

    override fun ownerMessage(sessionId: UUID, eventId: UUID, eventJson: String): CompletionStage<Unit> =
        if (route.get() == Route.RELAY && relay != null) relay.ownerMessage(sessionId, eventId, eventJson)
        else failed(IllegalStateException("No attached chat"))

    /** The text to open Claude with for a code the Companion got back, or null for a code Core issued. */
    fun promptFor(text: String): String? = local.promptFor(text)

    private fun useLocal(): CompletableFuture<CompanionSendAuthority> {
        route.set(Route.LOCAL)
        return CompletableFuture.completedFuture(CompanionSendAuthority(NIL, UUID.randomUUID(), NIL, 0L, null))
    }

    private fun <T> failed(error: Throwable) = CompletableFuture<T>().apply { completeExceptionally(error) }

    private companion object {
        val NIL = UUID(0L, 0L)
    }
}
