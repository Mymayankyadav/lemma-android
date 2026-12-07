package io.github.mymayankyadav.lemma.browser.securefill

import java.util.UUID

object SecureFillFrameTest {
    private val session = UUID.fromString("d0ec0167-51f6-495f-8c2e-bb6cf506ea05")
    private const val now = 1_796_643_600_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val code = codeFrame(now - 590_000, now + 60_000)
        val approvedCode = checkNotNull(parse(code))
        check(approvedCode.bytes.contentEquals(code.toByteArray()))
        check(approvedCode.expiresAtMillis == now + 10_000)
        check(approvedCode.code && approvedCode.origin.value == "https://signin.example")
        val password = frame("password", "null", "null", now + 60_000)
        val approvedPassword = checkNotNull(parse(password))
        check(approvedPassword.bytes.contentEquals(password.toByteArray()))
        check(!approvedPassword.code && approvedPassword.expiresAtMillis == now + 60_000)
        check(SecureFillFrame.parse(code.toByteArray(), UUID.randomUUID(), now) == null)
        check(parse(codeFrame(now - 600_000, now + 60_000)) == null)
        check(parse(codeFrame(now + 1, now + 60_000)) == null)
        check(parse(codeFrame(now - 1, now)) == null)
        check(parse(codeFrame(now - 1, now + 60_001)) == null)
        check(parse(frame("password", "$now", "null", now + 60_000)) == null)
        check(parse(frame("password", "null", "\"sender\"", now + 60_000)) == null)
        check(parse(code.replace("\"kind\":\"code\"", "\"kind\":\"password\"")) == null)
        check(parse(code.replace("\"field\":\"e12\"", "\"field\":\"e00\"")) == null)
        check(parse(code.replace("\"target\":\"2/7/13\"", "\"target\":\"renderer\"")) == null)
        check(parse(code.replace("https://signin.example", "https://signin.example:443")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":1,\"version\":1")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":\"1\"")) == null)
        check(parse(code.replace("\"version\":1", "\"version\":1.0")) == null)
        check(parse(" $code") == null)
        check(parse(code.replace("\"sender\":", "\"sender\" :")) == null)
        check(parse(code.replace("लेम्मा\\\" - SMS", "लेम्मा\u202e - SMS")) == null)
        println("SecureFillFrameTest passed")
    }

    private fun parse(frame: String) = SecureFillFrame.parse(frame.toByteArray(), session, now)

    private fun codeFrame(arrival: Long, expires: Long) = frame("code", "$arrival", "\"लेम्मा\\\" - SMS\"", expires)

    private fun frame(kind: String, arrival: String, sender: String, expires: Long) =
        """{"action":"secret.fill.$kind","arrivalMillis":$arrival,"expiresAtMillis":$expires,"field":"e12","kind":"$kind","origin":"https://signin.example","sender":$sender,"session":"$session","snapshot":"1760241400123:7","step":"651fbb5d-0929-47c8-ac2d-2ae71fa9ffe8","tab":"t1","target":"2/7/13","version":1}"""
}
