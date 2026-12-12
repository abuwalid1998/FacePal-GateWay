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

/** The customer's own FacePal limits (ADR-0043): decimal strings, passed on to the risk engine. */
data class CustomerLimits(val perPayment: String, val perDay: String, val currency: String)

/**
 * A registered device key (FPID vault, stage K). [accountRefs] are the FPID's account token references.
 * [refusal] says why a SUSPENDED device is refused (ADR-0043): FACEPAL_BLOCKED or REENROLMENT_REQUIRED.
 */
data class Device(
    val deviceId: String,
    val keyId: String,
    val tenantId: String,
    val fpid: String,
    val status: DeviceStatus,
    val publicKey: ECPublicKey,
    val accountRefs: Set<String>,
    val refusal: String? = null,
    val limits: CustomerLimits? = null,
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
        val rppgPulse: Boolean = true,
        val customerLimits: CustomerLimits? = null,
    ) : Verdict

    /**
     * [deviceId] is set only once the signature has proved the device (evidence checks), so the
     * risk engine can count failed face checks per device (FF-08). Never for earlier refusals.
     * [evidence]: an evidence refusal's record, once read (ADR-0040).
     */
    data class Refused(
        val code: String,
        val deviceId: String? = null,
        val evidence: LivenessEvidence? = null,
        val rppgPulse: Boolean? = null,
    ) : Verdict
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
    private val judge = EvidenceJudge(thresholds)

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
        if (device.status != DeviceStatus.ACTIVE) {
            // ADR-0043: a block or a re-enrolment request is named, but only to the device itself.
            if (device.status == DeviceStatus.SUSPENDED && device.refusal in NAMED_REFUSALS && jws.isSignedBy(device.publicKey)) {
                return refused(device.refusal!!)
            }
            return refused("DEVICE_REVOKED")
        }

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
        val judged =
            when (val e = judge.judge(livenessEvidence, payerTenantId, expectedSha256 = challenge.livenessEvidenceSha256)) {
                is EvidenceJudge.Result.Bad -> return Verdict.Refused(e.code, device.deviceId, e.evidence, e.rppgPulse)
                is EvidenceJudge.Result.Ok -> e
            }

        // Claimed last and atomically: two different approvals racing for one nonce, one wins.
        val earlier = replay.claim(challenge.nonce, digest, replayTtl)
        if (earlier != null && earlier != digest) return refused("REPLAY")
        return Verdict.Accepted(
            device.deviceId,
            device.keyId,
            device.fpid,
            challenge.sourceAccountRef,
            challenge.stepUp,
            judged.evidence,
            judged.rppgPulse,
            device.limits,
        )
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

    private fun refused(code: String) = Verdict.Refused(code)

    companion object {
        const val TYPE = "facepal-approval+jws"
        const val MALFORMED = "APPROVAL_MALFORMED"

        /** The FPID vault's reasons for a SUSPENDED device that the phone may hear (ADR-0043). */
        val NAMED_REFUSALS = setOf("FACEPAL_BLOCKED", "REENROLMENT_REQUIRED")

        /** Identifies one approval: a retry of the same bytes is the same approval, not a replay. */
        fun digest(approvalJws: String, livenessEvidence: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(approvalJws.toByteArray())
            md.update(0)
            md.update(livenessEvidence.toByteArray())
            return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest())
        }

        internal fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
