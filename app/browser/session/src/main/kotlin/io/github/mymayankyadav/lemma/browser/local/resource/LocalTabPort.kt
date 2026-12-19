package io.github.mymayankyadav.lemma.browser.local.resource

/** The installed switcher retains native capabilities. String identifiers alone never grant access. */
internal interface LocalTabPort : AutoCloseable {
    fun available(): Boolean
    fun open(handle: MediaHandle): Boolean
    fun selected(handle: MediaHandle): Boolean
    fun back(): Boolean
    fun revoke(handle: MediaHandle)
    fun foreground(value: Boolean)
    fun close(handle: MediaHandle)
}

internal class PickerAdmission(
    private val workflows: () -> Boolean = { false },
    private val capability: () -> Boolean = { false },
    private val owner: () -> Boolean = { false },
) {
    fun enabled(): Boolean = runCatching { workflows() && capability() && owner() }.getOrDefault(false)
    fun accepts(contentScheme: Boolean, readGranted: Boolean, single: Boolean, requestedRetention: Boolean): Boolean =
        enabled() && contentScheme && readGranted && single && !requestedRetention
}

/** One owner for a system-picker result. Consume the request before calling native code. */
internal class PickerReplies<T>(firstCode: Int, private val first: Int) {
    var nextCode = firstCode
        private set
    private var pendingCode: Int? = null
    private var receiver: ((T?, Int) -> Unit)? = null

    fun begin(receive: (T?) -> Unit): Int? = beginLocal { uri, _ -> receive(uri) }

    fun beginLocal(receive: (T?, Int) -> Unit): Int? {
        if (pendingCode != null) return null
        val code = nextCode
        nextCode = if (code == 0xffff) first else code + 1
        pendingCode = code
        receiver = receive
        return code
    }

    fun deliver(code: Int, uri: T?, grantFlags: Int = 0) {
        if (code != pendingCode) return
        val receive = receiver
        abandon()
        receive?.invoke(uri, grantFlags)
    }

    fun abandon() {
        pendingCode = null
        receiver = null
    }
}
