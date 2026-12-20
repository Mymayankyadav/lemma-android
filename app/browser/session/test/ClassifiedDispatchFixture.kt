package io.github.mymayankyadav.lemma.browser.session

import java.net.URI
import java.util.concurrent.CompletableFuture
import org.lemma.browser.agent.*
import org.lemma.browser.agent.classify.*

/** Compiled with the pinned Kit to reach its internal constructor. Production enters through GeckoDriveSeat. */
fun classifiedDispatchFixture(
    browser: DriveBrowser, policy: DrivePolicy, guard: DriveGuard, audit: DriveAudit,
    scheduler: DriveScheduler, page: URI, reviewRequired: () -> Boolean,
): ClassifiedStepRunner {
    val classifier = DriveClassifier()
    return ClassifiedStepRunner(browser, policy, guard, audit, scheduler, {
        val labels = if (reviewRequired()) listOf(ReviewElement("heading", "Review your order")) else emptyList()
        val evidence = classifier.review(page, labels)?.let { ReviewPage(page, it) }
        CompletableFuture.completedFuture(evidence)
    }, {}, {})
}
