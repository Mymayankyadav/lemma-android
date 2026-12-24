package io.github.mymayankyadav.lemma.browser.journey

import io.github.mymayankyadav.lemma.browser.drive.workflow.NativeHarness
import java.util.concurrent.CompletableFuture
import org.junit.Assert.*
import org.junit.Test
import org.lemma.browser.agent.tabs.DriveObservationBinding
import org.lemma.browser.shell.companion.drive.*

/** A42's actual encrypted runner, owner discovery and selected native session drive the B56 link. */
class A47NativeWorkflowTest {
    private class Mount : AutoCloseable {
        val seat = NativeHarness(pageReady = true)
        var approved = true
        val reads = mutableListOf<CompletableFuture<ReadyPage>>()
        private val controls = WorkflowControls { seat.now }
        lateinit var adapter: NativeWorkflowAdapter
        private lateinit var binding: DriveObservationBinding
        private lateinit var registration: AutoCloseable
        private lateinit var observation: AutoCloseable
        val openings = mutableListOf<String>()
        val link = DriveWorkflowLink(controls, {
            val lease = adapter.lease() ?: return@DriveWorkflowLink null
            val owner = lease.owner
            WorkflowTask(owner.taskId, owner.sessionRef, owner.generation, listOf(owner.participantId), listOf(lease.tab))
        }, { seat.now })

        init {
            seat.start(mount = false) { runtime ->
                adapter = NativeWorkflowAdapter(runtime, { approved }, { seat.now }, { seat.now },
                    { openings.add(it) }, { seat.cancel() })
                registration = controls.attach(adapter, adapter, adapter::lease,
                    { route, _ -> openings.add(route) }, seat::cancel)
                check(controls.runtimeAvailable())
                observation = adapter.observe { selected, deadline, freshness, budget ->
                    check(deadline > seat.now && freshness == 2_000L && budget > 0)
                    binding = selected
                    CompletableFuture<ReadyPage>().also { reads.add(it) }
                }
                check(reads.isEmpty())
            }
        }

        fun ready() = ReadyPage(binding, "document-v1", seat.now, seat.now + 50, 1, true)
        fun view() = checkNotNull(link.status())
        override fun close() {
            registration.close()
            observation.close()
            seat.close()
        }
    }

    @Test fun realNativeWaitMountsOnlyAfterTheSelectedStepAndConsumesOneMatchingSample() {
        Mount().use { active ->
            assertTrue(active.reads.isEmpty())
            val first = active.view()
            active.seat.next()
            assertFalse(active.link.pause(first))
            val shown = active.view()
            assertEquals(WorkflowPhase.WAITING, shown.run?.phase)
            assertTrue(shown.history.isEmpty())
            assertTrue(active.link.open(shown) {})
            assertEquals(WorkflowRoute.run(active.seat.seat.task, active.seat.run), active.openings.single())
            assertTrue(active.reads.single().complete(active.ready()))
            assertEquals(4L, active.seat.version)
            assertEquals("done", active.seat.runner.status()?.state)
            assertFalse(active.reads.single().complete(active.ready()))
            assertNull(active.link.status())
        }
    }

    @Test fun aChangedTabDocumentBudgetOrGrantCannotAdvanceTheJournal() {
        for (case in 0..6) Mount().use { active ->
            active.seat.next()
            val original = active.ready()
            val sample = when (case) {
                0 -> original.copy(binding = original.binding.copy(stepId = "another"))
                1 -> original.copy(binding = original.binding.copy(tab = original.binding.tab.copy(tabVersion = 2)))
                2 -> original.copy(revision = null)
                3 -> original.copy(reads = 999)
                4 -> original.copy(freshUntil = active.seat.now)
                5 -> original.copy(pageReady = false)
                else -> original.also { active.approved = false }
            }
            active.reads.single().complete(sample)
            assertEquals(2L, active.seat.version)
            assertEquals("waiting", active.seat.runner.status()?.state)
        }
    }

    @Test fun pauseAndStopFenceOldCallbacksOnTheRealRuntime() {
        Mount().use { active ->
            active.seat.next()
            val shown = active.view()
            val sample = active.ready()
            assertTrue(active.link.pause(shown))
            assertTrue(active.seat.paused)
            assertTrue(active.reads.first().isCancelled)
            assertFalse(active.reads.first().complete(sample))
            assertFalse(active.link.resume(shown))
            assertTrue(active.link.resume(active.view()))
            assertFalse(active.seat.paused)
            assertTrue(active.link.stop(active.view()))
            assertFalse(active.seat.runtime.current())
            assertNull(active.link.status())
        }
    }
}
