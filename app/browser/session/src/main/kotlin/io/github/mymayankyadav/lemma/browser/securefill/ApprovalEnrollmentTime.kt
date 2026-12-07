package io.github.mymayankyadav.lemma.browser.securefill

/** Core can verify a proof only against an enrollment that already existed when its frame was issued. */
internal class ApprovalEnrollmentTime(private val completedAtMillis: Long) {
    fun accepts(issuedAtMillis: Long): Boolean = completedAtMillis in 0 until issuedAtMillis
}
