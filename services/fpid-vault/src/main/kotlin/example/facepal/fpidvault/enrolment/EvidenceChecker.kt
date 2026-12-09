package example.facepal.fpidvault.enrolment

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.web.client.RestClient

/** The trust engine's answer on an enrolment face scan: scores against the bank's thresholds. */
data class EvidenceVerdict(val accepted: Boolean, val code: String?)

class EvidenceUnavailable(message: String) : RuntimeException(message)

fun interface EvidenceChecker {
    fun check(tenantId: String, livenessEvidence: String): EvidenceVerdict
}

/**
 * `POST /internal/v1/evidence-checks` on the trust engine (ADR-0015): one place decides whether
 * a face scan's scores are good enough, for enrolments and approvals alike. A check changes
 * nothing, so its Idempotency-Key is a digest of what is checked: a retry is the same request,
 * and the key reveals neither the tenant nor the evidence.
 */
class HttpEvidenceChecker(private val client: RestClient) : EvidenceChecker {
    private data class Answer(@JsonProperty("result") val result: String, @JsonProperty("code") val code: String? = null)

    override fun check(tenantId: String, livenessEvidence: String): EvidenceVerdict {
        val answer =
            client
                .post()
                .uri("/internal/v1/evidence-checks")
                .header("Idempotency-Key", "ev-" + Enrolments.sha256(tenantId + "\n" + livenessEvidence))
                .body(mapOf("tenant_id" to tenantId, "liveness_evidence" to livenessEvidence))
                .exchange { _, response ->
                    if (!response.statusCode.is2xxSuccessful) {
                        throw EvidenceUnavailable(
                            "trust engine answered ${response.statusCode.value()}",
                        )
                    }
                    response.bodyTo(Answer::class.java)
                } ?: throw EvidenceUnavailable("trust engine returned no answer")
        return when (answer.result) {
            "ACCEPTED" -> EvidenceVerdict(true, null)
            "REFUSED" -> EvidenceVerdict(false, answer.code ?: "EVIDENCE_REFUSED")
            else -> throw EvidenceUnavailable("trust engine answered ${answer.result}")
        }
    }
}
