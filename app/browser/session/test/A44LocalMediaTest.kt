package io.github.mymayankyadav.lemma.browser.local

import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import junit.framework.TestCase
import org.lemma.browser.core.resources.*
import org.lemma.browser.shell.resources.WebResourceTabs

class A44LocalMediaTest : TestCase() {
    private class Grant : LocalReadGrant {
        var allowed = true
        var releases = 0
        override fun valid() = allowed && releases == 0
        override fun close() { releases++ }
    }
    private class Preview(override val size: Size) : MediaPreview {
        override val bytes = size.width.toLong() * size.height * 4
        var closed = false
        override fun close() { check(!closed); closed = true }
    }
    private class Reader(override val info: MediaInfo = MediaInfo("video/mp4", durationMs = 100_000)) : NativeReader {
        var closing = 0
        var inside = false
        val reads = mutableListOf<MediaTarget>()
        val allocations = mutableListOf<Preview>()
        var onDecode: (Int) -> Unit = {}
        var actual: (Long) -> Long? = { it + 3 }
        var labels = emptyList<String>()
        var sheetFailure = false
        private fun allocate(size: Size) = Preview(size).also(allocations::add)
        override fun decode(target: MediaTarget, edge: Int, check: () -> Unit): Decoded {
            kotlin.check(!inside)
            inside = true
            try {
                check()
                reads.add(target)
                onDecode(reads.size)
                return Decoded(allocate(Size(edge, edge)), (target as? MediaTarget.Time)?.let { actual(it.millis) })
            } finally { inside = false }
        }
        override fun sheet(layout: SheetLayout, tiles: List<Tile>, check: () -> Unit): MediaPreview {
            check()
            if (sheetFailure) reject(MediaFailure.MEMORY)
            labels = tiles.map { it.label }
            return allocate(layout.size)
        }
        override fun close() { closing++ }
    }

    private class Web : WebResourceTabs {
        var selection = "web"
        override fun tabRefs() = listOf("web")
        override fun selectedTabRef() = selection
        override fun select(tabRef: String) = (tabRef == selection)
        override fun close(tabRef: String) = true
        override fun back() = false
    }

    private val live = PickerAdmission({ true }, { true }, { true })
    private val source = Reader()
    private val grant = Grant()
    private val handle = MediaHandle(grant, source, { true })
    private fun rejected(reason: MediaFailure, action: () -> Any) {
        val error = runCatching(action).exceptionOrNull()
        assertEquals(reason, (error as? MediaProblem)?.reason)
    }
    override fun tearDown() { handle.close() }

    fun testPickerAdmission() {
        assertFalse(PickerAdmission().enabled())
        assertFalse(PickerAdmission({ true }, { false }, { true }).enabled())
        assertFalse(PickerAdmission({ true }, { true }, { false }).enabled())
        assertTrue(live.accepts(true, true, true, false))
        assertFalse(live.accepts(false, true, true, false))
        assertFalse(live.accepts(true, false, true, false))
        assertFalse(live.accepts(true, true, false, false))
        assertFalse(live.accepts(true, true, true, true))
    }

    fun testSystemPickerDeliversOnlyOnceToCurrentReceiver() {
        val requests = PickerReplies<String>(0xffff, 0x8000)
        val delivered = mutableListOf<String>()
        val first = requests.beginLocal { value, flags ->
            delivered.add("$value/$flags")
            assertNotNull(requests.begin { delivered.add("existing/$it") })
        }!!
        assertEquals(0xffff, first)
        assertNull(requests.begin { fail("Concurrent picker") })
        requests.deliver(17, "stale", 1)
        requests.deliver(first, "selected", 1)
        requests.deliver(first, "duplicate", 1)
        requests.deliver(0x8000, "legacy", 7)
        val abandoned = requests.beginLocal { _, _ -> fail("Abandoned result") }!!
        requests.abandon()
        requests.deliver(abandoned, "abandoned", 1)
        assertEquals(listOf("selected/1", "existing/legacy"), delivered)
    }

    fun testOwnerLossTerminatesPublishedBatch() {
        var permission = true
        val lease = object : LocalReadGrant {
            var released = 0
            override fun valid() = permission
            override fun close() { released++ }
        }
        MediaHandle(lease, source, { true }).use { local ->
            val response = local.capture(interval(1, 2, 4), true)
            permission = false
            assertNull(response.contactSheet())
            rejected(MediaFailure.REVOKED) { local.show(MediaTarget.Time(1)) }
            assertEquals(1, lease.released)
            assertTrue(source.allocations.all { it.closed })
        }
    }

