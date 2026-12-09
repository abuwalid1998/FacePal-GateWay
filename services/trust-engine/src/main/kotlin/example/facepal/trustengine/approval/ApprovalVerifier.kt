package example.facepal.trustengine.approval

import example.facepal.crypto.JwsFormatException
import example.facepal.crypto.StrictJws
import java.math.BigDecimal
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** The payment request as stored by the payment request service: what the phone must have signed. */
data class StoredRequest(
    val id: String,
    val tenantId: String,
    val status: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val merchantName: String,
    val terminalId: String,
    val nonce: String,
    val issuedAt: Instant,
    val stepUpRequired: Boolean = false,
)

enum class DeviceStatus { ACTIVE, SUSPENDED, REVOKED }

/** A registered device key (FPID vault, stage K). [accountRefs] are the FPID's account token references. */
data class Device(
    val deviceId: String,
    val keyId: String,
    val tenantId: String,
    val fpid: String,
    val status: DeviceStatus,
    val publicKey: ECPublicKey,
    val accountRefs: Set<String>,
)

/** Looks up device keys. Never cached: a revocation must take effect on the next approval (< 1 s). */
fun interface DeviceDirectory {
    fun byKeyId(keyId: String): Device?
}

/**
 * Nonces already used. [holder] tells which approval (by digest) used a nonce; [claim] records
 * it atomically and returns the earlier holder if another approval got there first.
 */
interface ReplayStore {
    fun holder(nonce: String): String?

    fun claim(nonce: String, approvalDigest: String, ttl: Duration): String?
}

/** A tenant's face check thresholds (tenants/<id>.yaml, `face_check`). Boundaries pass. */
data class Thresholds(val minMatch: BigDecimal, val minLiveness: BigDecimal, val minRppg: BigDecimal, val maxDeepfake: BigDecimal)

fun interface ThresholdSource {
    fun forTenant(tenantId: String): Thresholds
}

sealed interface Verdict {
    data class Accepted(
        val deviceId: String,
        val keyId: String,
        val fpid: String,
        val sourceAccountRef: String,
        val stepUp: Boolean,
        val evidence: LivenessEvidence,
    ) : Verdict

    data class Refused(val code: String) : Verdict
}

/**
 * The trust engine's checks (docs/design/solution-design.md 4.8), in order, refusing on the first
 * failure with a specific code. Signature checks come before any comparison of signed fields,
 * and the nonce is claimed only when everything else has passed, so a refused approval (a bad
 * look, say) does not burn the request.
 */
