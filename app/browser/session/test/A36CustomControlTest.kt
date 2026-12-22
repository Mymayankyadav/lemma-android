package io.github.mymayankyadav.lemma.browser.session

import java.net.URI
import java.util.concurrent.CompletableFuture
import org.lemma.browser.agent.*
import org.lemma.browser.agent.classify.*

/**
 * A page map calls a control without a role of its own `clickable`. The Kit prepares a click on it as the plain
 * button it is, or for a label as the input that it names.
 */
object A36CustomControlTest {
    private val page = URI("https://shop.example.org/catalogue")

    @JvmStatic fun main(args: Array<String>) {
        clicks()
        review()
        println("A36_CUSTOM_CONTROL_PASS")
    }

    private fun renews(role: String, name: String, type: String, observed: ReviewReference): Boolean {
        val step = DriveStep.Click(ElementRef("123-456-789:1", "e1"))
        val references = ReviewReferences()
        references.capture(listOf(step)) {
            CompletableFuture.completedFuture(object : PreparedBrowserStep {
                override val context = StepContext(step, "t1", page, target = StepTarget(step.target, role, name, type,
                    false, null, null, emptyList(), true, TargetRect(0f, 0f, 20f, 20f)))
            })
        }.join()
        references.observe(StepContext(DriveStep.ReadMap, "t1", page), "123-456-789:2", listOf(observed))
        return references.renew(step) == DriveStep.Click(ElementRef("123-456-789:2", "e1"))
    }

    private fun clicks() {
        val route = ReviewReference("e1", "clickable", "Garden route")
        // The full map says clickable, the shorter review map says button.
        check(renews("button", "Garden route", "button", route))
        check(renews("button", "Garden route", "button", route.copy(role = "button", type = "button")))
        val label = ReviewReference("e1", "clickable", "Gift wrap")
        check(renews("checkbox", "Gift wrap", "checkbox", label))
        check(renews("checkbox", "Gift wrap, Paper", "checkbox", label))
        for (changed in listOf(route.copy(name = "Delete route"), route.copy(role = "link"), route.copy(role = "text"),
            route.copy(role = "button", type = "submit"))) {
            check(!renews("button", "Garden route", "button", changed)) { changed.toString() }
        }
        // A control that submits a form or opens an address is never a plain custom control.
        check(!renews("button", "Garden route", "submit", route))
        check(!renews("link", "Garden route", "a", route))
        check(!renews("checkbox", "Gift wrap", "checkbox", label.copy(name = "Gift")))
        check(!renews("checkbox", "", "checkbox", label.copy(name = "")))
    }

    private fun review() {
        val classifier = DriveClassifier()
        val account = URI("https://shop.example.org/welcome")
        val password = ReviewElement("textbox", "Password", "password", "current-password")
        for (role in listOf("button", "clickable")) {
            check(classifier.review(account, listOf(password, ReviewElement(role, "Sign in"))) == ClassifiedAction.SIGN_IN) { role }
            check(classifier.review(account, listOf(password, ReviewElement(role, "Show password"))) == null) { role }
        }
        check(classifier.review(account, listOf(password, ReviewElement("text", "Sign in"))) == null)
    }
}
