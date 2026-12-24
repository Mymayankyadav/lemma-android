package io.github.mymayankyadav.lemma.browser.features

import org.lemma.browser.approvals.look.Assistant
import java.io.IOException

object A61AssistantTest {
    @JvmStatic fun main(args: Array<String>) {
        val values = listOf(
            "claude" to Assistant.CLAUDE,
            "chatgpt" to Assistant.CHATGPT,
            "other" to Assistant.OTHER,
            "Claude" to Assistant.OTHER,
            "claude.ai" to Assistant.OTHER
        )
        for ((name, result) in values) {
            check(CompanionRequest.assistantAnswer { 200 to "\"" + name + "\"" } == result)
        }
        for (unknown in listOf("null", "", "claude", "{}", "[\"chatgpt\"]")) {
            check(CompanionRequest.assistantAnswer { 200 to unknown } == Assistant.OTHER)
        }
        check(CompanionRequest.assistantAnswer { 404 to "\"claude\"" } == Assistant.OTHER)
        check(CompanionRequest.assistantAnswer { throw IOException() } == Assistant.OTHER)
        println("A61_ASSISTANT_PASS")
    }
}
