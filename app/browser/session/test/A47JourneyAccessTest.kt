package io.github.mymayankyadav.lemma.browser.journey

import io.github.mymayankyadav.lemma.browser.local.resource.*
import org.junit.Assert.*
import org.junit.Test

class A47JourneyAccessTest {
    private class Source : JourneyAuthority {
        var verified = true
        var goals = false
        var workflows = false
        var viewer = false
        var current = true
        var until = 500L
        override fun approvedKit() = verified
        override fun current(owner: String, session: String) = current && owner == "owner" && session == "session"
        override fun workflows() = workflows
        override fun habitGoals() = goals
        override fun localFilesAvailable() = viewer
        override fun expiresAtElapsed() = until
    }

    private val source = Source()
    private fun active(at: Long = 100) = JourneyAccess.active("owner", "session", at)

    @Test fun onlyTheCompleteLinkedKitAndInstalledHistoryBoundaryCanParticipate() {
        assertFalse(JourneyKitCheck.linked(false))
        assertTrue(JourneyKitCheck.linked(true))
    }

    @Test fun mountedOwnersReceiveRevocationAndIgnoreStaleClose() {
        var changes = 0
        val subscription = JourneyAccess.observe { changes++ }
        val first = JourneyAccess.bind(source, "owner", "session")
        val second = JourneyAccess.bind(source, "owner", "session")
        first.close()
        assertEquals(2, changes)
        assertNotNull(active())
        second.close()
        assertEquals(3, changes)
        subscription.close()
        JourneyAccess.bind(source, "owner", "session").close()
        assertEquals(3, changes)
    }

    @Test fun offByDefaultAndPositivePermissionsAreIndependent() {
        JourneyAccess.bind(source, "owner", "session").use {
            val grant = checkNotNull(active())
            assertFalse(grant.sites(100))
            assertFalse(grant.files(100))
            source.goals = true
            assertTrue(grant.sites(100))
            source.workflows = true
            assertFalse(grant.files(100))
            source.viewer = true
            assertTrue(grant.files(100))
            source.goals = false
            assertFalse(grant.sites(100))
            assertTrue(grant.files(100))
            source.workflows = false
            assertFalse(grant.files(100))
        }
        assertNull(active())
    }

    @Test fun aChangedKitOrSessionFencesEvenAlreadyMountedReaders() {
        source.goals = true
        source.workflows = true
        source.viewer = true
        JourneyAccess.bind(source, "owner", "session").use {
            val grant = checkNotNull(active())
            assertNull(JourneyAccess.active("owner", "other", 100))
            assertNull(JourneyAccess.active("other", "session", 100))
            assertNull(active(500))
            assertNull(active(-1))
            source.verified = false
            assertFalse(grant.files(100))
            assertFalse(grant.sites(100))
            source.verified = true
            source.current = false
            assertNull(active())
            source.current = true
            source.until++
            assertNull(active())
        }
    }

    @Test fun closingAnObsoleteAuthorityCannotCancelTheReplacement() {
        val first = JourneyAccess.bind(source, "owner", "session")
        val old = checkNotNull(active())
        JourneyAccess.bind(source, "owner", "session").use {
            val second = checkNotNull(active())
            assertNotSame(old,second)
            assertFalse(old.current(100))
            first.close()
            assertSame(second,active())
        }
        assertNull(active())
    }

    @Test fun sessionRevocationFencesAVisibleViewerAndCollection() {
        source.workflows = true
        source.viewer = true
        source.goals = true
        JourneyAccess.bind(source, "owner", "session").use {
            val prior = checkNotNull(active())
            JourneyAccess.revoke()
            assertFalse(prior.files(100))
            assertFalse(prior.sites(100))
            assertNull(active())
        }
    }

    @Test fun samplesAreBoundedAndOrderedEvenForVeryShortRecordings() {
        for (length in listOf(1L, 2L, 15L, 16L, 40_000L, Long.MAX_VALUE / 1000)) {
            val info = MediaInfo("video/mp4", durationMs = length)
            val samples = sampleTargets(info)
            assertEquals(minOf(16L, length).toInt(), samples.size)
            assertTrue(samples.all(info::permits))
            val millis = samples.map { (it as MediaTarget.Time).millis }
            assertEquals(millis, millis.sorted().distinct())
            assertEquals(0L, millis.first())
        }
        assertEquals(List(3) { MediaTarget.Page(it) }, sampleTargets(MediaInfo("application/pdf", pages = 3)))
        assertEquals(16, sampleTargets(MediaInfo("application/pdf", pages = 200)).size)
        assertEquals(listOf(MediaTarget.Still), sampleTargets(MediaInfo("image/jpeg")))
    }

    @Test fun failureToVerifyACapabilityIsUnavailable() {
        val broken = object : JourneyAuthority by source {
            override fun approvedKit(): Boolean = error("unavailable")
        }
        JourneyAccess.bind(broken, "owner", "session").use { assertNull(active()) }
    }
}