    fun testVerifiedMimeAndCorruption() {
        val pdf = "%PDF-1.7".toByteArray()
        assertEquals("application/pdf", verifiedMime("application/pdf", pdf))
        assertEquals("video/mp4", verifiedMime("video/mp4", "0000ftypisom".toByteArray()))
        assertEquals("image/webp", verifiedMime("image/webp", "RIFF0000WEBP".toByteArray()))
        rejected(MediaFailure.MIME_MISMATCH) { verifiedMime("image/png", pdf) }
        rejected(MediaFailure.CORRUPT) { verifiedMime("application/pdf", "garbage".toByteArray()) }
        rejected(MediaFailure.UNSUPPORTED) { verifiedMime("text/html", pdf) }
        rejected(MediaFailure.UNSEEKABLE) { MediaInfo("video/webm") }
        rejected(MediaFailure.CORRUPT) { MediaInfo("application/pdf", 0) }
    }

    fun testTextPagesAndRotation() {
        val text = "z".repeat(4095) + "📝"
        val pages = textPages(text.toByteArray())
        assertEquals(2, pages.size)
        assertEquals(text, pages.joinToString(""))
        rejected(MediaFailure.CORRUPT) { textPages(byteArrayOf(-128)) }
        rejected(MediaFailure.TOO_LARGE) { textPages(ByteArray(MAX_TEXT_BYTES + 1)) }
        assertEquals(Size(112, 224), fitSize(1600, 800, 224, 90))
        assertEquals(Size(224, 112), fitSize(1600, 800, 224, 180))
        assertEquals(Size(112, 224), fitSize(1600, 800, 224, 270))
        rejected(MediaFailure.CORRUPT) { fitSize(10, 10, 224, 13) }
    }

    fun testSixteenYuvFramesUseCropStrideAndPresentationOrder() {
        val chroma = ByteBuffer.wrap(byteArrayOf(0, -128, 0, -128, 0)).apply { position(1) }
        val neutral = FramePlane(chroma, 4, 2)
        val reader = object : NativeReader {
            override val info = MediaInfo("video/mp4", durationMs = 100_000)
            val times = mutableListOf<Long>()
            override fun decode(target: MediaTarget, edge: Int, check: () -> Unit): Decoded {
                val pts = (target as MediaTarget.Time).millis + 8
                times.add(pts)
                val luma = ByteBuffer.wrap(byteArrayOf(9, 0, 16, -21, 0, 0, 0, 0, -21, 16, 0, 0, 0))
                    .apply { position(1) }
                val pixels = FramePixels(listOf(FramePlane(luma, 6, 1), neutral, neutral), 1, 0, 2, 2, edge)
                val rows = mutableListOf<List<Int>>()
                var scratch: IntArray? = null
                pixels.render(check) { _, row -> rows.add(row.toList()); scratch = row }
                assertEquals(listOf(listOf(0xff000000.toInt(), -1), listOf(-1, 0xff000000.toInt())), rows)
                assertTrue(scratch!!.all { it == 0 })
                assertEquals(1, luma.position())
                return Decoded(Preview(pixels.size), pts)
            }
            override fun sheet(layout: SheetLayout, tiles: List<Tile>, check: () -> Unit) = Preview(layout.size)
            override fun close() = Unit
        }
        MediaHandle(Grant(), reader, { true }).use { local ->
            val result = local.capture(interval(400, 3200, 16), true)
            assertEquals(16, result.samples.size)
            assertEquals(reader.times, result.samples.map { it.decodedMillis })
            assertEquals(1, chroma.position())
            assertNotNull(result.contactSheet())
        }
    }

    fun testOversizeAndTruncatedYuvRejectedBeforePublication() {
        val plane = FramePlane(ByteBuffer.allocate(1), 1, 1)
        val planes = listOf(plane, plane, plane)
        rejected(MediaFailure.TOO_LARGE) { FramePixels(planes, 0, 0, 4096, 4096, 224) }
        rejected(MediaFailure.CORRUPT) {
            FramePixels(planes, 0, 0, 2, 1, 224).render({}) { _, _ -> fail("No incomplete row") }
        }
    }

    fun testRevocationAfterPublicationClearsAllMaterials() {
        val result = handle.capture(interval(0, 2000, 4), true)
        assertNotNull(result.preview(0))
        grant.allowed = false
        assertNull(result.preview(1))
        assertNull(result.contactSheet())
        assertTrue(source.allocations.all { it.closed })
        assertEquals(1, grant.releases)
    }

