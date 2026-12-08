package io.github.mymayankyadav.lemma.browser.securefill

import org.lemma.browser.agent.DriveAuditEvent
import java.util.Base64

/** The only signed approval material that can reach the Android audit. */
internal class ApprovalAuditProof(val frameSha256: String, signatureDer: ByteArray) {
    private val signature = signatureDer.copyOf()

    init {
        require(frameSha256.matches(Regex("[0-9a-f]{64}")))
        require(isCanonicalDer(signature))
    }

    fun signatureDer(): ByteArray = signature.copyOf()

    companion object {
        fun fromEvent(event: DriveAuditEvent): ApprovalAuditProof? =
            event.secureFillEvidence?.let { fromBase64(it.stepSummaryDigest, it.signature) }
                ?: event.approval?.let { ApprovalAuditProof(it.frameSha256, it.signature.bytes()) }

        fun fromBase64(frameSha256: String, signature: String): ApprovalAuditProof {
            require(signature.length in 12..96)
            val der = Base64.getDecoder().decode(signature)
            require(Base64.getEncoder().encodeToString(der) == signature)
            return ApprovalAuditProof(frameSha256, der)
        }

        private fun isCanonicalDer(bytes: ByteArray): Boolean {
            if (bytes.size !in 8..72 || bytes[0] != 0x30.toByte() || bytes[1].toInt() != bytes.size - 2) return false
            var offset = 2
            repeat(2) {
                if (offset + 2 >= bytes.size || bytes[offset] != 0x02.toByte()) return false
                val length = bytes[offset + 1].toInt()
                offset += 2
                if (length !in 1..33 || offset + length > bytes.size) return false
                val first = bytes[offset].toInt()
                if (first < 0 || length == 33 && first != 0 || first == 0 &&
                    (length == 1 || bytes[offset + 1] >= 0)) return false
                offset += length
            }
            return offset == bytes.size
        }
    }
}
