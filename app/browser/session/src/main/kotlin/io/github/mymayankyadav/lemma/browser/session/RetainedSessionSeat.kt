package io.github.mymayankyadav.lemma.browser.session

import java.util.concurrent.CompletableFuture

/** Main-thread lifetime of a live page; refreshing authority never reconstructs its document. */
internal class RetainedSessionSeat<T>(
    val value: T,
    private val park: (T) -> Unit,
    private val dispose: (T) -> Unit,
) : AutoCloseable {
    private var closed = false
    private var paused = false
    private var resuming = false
    private var generation = 0L

    fun pause() {
        if (closed) return
        generation++
        paused = true
        resuming = false
        park(value)
    }

    fun resume(current: () -> Boolean, refresh: () -> CompletableFuture<Unit>, activate: (T) -> Boolean): CompletableFuture<Unit> {
        val reply = CompletableFuture<Unit>()
        if (closed || !paused || resuming || !current()) {
            reply.completeExceptionally(IllegalStateException("The retained session cannot resume"))
            return reply
        }
        resuming = true
        val attempt = ++generation
        try {
            refresh().whenComplete { _, failure ->
                if (closed || generation != attempt || !current()) {
                    if (!closed && generation == attempt) pause()
                    reply.completeExceptionally(IllegalStateException("The owner request ended"))
                } else if (failure != null) {
                    pause()
                    reply.completeExceptionally(failure)
                } else {
                    try {
                        check(activate(value))
                        paused = false
                        resuming = false
                        reply.complete(Unit)
                    } catch (failure: RuntimeException) {
                        pause()
                        reply.completeExceptionally(failure)
                    }
                }
            }
        } catch (failure: RuntimeException) {
            pause()
            reply.completeExceptionally(failure)
        }
        return reply
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        dispose(value)
    }
}