class ApprovalVerifier(
    private val devices: DeviceDirectory,
    private val replay: ReplayStore,
    private val thresholds: ThresholdSource,
    private val clock: Clock = Clock.systemUTC(),
    private val validity: Duration = Duration.ofSeconds(120),
    private val skew: Duration = Duration.ofSeconds(5),
    private val replayTtl: Duration = Duration.ofMinutes(10),
) {
    fun verify(payerTenantId: String, request: StoredRequest, approvalJws: String, livenessEvidence: String): Verdict {
        // 1. Well formed: strict compact JWS, alg exactly ES256, payload per the challenge schema.
        val jws: StrictJws
        val challenge: Challenge
        try {
            jws = StrictJws.parse(approvalJws, TYPE, maxLength = 8192)
            challenge = Challenge.parse(jws.payload)
        } catch (e: JwsFormatException) {
            return refused(MALFORMED)
        } catch (e: FormatException) {
            return refused(MALFORMED)
        }

        // 2. The key is known, its device active and enrolled with the payer's bank.
        val device = devices.byKeyId(jws.keyId)
        if (device == null || device.tenantId != payerTenantId || device.keyId != jws.keyId) return refused("DEVICE_UNKNOWN")
        if (device.status != DeviceStatus.ACTIVE) return refused("DEVICE_REVOKED")

        // 3. ECDSA P-256 over the exact bytes received.
        if (!jws.isSignedBy(device.publicKey)) return refused("SIGNATURE_INVALID")

        // 4. The request is still waiting for an approval.
        if (request.status != "CREATED") return refused("REQUEST_NOT_PENDING")

        // 5. Every signed field equals what FacePal stored and the device registry knows.
        mismatch(challenge, request, device, jws.keyId)?.let { return refused("FIELD_MISMATCH:$it") }

        // 6. Within 120 s of issue; signed neither in the future nor before the request existed.
        val now = clock.instant()
        if (now.isAfter(request.issuedAt.plus(validity))) return refused("EXPIRED")
        if (challenge.signedAt.isAfter(now.plus(skew)) || challenge.signedAt.isBefore(request.issuedAt.minus(skew))) {
            return refused("CLOCK_SKEW")
        }

        // 7. The nonce has not been used by another approval.
        val digest = digest(approvalJws, livenessEvidence)
        replay.holder(challenge.nonce)?.let { if (it != digest) return refused("REPLAY") }

        // 8. Evidence: the bytes the phone hashed, attestation, real camera, tenant thresholds.
        val evidence =
            when (val e = checkEvidence(livenessEvidence, challenge, payerTenantId)) {
                is EvidenceCheck.Bad -> return refused(e.code)
                is EvidenceCheck.Ok -> e.evidence
            }

        // Claimed last and atomically: two different approvals racing for one nonce, one wins.
        val earlier = replay.claim(challenge.nonce, digest, replayTtl)
        if (earlier != null && earlier != digest) return refused("REPLAY")
        return Verdict.Accepted(device.deviceId, device.keyId, device.fpid, challenge.sourceAccountRef, challenge.stepUp, evidence)
    }

    private fun mismatch(c: Challenge, r: StoredRequest, d: Device, headerKid: String): String? = when {
        c.requestId != r.id -> "request_id"
        c.tenantId != r.tenantId -> "tenant_id"
        c.amount != r.amount -> "amount"
        c.currency != r.currency -> "currency"
        c.merchantId != r.merchantId -> "merchant_id"
        c.merchantName != r.merchantName -> "merchant_name"
        c.terminalId != r.terminalId -> "terminal_id"
        c.sourceAccountRef !in d.accountRefs -> "source_account_ref"
        !constantTimeEquals(c.nonce, r.nonce) -> "nonce"
        c.issuedAt != r.issuedAt -> "issued_at"
        c.deviceId != d.deviceId -> "device_id"
        c.keyId != headerKid -> "key_id"
        c.stepUp != r.stepUpRequired -> "step_up"
        else -> null
    }

    private sealed interface EvidenceCheck {
        data class Ok(val evidence: LivenessEvidence) : EvidenceCheck

        data class Bad(val code: String) : EvidenceCheck
    }

    private fun checkEvidence(encoded: String, c: Challenge, tenantId: String): EvidenceCheck {
        fun bad(code: String) = EvidenceCheck.Bad(code)
        if (encoded.length > 16384 || !BASE64URL.matches(encoded)) return bad("EVIDENCE_MALFORMED")
        val bytes =
            try {
                Base64.getUrlDecoder().decode(encoded)
            } catch (ex: IllegalArgumentException) {
                return bad("EVIDENCE_MALFORMED")
            }
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != encoded) return bad("EVIDENCE_MALFORMED")
        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (!constantTimeEquals(hash, c.livenessEvidenceSha256)) return bad("EVIDENCE_HASH_MISMATCH")
        val e =
            try {
                LivenessEvidence.parse(bytes)
            } catch (ex: FormatException) {
                return bad("EVIDENCE_MALFORMED")
            }
        if (e.attestation != "passed") return bad("EVIDENCE_ATTESTATION_FAILED")
        if (e.cameraIntegrity != "real") return bad("EVIDENCE_CAMERA_NOT_REAL")
        if (e.rooted) return bad("EVIDENCE_DEVICE_ROOTED")
        val t = thresholds.forTenant(tenantId)
        return when {
            e.match < t.minMatch -> bad("EVIDENCE_MATCH_LOW")
            e.liveness < t.minLiveness -> bad("EVIDENCE_LIVENESS_LOW")
            e.rppg < t.minRppg -> bad("EVIDENCE_RPPG_LOW")
            e.deepfake > t.maxDeepfake -> bad("EVIDENCE_DEEPFAKE_HIGH")
            else -> EvidenceCheck.Ok(e)
        }
    }

    private fun refused(code: String) = Verdict.Refused(code)

    companion object {
        const val TYPE = "facepal-approval+jws"
        const val MALFORMED = "APPROVAL_MALFORMED"
        private val BASE64URL = Regex("^[A-Za-z0-9_-]+$")

        /** Identifies one approval: a retry of the same bytes is the same approval, not a replay. */
        fun digest(approvalJws: String, livenessEvidence: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(approvalJws.toByteArray())
            md.update(0)
            md.update(livenessEvidence.toByteArray())
            return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest())
        }

        private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