    fun testB54BlurDuringSeekFencesLateCompletion() {
        var queued: Runnable? = null
        val adapter = LocalTabAdapter(Web(), Executor { queued = it }, live)
        assertTrue(adapter.open(handle))
        val delayed = adapter.read(LocalResourceRequest.Seek(5))
        assertFalse(delayed.isDone)
        adapter.foreground(false)
        assertTrue(delayed.join() is LocalResourceResult.Unavailable)
        queued!!.run()
        assertTrue(source.reads.isEmpty())
        adapter.close()
        assertEquals(1, grant.releases)
    }

    fun testSequentialSixteenWithLinkedOriginalsAndSheet() {
        val targets = interval(4000, 4000, 16)
        val result = handle.capture(targets, true)
        assertEquals(targets, source.reads)
        assertFalse(result.partial)
        assertEquals((0..15).toList(), result.samples.map { it.ordinal })
        assertEquals(targets.map { it.millis + 3 }, result.samples.map { it.decodedMillis })
        assertEquals(Size(896, 1024), result.contactSheet()!!.size)
        assertEquals("4000 → 4003 ms", source.labels.first())
        assertTrue(source.allocations.sumOf { it.bytes } <= MAX_RASTER_BYTES)
        val original = result.samples[6].original!!
        val viewed = handle.follow(original)
        assertEquals(28_003L, viewed.samples.single().decodedMillis)
        assertEquals(SCREEN_EDGE, viewed.preview(0)!!.size.width)
        MediaHandle(Grant(), Reader(), { true }).use { other ->
            rejected(MediaFailure.REVOKED) { other.follow(original) }
        }
        handle.close()
        assertTrue(source.allocations.all { it.closed })
        assertNull(result.contactSheet())
        rejected(MediaFailure.REVOKED) { handle.follow(original) }
    }

    fun testSparseSeeksAndPartialItemsPreserveOrder() {
        source.onDecode = { if (it == 2) reject(MediaFailure.CORRUPT) }
        val times = listOf(90_000L, 10L, 10L, -1L, 100_000L).map(MediaTarget::Time)
        val result = handle.capture(times, true)
        assertTrue(result.partial)
        assertEquals(times, result.samples.map { it.requested })
        assertEquals(listOf(null, MediaFailure.CORRUPT, null, MediaFailure.OUT_OF_RANGE, MediaFailure.OUT_OF_RANGE),
            result.samples.map { it.failure })
        assertNull(result.preview(1))
        assertEquals(times.take(3), source.reads)
        assertTrue(source.labels[1].contains("Missing"))
    }

    fun testLimitsAndOverflowBeforeDecode() {
        assertTrue(runCatching { handle.capture(emptyList()) }.isFailure)
        assertTrue(runCatching { handle.capture(List(17) { MediaTarget.Time(0) }) }.isFailure)
        assertTrue(runCatching { interval(Long.MAX_VALUE, 2, 2) }.isFailure)
        assertTrue(runCatching { interval(1, 0, 1) }.isFailure)
        assertTrue(source.reads.isEmpty())
    }

    fun testFalseReadyAndUnseekableMedia() {
        source.actual = { null }
        val absent = handle.capture(interval(2, 1, 1), true)
        assertEquals(MediaFailure.NO_FRAME, absent.samples.single().failure)
        assertEquals(MediaFailure.NO_FRAME, absent.sheetFailure)
        assertNull(absent.preview(0))
        assertTrue(source.allocations.single().closed)
        source.onDecode = { reject(MediaFailure.UNSEEKABLE) }
        assertEquals(MediaFailure.UNSEEKABLE, handle.show(MediaTarget.Time(5)).samples.single().failure)
    }

    fun testMemoryPressurePreservesPriorSamplesAndSuppressesSheet() {
        val limit = THUMB_EDGE.toLong() * THUMB_EDGE * 4
        MediaHandle(Grant(), source, { true }, limit).use {
            val result = it.capture(interval(10, 1, 16), true)
            assertNotNull(result.preview(0))
            assertEquals(15, result.samples.count { sample -> sample.failure == MediaFailure.MEMORY })
            assertEquals(MediaFailure.MEMORY, result.sheetFailure)
            assertEquals(2, source.reads.size)
            assertTrue(source.allocations.last().closed)
        }
    }

