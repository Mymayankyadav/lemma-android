package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.SiteAccessWork
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Binds each signed result to the gateway's verified claim and authenticated app session. */
internal class SiteAccessTransport(
    val connection: Connection,
    private val connected: () -> Boolean,
    val claimInventory: () -> SiteAccessWork,
    private val send: (ByteArray, ByteArray) -> Boolean,
    val wake: () -> Unit,
    val clock: Clock = Clock.systemUTC(),
) {
    constructor(gateway: AndroidLifeGateway, connection: Connection) : this(
        connection, { gateway.current(connection) },
        { gateway.claimSiteAccessInventory(connection) },
        { bytes, signature -> gateway.uploadSiteAccessResult(connection, bytes, signature) },
        { gateway.wakeSiteAccess(connection) },
    )

    fun current() = connected()

    fun claim(work: SiteAccessWork, kind: Kind, session: UUID? = null): Claim {
        val phone = connection.phone()
        val queued = work.command()
        val claimed = work.claim()
        val protocol = if (kind == Kind.SITE_ACCESS_REQUEST) 2 else 1
        check(queued.owner() == phone.owner() && queued.device() == phone.device() && queued.key() == phone.key() &&
            queued.kind() == kind && claimed.kind() == kind && queued.session() == session && claimed.session() == session &&
            queued.protocol() == protocol && claimed.protocol() == protocol && claimed.id() == queued.id() &&
            claimed.device() == queued.device() && claimed.nonce() == queued.nonce() &&
            claimed.issued().epochSecond == queued.issued().epochSecond &&
            claimed.expires().epochSecond == queued.expires().epochSecond)
        return Claim(work, SignedDeviceResult.Context(phone.owner(), phone.device(), queued.id(), session))
            .also { check(it.current()) }
    }

    inner class Claim(val work: SiteAccessWork, private val context: SignedDeviceResult.Context) {
        val id: UUID get() = context.commandId()
        val expires: Instant get() = work.claim().expires()

        fun current(): Boolean {
            val now = clock.instant()
            return connected() && !now.isBefore(work.claim().issued()) && now.isBefore(expires) && work.current().asBoolean
        }

        fun sign(current: () -> Boolean, encode: (Instant) -> ByteArray): SignedDeviceResult {
            check(this.current() && current())
            val bytes = encode(clock.instant())
            check(this.current() && current())
            return connection.keys().signer().sign(context, bytes).also { signed ->
                check(signed.context() == context && signed.resultUtf8().contentEquals(bytes) && this.current() && current())
            }
        }

        fun deliver(result: SignedDeviceResult, current: () -> Boolean): Boolean {
            check(result.context() == context)
            return deliver(result.resultUtf8(), result.signatureDer(), current)
        }

        fun deliver(bytes: ByteArray, signature: ByteArray, current: () -> Boolean): Boolean {
            check(this.current() && current())
            return try {
                send(bytes, signature).also { check(this.current() && current()) }
            } catch (failure: IOException) {
                if (failure is CoreAccess.Unavailable && failure.status < 500 && failure.status != 408) throw failure
                // A lost acknowledgement is ambiguous. Replay the exact same signed bytes.
                check(this.current() && current())
                send(bytes, signature).also { check(this.current() && current()) }
            }
        }
    }
}
