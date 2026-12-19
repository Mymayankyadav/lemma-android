package io.github.mymayankyadav.lemma.browser.local

import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import org.lemma.browser.core.resources.*
import org.lemma.browser.shell.resources.ResourceTabSwitcher
import org.lemma.browser.shell.resources.WebResourceTabs

/** Source for the Control-managed B54 pin. Keep this outside the B52 shipping source set. */
internal class LocalTabAdapter(
    web: WebResourceTabs, private val worker: Executor, private val admission: PickerAdmission,
) : LocalTabPort {
    private val tabs = LocalResourceTabs(admission::enabled, admission::enabled)
    private val switcher = ResourceTabSwitcher(tabs, web)
    private val handles = java.util.concurrent.ConcurrentHashMap<MediaHandle, LocalResourceHandle>()
    private var closed = false

    override fun available() = !closed && admission.enabled()
    override fun open(handle: MediaHandle): Boolean {
        if (!available() || handles.containsKey(handle)) return false
        val viewer = LocalMediaViewer(handle, worker)
        val opened = switcher.openLocal(handle.info.mime, viewer)
        if (opened !is LocalResourceOpen.Opened) { viewer.close(); return false }
        handles.keys.forEach(MediaHandle::cancel)
        handles[handle] = opened.handle
        return true
    }

    override fun selected(handle: MediaHandle): Boolean =
        handles[handle]?.let(tabs::bindSelected) != null

    fun rows() = switcher.rows()
    fun select(tabRef: String): Boolean {
        val accepted = switcher.select(tabRef)
        if (accepted) handles.filterValues { it.tabRef != tabRef }.keys.forEach(MediaHandle::cancel)
        return accepted
    }

    fun read(request: LocalResourceRequest): CompletableFuture<LocalResourceResult> {
        val selected = switcher.bindSelected()
            ?: return CompletableFuture.completedFuture(LocalResourceResult.Unavailable(LocalResourceFailure.UNAVAILABLE))
        return tabs.read(selected, request)
    }

    override fun back(): Boolean {
        if (switcher.rows().none { it.selected && it.kind == ResourceTabKind.LOCAL_RESOURCE }) return false
        val handled = switcher.back()
        handles.filterValues { tabs.availability(it.tabRef) == null }.keys.forEach { handles.remove(it) }
        return handled
    }

    override fun foreground(value: Boolean) {
        switcher.setForeground(value)
        if (!value) handles.keys.forEach(MediaHandle::cancel)
    }

    override fun revoke(handle: MediaHandle) {
        val ref = handles[handle] ?: return
        switcher.revokeLocal(ref.tabRef)
    }

    override fun close(handle: MediaHandle) {
        handles.remove(handle)?.let { switcher.close(it.tabRef) }
    }

    override fun close() {
        closed = true
        switcher.close()
        handles.clear()
    }
}

internal class LocalImageFrame(private val decoded: MediaBatch) : LocalFrame {
    fun preview() = decoded.preview(0)
}

private class LocalMediaViewer(private val source: MediaHandle, private val worker: Executor) : LocalResourceViewer {
    private val kind = LocalResourceType.valueOf(source.info.kind.name)
    override val description = LocalViewerDescription(kind, source.info.mime, kind.operations,
        source.info.pages, source.info.durationMs)
    private val pending = AtomicReference<String?>()
    @Volatile private var displayed: MediaBatch? = null

    override fun read(operation: LocalViewerOperation): CompletableFuture<LocalViewerReply> {
        check(pending.compareAndSet(null, operation.id))
        val result = CompletableFuture<LocalViewerReply>()
        worker.execute {
            try {
                check(pending.get() == operation.id && source.available())
                val request = operation.request
                val target = when (request) {
                    is LocalResourceRequest.Page -> MediaTarget.Page(request.index)
                    is LocalResourceRequest.Seek -> MediaTarget.Time(request.positionMillis)
                    else -> null
                }
                val batch = if (target != null) source.show(target) else
                    displayed?.takeIf { it.preview(0) != null } ?: source.show(source.info.first())
                if (batch.partial || batch.preview(0) == null || pending.get() != operation.id) {
                    batch.close()
                    reject(MediaFailure.NO_FRAME)
                }
                val actual = batch.samples.single().decodedMillis
                val reply = when (request) {
                    LocalResourceRequest.Ready -> LocalViewerReply.Ready(batch.revision)
                    is LocalResourceRequest.Page -> LocalViewerReply.Page(request.index, checkNotNull(source.info.pages), batch.revision)
                    is LocalResourceRequest.Seek -> LocalViewerReply.Position(request.positionMillis, checkNotNull(actual), batch.revision)
                    LocalResourceRequest.Frame -> LocalViewerReply.Frame(LocalImageFrame(batch), actual, batch.revision)
                }
                displayed = batch
                check(source.available() && pending.compareAndSet(operation.id, null))
                result.complete(reply)
            } catch (_: Exception) {
                pending.compareAndSet(operation.id, null)
                result.completeExceptionally(IllegalStateException("Local resource unavailable"))
            }
        }
        return result
    }

    override fun cancel(operationId: String) {
        if (pending.compareAndSet(operationId, null)) source.cancel()
    }

    override fun close() {
        pending.set(null)
        displayed = null
        source.close()
    }
}