    fun testSheetAllocationFailureDoesNotLoseFrames() {
        source.sheetFailure = true
        val result = handle.capture(interval(0, 1, 3), true)
        assertEquals(MediaFailure.MEMORY, result.sheetFailure)
        assertNotNull(result.preview(2))
        assertNull(result.contactSheet())
    }

    fun testRevocationAtDecodeClearsCompletedAndLatePixels() {
        source.onDecode = { if (it == 4) grant.allowed = false }
        rejected(MediaFailure.REVOKED) { handle.capture(interval(10, 1, 16), true) }
        assertTrue(source.allocations.all { it.closed })
        assertEquals(4, source.reads.size)
        assertEquals(1, grant.releases)
        assertEquals(1, source.closing)
        handle.close()
        assertEquals(1, grant.releases)
    }

    fun testProtectedFrameIsNeverReturned() {
        source.onDecode = { if (it == 2) reject(MediaFailure.PROTECTED) }
        rejected(MediaFailure.PROTECTED) { handle.capture(interval(10, 1, 16), true) }
        assertTrue(source.allocations.single().closed)
        assertFalse(handle.available())
    }

    fun testCancellationDropsLateResultAndRejectsOverlap() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        source.onDecode = { reached.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val running = CompletableFuture.supplyAsync {
            runCatching { handle.capture(interval(2, 1, 16), true) }.exceptionOrNull()
        }
        assertTrue(reached.await(5, TimeUnit.SECONDS))
        try {
            rejected(MediaFailure.BUSY) { handle.show(MediaTarget.Time(4)) }
            handle.cancel()
        } finally { release.countDown() }
        assertEquals(MediaFailure.CANCELLED, (running.get(5, TimeUnit.SECONDS) as MediaProblem).reason)
        assertEquals(1, source.reads.size)
        assertTrue(source.allocations.single().closed)
    }

    fun testB54FrameRequiresDecodedReadinessAndSelectedLocalTab() {
        val adapter = LocalTabAdapter(Web(), Executor(Runnable::run), live)
        assertTrue(adapter.open(handle))
        assertEquals(2, adapter.rows().size)
        val selected = adapter.rows().single { it.selected }.tabRef
        fun read(request: LocalResourceRequest) = adapter.read(request).get(2, TimeUnit.SECONDS)
        assertTrue(read(LocalResourceRequest.Frame) is LocalResourceResult.Unavailable)
        val position = (read(LocalResourceRequest.Seek(300)) as LocalResourceResult.Value).reply as LocalViewerReply.Position
        assertEquals(303L, position.actualMillis)
        val ready = (read(LocalResourceRequest.Ready) as LocalResourceResult.Value).reply
        val frame = (read(LocalResourceRequest.Frame) as LocalResourceResult.Value).reply as LocalViewerReply.Frame
        assertEquals(position.sourceRevision, ready.sourceRevision)
        assertEquals(ready.sourceRevision, frame.sourceRevision)
        assertEquals(1, source.reads.size)
        val bitmap = frame.frame as LocalImageFrame
        assertNotNull(bitmap.preview())
        assertTrue(adapter.select("web"))
        assertNull(bitmap.preview())
        assertTrue(read(LocalResourceRequest.Ready) is LocalResourceResult.Unavailable)
        assertTrue(adapter.select(selected))
        adapter.revoke(handle)
        assertTrue(read(LocalResourceRequest.Ready) is LocalResourceResult.Unavailable)
        adapter.close()
        assertEquals(1, grant.releases)
    }

    fun testB54PageReadyForPdfTextAndStillImage() {
        for (type in listOf(MediaInfo("application/pdf", 3), MediaInfo("text/plain", 3), MediaInfo("image/png"))) {
            val adapter = LocalTabAdapter(Web(), Executor(Runnable::run), live)
            val reader = Reader(type)
            val local = MediaHandle(Grant(), reader, { true })
            assertTrue(adapter.open(local))
            if (type.pages != null) {
                val page = adapter.read(LocalResourceRequest.Page(2)).join() as LocalResourceResult.Value
                assertEquals(2, (page.reply as LocalViewerReply.Page).index)
            }
            val ready = adapter.read(LocalResourceRequest.Ready).join() as LocalResourceResult.Value
            assertTrue(ready.reply is LocalViewerReply.Ready)
            assertEquals(1, reader.reads.size)
            val frame = adapter.read(LocalResourceRequest.Frame).join()
            assertEquals(type.kind != MediaKind.TEXT, frame is LocalResourceResult.Value)
            assertTrue(adapter.back())
            assertEquals(1, reader.closing)
            adapter.close()
        }
    }
}
