package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.nio.file.Files

/** A Stop that Core has not confirmed is sent again. The run itself, its journal and the slot on disk are production code. */
object A42StopRetryTest {
    private const val MINUTE = 60_000L

    /** Only the owner's name and the files outlive a process. */
    private class Phone(val run: NativeHarness, var owner: String = run.seat.owner) {
        val sent = mutableListOf<PendingStop>()
        var online = false
        var elapsed = 0L
        lateinit var stops: WorkflowStops
        init { restart() }

        fun restart() {
            val identity = owner
            stops = WorkflowStops(journal(identity, "native-phone", "stop-queue-v1"), { run.now }) {
                journal(identity, it.device, it.run)
            }
        }
        private fun journal(owner: String, device: String, id: String) = WorkflowJournal(run.root, owner, device, id) { run.secret }
        fun send() = stops.send(elapsed) { sent += it; online }
    }

    private fun NativeHarness.stopOffline(phone: Phone) {
        offline = true
        stops = phone.stops
        runner.retire()
        runtime.cancel(run)
        runner.stop()
        check(!runner.syncStop() && !fallback)
    }

    @JvmStatic fun main(args: Array<String>) {
        fun scenario(name: String, body: NativeHarness.(Phone) -> Unit) = NativeHarness().use { harness ->
            val phone = Phone(harness)
            harness.stops = phone.stops
            harness.body(phone)
            println("A42 Stop passed: $name")
        }
        scenario("an offline Stop is sent again after a restart and never continues the run") { phone ->
            start()
            next()
            val before = operations.toList()
            stopOffline(phone)
            check(runner.status()!!.let { it.state == "stopped" && it.stopPending })
            phone.restart()
            stops = phone.stops
            // Core still lists the run. The phone does not offer it.
            check(discovery.list().isEmpty())
            check(phone.send() == MINUTE && phone.stops.waiting(run))
            phone.online = true
            phone.elapsed += MINUTE
            check(phone.send() == null && !phone.stops.waiting(run))
            check(phone.sent == List(2) { PendingStop(seat.task, seat.device, run) })
            check(runner.status()!!.let { it.state == "stopped" && !it.stopPending })
            phone.elapsed += MINUTE
            check(phone.send() == null && phone.sent.size == 2)
            check(operations.drop(before.size) == listOf("workflow_stop", "workflow_list") && actions.isEmpty())
        }
        scenario("a confirmed Stop leaves nothing to send") { phone ->
            start()
            runner.retire()
            check(runner.stop() && runner.syncStop() && fallback)
            check(!phone.stops.waiting(run) && phone.send() == null && phone.sent.isEmpty())
        }
        scenario("a Stop before the first checkpoint waits too") { phone ->
            device = checkNotNull(select())
            val offered = discovery.list().single()
            runner = WorkflowRunner(device.program, device.binding, journal, device, this, stops) { now }
            offline = true
            runner.retire()
            check(!runner.stop() && !runner.syncStop() && journal.read() == null)
            check(discovery.select(offered, journal::read) == null && discovery.list().isEmpty())
            phone.online = true
            check(phone.send() == null && phone.sent.single().run == run && !phone.stops.waiting(run))
        }
        scenario("an unreadable list offers, resumes and selects no run") { phone ->
            val ready = discovery.list().single()
            phone.stops.add(PendingStop("task_other1", seat.device, id()))
            check(phone.stops.waiting(run).not() && discovery.list().single().run == ready.run)
            val before = operations.size
            paused = true
            val resumable = discovery.list().single()
            val slot = Files.walk(root).use { files ->
                files.filter { it.fileName.toString() == "checkpoint" }.toList().single()
            }
            val kept = Files.readAllBytes(slot)
            Files.write(slot, kept.copyOf(kept.size - 1))
            check(resumable.canResume && !discovery.resume(resumable) && paused)
            check(discovery.list().isEmpty())
            Files.write(slot, kept)
            paused = false
            val offered = discovery.list().single()
            Files.write(slot, byteArrayOf(1))
            check(discovery.select(offered, journal::read) == null && discovery.list().isEmpty())
            check(operations.drop(before).all { it == "workflow_list" } && journal.read() == null)
            Files.write(slot, kept)
            check(checkNotNull(select()).run == run)
        }
        scenario("another account neither sees nor sends it") { phone ->
            start()
            stopOffline(phone)
            phone.online = true
            phone.owner = id()
            phone.restart()
            check(!phone.stops.waiting(run) && phone.send() == null && phone.sent.isEmpty())
            phone.owner = seat.owner
            phone.restart()
            check(phone.stops.waiting(run) && phone.send() == null && phone.sent.single().run == run)
        }
        scenario("repeated wakes and failures back off") { phone ->
            start()
            stopOffline(phone)
            check(phone.send() == MINUTE)
            phone.elapsed += 1_000
            repeat(5) { check(phone.send() == 29_000L) }
            check(phone.sent.size == 1)
            val delays = List(8) { phone.elapsed += 2 * 60 * MINUTE; checkNotNull(phone.send()) / MINUTE }
            check(delays == listOf(2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L)) { delays.toString() }
            now += 31 * 86_400_000L
            phone.elapsed += 60 * MINUTE
            check(phone.send() == null && phone.sent.size == 9)
        }
        scenario("a run that Core refuses does not hold back the others") { phone ->
            val refused = PendingStop("task_gone1", seat.device, id())
            phone.stops.add(refused)
            phone.stops.add(refused)
            start()
            stopOffline(phone)
            fun round() = phone.stops.send(phone.elapsed) { phone.sent += it; it != refused }
            check(round() == MINUTE && phone.sent == listOf(refused) && phone.stops.waiting(run))
            phone.elapsed += MINUTE
            check(round() == MINUTE && phone.sent.map { it.run } == listOf(refused.run, run, refused.run))
            check(!phone.stops.waiting(run) && phone.stops.waiting(refused.run))
        }
    }
}
