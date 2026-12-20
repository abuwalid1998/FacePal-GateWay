package example.facepal.sdk.core

import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FaceReader
import example.facepal.facereader.FailureReason
import example.facepal.facereader.LivenessEvidence
import java.io.IOException
import java.time.Instant

/** What the bank's app gets back from FacePal.approve (solution overview, script 2). */
sealed interface FacePalResult {
    /** FacePal accepted the signed approval; follow the payment for the bank's outcome. */
    data class Approved(val requestId: String, val paymentId: String, val status: String, val approvalJws: String) : FacePalResult

    /** FacePal or the phone refused; [code] maps to plain words (Messages). */
    data class Declined(val code: String) : FacePalResult

    /** FacePal cannot run for this payment: show the bank's standard confirmation. */
    data class Fallback(val reason: String, val requestId: String?) : FacePalResult

    /** The answer was lost on the way; the approval may or may not have arrived. Check the payment. */
    data class Pending(val requestId: String) : FacePalResult

    data object Cancelled : FacePalResult
}

/** What the customer sees before the face check: merchant, amount, account (customer journey B). */
data class PaymentSummary(
    val requestId: String,
    val merchantName: String,
    val merchantCity: String?,
    val money: Money,
    val orderReference: String?,
)

/** The bank's screens, or the SDK's own: blocking calls made off the main thread. */
interface ApprovalUi {
    /** Shows the payment and the accounts; returns the account to pay from, or null if the customer cancels. */
    fun confirm(summary: PaymentSummary, accounts: List<AccountLink>): AccountLink?

    /** A face check failed; true to try again. */
    fun retry(reason: FailureReason, attemptsLeft: Int): Boolean
}

/** How the payment reached the phone: a signed link (NFC, QR, push with link) or a bare request ID (push). */
sealed interface ApprovalStart {
    data class Link(val url: String) : ApprovalStart

    data class RequestId(val id: String) : ApprovalStart
}

/**
 * One approval, start to end. The device key signs only after the link checked out, the request
 * matched it, the customer confirmed, and the face check passed the bank's thresholds.
 */
class Approver(
    private val core: FacePalCore,
    private val reader: FaceReader,
    private val key: DeviceKey?,
    private val newIdempotencyKey: () -> String,
    private val clock: () -> Instant,
) {
    fun approve(start: ApprovalStart, ui: ApprovalUi, host: CaptureHost): FacePalResult {
        val startId = (start as? ApprovalStart.RequestId)?.id
        val available = when (val a = core.availability()) {
            is Availability.Available -> a
            is Availability.Unavailable -> return unavailable(a.reason.name, a.fallback, startId)
        }
        val thresholds = available.thresholds
        val deviceId = core.deviceId
        if (key == null || deviceId == null) return FacePalResult.Fallback("NOT_ENROLLED", startId)
        val proofs = DeviceProofs(key, core.tenantId, { clock().epochSecond })

        val link = (start as? ApprovalStart.Link)?.let {
            try {
                core.links().verify(it.url)
            } catch (e: LinkRefused) {
                return FacePalResult.Declined(e.code)
            }
        }
        val requestId = link?.requestId ?: startId!!
        val request = try {
            core.api.paymentRequest(requestId, proofs)
        } catch (e: FacePalProblem) {
            return FacePalResult.Declined(if (e.status == 410) "REQUEST_EXPIRED" else e.code)
        } catch (e: IOException) {
            return FacePalResult.Fallback("OFFLINE", requestId)
        } catch (e: IllegalArgumentException) {
            return FacePalResult.Declined("REQUEST_MISMATCH")
        }
        if (link != null && !request.matches(link)) return FacePalResult.Declined("REQUEST_MISMATCH")
        if (request.id != requestId) return FacePalResult.Declined("REQUEST_MISMATCH")
        if (request.status != "CREATED") return FacePalResult.Declined("REQUEST_NOT_PENDING")
        if (!clock().isBefore(request.expiresAt)) return FacePalResult.Declined("REQUEST_EXPIRED")

        val accounts = core.accounts
        if (accounts.isEmpty()) return FacePalResult.Fallback("NOT_ENROLLED", requestId)
        val summary = PaymentSummary(request.id, request.merchantName, request.merchantCity, request.money, request.orderReference)
        val account = ui.confirm(summary, accounts) ?: return FacePalResult.Cancelled
        if (account !in accounts) return FacePalResult.Declined("ACCOUNT_UNKNOWN")

        var attemptsLeft = MAX_ATTEMPTS
        var evidence: LivenessEvidence? = null
        while (evidence == null) {
            attemptsLeft--
            val reason = when (val r = reader.verify(host, request.stepUpRequired)) {
                is FaceCheckResult.Passed -> {
                    val e = r.evidence
                    if (thresholds.passes(e.match, e.liveness, e.rppg, e.deepfake)) {
                        evidence = e
                        continue
                    }
                    FailureReason.NO_MATCH
                }
                is FaceCheckResult.Failed -> r.reason
                is FaceCheckResult.Unavailable -> return FacePalResult.Fallback("FACE_CHECK_UNAVAILABLE", requestId)
                FaceCheckResult.Cancelled -> return FacePalResult.Cancelled
            }
            if (attemptsLeft == 0) return FacePalResult.Fallback("FACE_CHECK_FAILED", requestId)
            if (!ui.retry(reason, attemptsLeft)) return FacePalResult.Cancelled
            if (!clock().isBefore(request.expiresAt)) return FacePalResult.Declined("REQUEST_EXPIRED")
        }

        val record = EvidenceRecord.of(checkNotNull(evidence), "passed", core.deviceFacts, core.sdkVersion, available.settingsVersion)
        val payload = Challenge.payload(request, account.reference, deviceId, key.keyId, record, clock(), request.stepUpRequired)
        val approval = Jws.sign(Challenge.TYPE, payload, key)
        val idem = newIdempotencyKey()
        repeat(SUBMIT_TRIES) { attempt ->
            try {
                val accepted = core.api.submitApproval(requestId, approval, record, idem, proofs)
                return FacePalResult.Approved(requestId, accepted.paymentId, accepted.status, approval)
            } catch (e: FacePalProblem) {
                return FacePalResult.Declined(e.code)
            } catch (e: IOException) {
                if (attempt == SUBMIT_TRIES - 1) return FacePalResult.Pending(requestId)
                Thread.sleep(300L * (attempt + 1))
            }
        }
        return FacePalResult.Pending(requestId)
    }

    private fun unavailable(reason: String, fallback: SdkSettings.Fallback, requestId: String?) = when (fallback) {
        SdkSettings.Fallback.BANK_CONFIRMATION -> FacePalResult.Fallback(reason, requestId)
        SdkSettings.Fallback.NONE -> FacePalResult.Declined("FACEPAL_UNAVAILABLE")
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        private const val SUBMIT_TRIES = 3
    }
}
