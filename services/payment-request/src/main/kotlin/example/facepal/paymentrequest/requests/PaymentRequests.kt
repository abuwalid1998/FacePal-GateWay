package example.facepal.paymentrequest.requests

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.AccountFingerprint
import example.facepal.common.Ids
import example.facepal.common.Money
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.ProblemHandler
import example.facepal.kit.TraceHolder
import example.facepal.paymentrequest.engine.ApprovalProof
import example.facepal.paymentrequest.engine.Handoff
import example.facepal.paymentrequest.engine.RiskVerdict
import example.facepal.paymentrequest.engine.TransactionEngine
import example.facepal.paymentrequest.links.LinkSigner
import example.facepal.paymentrequest.links.QrPayloadFormat
import example.facepal.paymentrequest.merchants.MerchantDirectory
import example.facepal.paymentrequest.risk.FaceCheckContext
import example.facepal.paymentrequest.risk.FaceCheckFailure
import example.facepal.paymentrequest.risk.RiskAssessment
import example.facepal.paymentrequest.risk.RiskEngine
import example.facepal.paymentrequest.risk.RiskRequest
import example.facepal.paymentrequest.trust.RequestSnapshot
import example.facepal.paymentrequest.trust.TrustEngine
import example.facepal.paymentrequest.trust.VerificationRequest
import example.facepal.paymentrequest.trust.VerificationResult
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

data class CreateRequest(
    val merchantId: String,
    val terminalId: String,
    val amount: String,
    val currency: String,
    val orderReference: String? = null,
    val channel: String? = null,
    val payerAlias: String? = null,
)

data class ApprovalSubmission(val approvalJws: String, val livenessEvidence: String)

data class Row(
    val id: String,
    val paymentId: String,
    val tenantId: String,
    val status: String,
    val merchantId: String,
    val merchantName: String,
    val merchantCity: String?,
    val categoryCode: String?,
    val terminalId: String,
    val amount: String,
    val currency: String,
    val orderReference: String?,
    val channel: String?,
    val nonce: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val linkUrl: String,
    val linkJws: String,
    val stepUpRequired: Boolean,
    val reasonCode: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/**
 * Payment requests (design 4.8): created by a POS or merchant for 120 seconds, read by the
 * customer's phone, approved once through the trust engine. Every write goes through
 * [IdempotentResponses]: its state change, its events and its answer commit together.
 */
class PaymentRequests(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val links: LinkSigner,
    private val qr: QrPayloadFormat,
    private val merchants: MerchantDirectory,
    private val trust: TrustEngine,
    private val engine: TransactionEngine,
    private val risk: RiskEngine,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val validity: Duration = Duration.ofSeconds(120),
) {
    private val log = LoggerFactory.getLogger(PaymentRequests::class.java)

    fun create(tenantId: String, key: String, body: CreateRequest, fingerprint: String): StoredResponse =
        idempotency.execute("create", key, tenantId, fingerprint) {
            Money.of(body.amount, body.currency) // decimal string and ISO 4217, or 400
            if (body.amount == "0.00") throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "AMOUNT_INVALID", "amount must be above zero")
            val merchant =
                merchants.find(body.merchantId) ?: throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "MERCHANT_UNKNOWN", "unknown merchant")
            if (merchant.tenantId !=
                tenantId
            ) {
                throw ApiProblem(HttpStatus.FORBIDDEN, "MERCHANT_NOT_IN_TENANT", "the merchant banks elsewhere")
            }
            if (body.terminalId !in
                merchant.terminals
            ) {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TERMINAL_UNKNOWN", "unknown terminal")
            }

            // Milliseconds: the phone signs issued_at exactly as returned, and the database keeps it exactly.
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            val ulid = Ids.ulid(now)
            val id = "rq_$ulid"
            val expires = now.plus(validity)
            val link = links.sign(id, tenantId, merchant.id, body.terminalId, body.amount, body.currency, now, expires)
            jdbc
                .sql(
                    """
                    INSERT INTO payment_requests (id, payment_id, tenant_id, status, merchant_id, merchant_name,
                      merchant_city, category_code, terminal_id, amount, currency, order_reference, channel, nonce,
                      issued_at, expires_at, link_url, link_jws, created_at, updated_at)
                    VALUES (:id, :pay, :tenant, 'CREATED', :mid, :mname, :mcity, :mcc, :terminal, :amount, :currency,
                      :order, :channel, :nonce, :issued, :expires, :url, :jws, :issued, :issued)
                    """.trimIndent(),
                ).param("id", id)
                .param("pay", "pay_$ulid")
                .param("tenant", tenantId)
                .param("mid", merchant.id)
                .param("mname", merchant.name)
                .param("mcity", merchant.city)
                .param("mcc", merchant.categoryCode)
                .param("terminal", body.terminalId)
                .param("amount", body.amount)
                .param("currency", body.currency)
                .param("order", body.orderReference)
                .param("channel", body.channel)
                .param("nonce", Ids.nonce())
                .param("issued", Timestamp.from(now))
                .param("expires", Timestamp.from(expires))
                .param("url", link.url)
                .param("jws", link.jws)
                .update()
            val row = load(id, lock = false)!!
            paymentEvent(row, "PAYMENT_CREATED")
            StoredResponse(201, mapper.writeValueAsString(Views.request(row, qr)))
        }

    /** What the phone shows and signs. Readable from any bank's cell: the signed link is the capability. */
    fun forPayer(id: String): Map<String, Any?> {
        val row = load(id, lock = false) ?: throw notFound()
        if (effectiveStatus(row) == "EXPIRED") throw ApiProblem(HttpStatus.GONE, "EXPIRED", "the payment request has expired")
        return Views.payer(row)
    }

    fun cancel(tenantId: String, id: String, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("cancel:$id", key, tenantId, fingerprint) {
            val row = load(id, lock = true)?.takeIf { it.tenantId == tenantId } ?: throw notFound()
            val current = expireIfDue(row)
            when (current.status) {
                "CANCELLED" -> StoredResponse(200, mapper.writeValueAsString(Views.payment(current)))
                "CREATED" -> {
                    val cancelled = setStatus(current, "CANCELLED", reason = "CANCELLED_BY_MERCHANT")
                    paymentEvent(cancelled, "PAYMENT_CANCELLED")
                    StoredResponse(200, mapper.writeValueAsString(Views.payment(cancelled)))
                }
                else -> throw ApiProblem(HttpStatus.CONFLICT, "REQUEST_NOT_PENDING", "the request is ${current.status.lowercase()}")
            }
        }

    /**
     * The phone's signed approval. The request row stays locked while the trust engine and then
     * the risk engine answer, so two approvals for one request are decided one after the other.
     * Rules and model decide only once the approval is proven (ADR-0024): approve, ask for a
     * second look, hold for the bank, or decline.
     */
    fun approve(payerTenantId: String, id: String, key: String, body: ApprovalSubmission, fingerprint: String): StoredResponse =
        idempotency.execute("approval:$id", key, payerTenantId, fingerprint) {
            val row = load(id, lock = true) ?: throw notFound()
            val snapshot =
                RequestSnapshot(
                    row.id,
                    row.tenantId,
                    row.status,
                    row.amount,
                    row.currency,
                    row.merchantId,
                    row.merchantName,
                    row.terminalId,
                    row.nonce,
                    row.issuedAt,
                    row.stepUpRequired,
                )
            val verdict = trust.verify(
                "approval-$id-$key",
                VerificationRequest(payerTenantId, snapshot, body.approvalJws, body.livenessEvidence),
            )
            if (!verdict.accepted) {
                val code = verdict.code ?: "APPROVAL_REFUSED"
                reportFailedCheck(row, payerTenantId, verdict, code, key)
                return@execute refused(row, payerTenantId, code)
            }
            val assessment = risk.score("risk-$id-$key", riskRequest(row, payerTenantId, verdict))
            when (assessment.action) {
                "APPROVE", "HOLD" -> authorised(row, payerTenantId, verdict, assessment, body)
                "STEP_UP" -> stepUp(row, payerTenantId, verdict)
                "DECLINE" -> declined(row, payerTenantId, verdict, assessment, body)
                else -> error("unknown risk action")
            }
        }

    private fun riskRequest(row: Row, payerTenantId: String, v: VerificationResult): RiskRequest {
        val fc = v.faceCheck ?: error("an accepted approval carries its face check scores")
        return RiskRequest(
            paymentId = row.paymentId,
            tenantId = payerTenantId,
            merchantId = row.merchantId,
            amount = row.amount,
            currency = row.currency,
            channel = row.channel ?: "pos_nfc_qr",
            fpid = v.fpid ?: error("an accepted approval names the FPID"),
            deviceId = v.deviceId ?: error("an accepted approval names the device"),
            // What the phone signed and the trust engine checked, not what this row asked for.
            stepUp = v.stepUp ?: false,
            faceCheck = FaceCheckContext.of(fc),
            customerLimits = v.customerLimits,
            accountFingerprint = v.sourceAccountRef?.let { AccountFingerprint.of(payerTenantId, it) },
        )
    }

    /**
     * A refused face or device check counts against the device (FF-08), but only when the trust
     * engine names it: that is, once the signature has proved which device it was. Best effort:
     * the phone gets its answer even if the risk engine does not.
     */
    private fun reportFailedCheck(row: Row, payerTenantId: String, v: VerificationResult, code: String, key: String) {
        val deviceId = v.deviceId ?: return
        try {
            risk.recordFaceCheckFailure(
                "fc-${row.id}-$key",
                FaceCheckFailure(payerTenantId, deviceId, row.paymentId, code, v.faceCheck?.let { FaceCheckContext.of(it) }),
            )
        } catch (e: Exception) {
            log.warn("failed face check not reported payment_id={} error={}", row.paymentId, e.javaClass.simpleName)
        }
    }

    /**
     * Medium band: the customer looks again and the phone signs `step_up`. The trust engine has
     * claimed this request's nonce, so the second approval signs a new one.
     */
    private fun stepUp(row: Row, payerTenantId: String, v: VerificationResult): StoredResponse {
        // The risk engine approves a Medium step-up; asking twice would loop the customer.
        check(v.stepUp != true) { "the risk engine asked for a second step-up" }
        jdbc
            .sql("UPDATE payment_requests SET step_up_required = TRUE, nonce = :nonce, updated_at = :now WHERE id = :id")
            .param("nonce", Ids.nonce())
            .param("now", Timestamp.from(clock.instant()))
            .param("id", row.id)
            .update()
        approvalEvent(row, payerTenantId, "APPROVAL_REFUSED", deviceId = v.deviceId, refusal = STEP_UP)
        return problem(STEP_UP)
    }

    /** Critical, a limit or a blocked device. The engine records the decline; the bank is never asked. */
    private fun declined(
        row: Row,
        payerTenantId: String,
        v: VerificationResult,
        a: RiskAssessment,
        s: ApprovalSubmission,
    ): StoredResponse {
        val code = a.declineCode ?: error("a declined assessment names its code")
        engine.handOver(handoff(row, payerTenantId, v, a, s))
        jdbc
            .sql(
                """
                UPDATE payment_requests SET status = 'DECLINED', reason_code = :code, payer_tenant_id = :payer, device_id = :device,
                       updated_at = :now
                WHERE id = :id
                """.trimIndent(),
            )
            .param("code", code)
            .param("payer", payerTenantId)
            .param("device", v.deviceId)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", row.id)
            .update()
        approvalEvent(row, payerTenantId, "APPROVAL_REFUSED", deviceId = v.deviceId, refusal = code)
        return problem(code)
    }

    private fun handoff(row: Row, payerTenantId: String, v: VerificationResult, a: RiskAssessment, s: ApprovalSubmission) = Handoff(
        paymentId = row.paymentId,
        requestId = row.id,
        payerTenantId = payerTenantId,
        merchantTenantId = row.tenantId,
        merchantId = row.merchantId,
        terminalId = row.terminalId,
        orderReference = row.orderReference,
        channel = row.channel,
        amount = row.amount,
        currency = row.currency,
        sourceAccountRef = v.sourceAccountRef ?: error("an accepted approval names the account"),
        deviceId = v.deviceId,
        stepUpConfirmed = v.stepUp ?: false,
        risk = RiskVerdict(a.score, a.band, a.action, a.modelVersion, a.holdUntil, a.declineCode),
        approval = ApprovalProof(s.approvalJws, v.faceCheck?.attestation ?: "not_available"),
    )

    private fun authorised(
        row: Row,
        payerTenantId: String,
        v: VerificationResult,
        a: RiskAssessment,
        s: ApprovalSubmission,
    ): StoredResponse {
        // The engine takes the payment first; if it cannot, this transaction rolls back and the
        // approval is not recorded (ADR-0016).
        engine.handOver(handoff(row, payerTenantId, v, a, s))
        jdbc
            .sql(
                """
                UPDATE payment_requests SET status = :status, payer_tenant_id = :payer, device_id = :device, updated_at = :now
                WHERE id = :id
                """.trimIndent(),
            )
            // High band: the engine holds the payment for the payer's bank.
            .param("status", if (a.action == "HOLD") "HELD" else "AUTHORISED")
            .param("payer", payerTenantId)
            .param("device", v.deviceId)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", row.id)
            .update()
        val updated = load(row.id, lock = false)!!
        approvalEvent(updated, payerTenantId, "APPROVAL_SIGNED", deviceId = v.deviceId, keyId = v.keyId)
        v.faceCheck?.let { fc ->
            event(
                "facepal.face_check.v1",
                payerTenantId,
                v.deviceId ?: row.paymentId,
                "FACE_CHECK_COMPLETED",
                base(payerTenantId, "FACE_CHECK_COMPLETED", row) +
                    mapOf(
                        "device_id" to v.deviceId,
                        "result" to "PASSED",
                        "match_score" to fc.match.toDouble(),
                        "liveness_score" to fc.liveness.toDouble(),
                        "rppg_score" to fc.rppg.toDouble(),
                        "deepfake_score" to fc.deepfake.toDouble(),
                        "camera_integrity" to "real",
                        "attestation" to "passed",
                        "sdk_version" to fc.sdkVersion,
                        "settings_version" to fc.settingsVersion,
                        "model_version" to fc.modelVersion,
                    ),
            )
        }
        return StoredResponse(202, mapper.writeValueAsString(Views.payment(updated)))
    }

    private fun refused(row: Row, payerTenantId: String, code: String): StoredResponse {
        approvalEvent(row, payerTenantId, "APPROVAL_REFUSED", refusal = code)
        if (code == "EXPIRED") expireIfDue(row)
        return problem(code)
    }

    private fun problem(code: String): StoredResponse {
        val status = refusalStatus(code)
        val problem = ProblemHandler.problem(status, code, Views.refusalDetail(code)).body
        return StoredResponse(status.value(), mapper.writeValueAsString(problem))
    }

    private fun effectiveStatus(row: Row) = if (row.status == "CREATED" && clock.instant().isAfter(row.expiresAt)) "EXPIRED" else row.status

    private fun expireIfDue(row: Row): Row {
        if (effectiveStatus(row) != "EXPIRED" || row.status == "EXPIRED") return row
        val expired = setStatus(row, "EXPIRED", reason = "EXPIRED")
        paymentEvent(expired, "PAYMENT_EXPIRED")
        return expired
    }

    private fun setStatus(row: Row, status: String, reason: String?): Row {
        jdbc
            .sql("UPDATE payment_requests SET status = :status, reason_code = :reason, updated_at = :now WHERE id = :id")
            .param("status", status)
            .param("reason", reason)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", row.id)
            .update()
        return load(row.id, lock = false)!!
    }

    private fun load(id: String, lock: Boolean): Row? {
        if (!ID.matches(id)) return null
        return jdbc
            .sql("SELECT * FROM payment_requests WHERE id = :id" + if (lock) " FOR UPDATE" else "")
            .param("id", id)
            .query { rs, _ -> map(rs) }
            .optional()
            .orElse(null)
    }

    private fun base(tenantId: String, type: String, row: Row) = mapOf(
        "id" to Ids.new("evt"),
        "occurred_at" to clock.millis(),
        "tenant_id" to tenantId,
        "traceparent" to TraceHolder.get(),
        "type" to type,
        "payment_id" to row.paymentId,
        "station" to "gateway",
        "amount" to row.amount,
        "currency" to row.currency,
    )

    private fun paymentEvent(row: Row, type: String) = event(
        "facepal.payment.v1",
        row.tenantId,
        row.paymentId,
        type,
        base(row.tenantId, type, row) +
            mapOf(
                "request_id" to row.id,
                "status" to row.status,
                "merchant_id" to row.merchantId,
                "terminal_id" to row.terminalId,
                "channel" to row.channel,
                "reason_code" to row.reasonCode,
            ),
    )

    private fun approvalEvent(
        row: Row,
        payerTenantId: String,
        type: String,
        deviceId: String? = null,
        keyId: String? = null,
        refusal: String? = null,
    ) = event(
        "facepal.approval.v1",
        payerTenantId,
        row.paymentId,
        type,
        base(payerTenantId, type, row) + mapOf("device_id" to deviceId, "key_id" to keyId, "refusal_code" to refusal),
    )

    // No account reference, nonce, signature or face data in any event (contracts/events/README.md).
    private fun event(topic: String, tenantId: String, aggregateId: String, type: String, payload: Map<String, Any?>) {
        outbox.write(OutboxEvent(topic, tenantId, aggregateId, type, mapper.writeValueAsString(payload), TraceHolder.get()))
    }

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND", "no such payment request")

    companion object {
        private val ID = Regex("^rq_[0-9A-HJKMNP-TV-Z]{26}$")
        private const val STEP_UP = "STEP_UP_REQUIRED"

        fun refusalStatus(code: String): HttpStatus = when {
            code == "APPROVAL_MALFORMED" || code == "EVIDENCE_MALFORMED" -> HttpStatus.BAD_REQUEST
            code == "REQUEST_NOT_PENDING" || code == "REPLAY" -> HttpStatus.CONFLICT
            code == "EXPIRED" -> HttpStatus.GONE
            else -> HttpStatus.FORBIDDEN
        }

        private fun map(rs: ResultSet) = Row(
            id = rs.getString("id"),
            paymentId = rs.getString("payment_id"),
            tenantId = rs.getString("tenant_id"),
            status = rs.getString("status"),
            merchantId = rs.getString("merchant_id"),
            merchantName = rs.getString("merchant_name"),
            merchantCity = rs.getString("merchant_city"),
            categoryCode = rs.getString("category_code"),
            terminalId = rs.getString("terminal_id"),
            amount = rs.getString("amount"),
            currency = rs.getString("currency"),
            orderReference = rs.getString("order_reference"),
            channel = rs.getString("channel"),
            nonce = rs.getString("nonce"),
            issuedAt = rs.getTimestamp("issued_at").toInstant(),
            expiresAt = rs.getTimestamp("expires_at").toInstant(),
            linkUrl = rs.getString("link_url"),
            linkJws = rs.getString("link_jws"),
            stepUpRequired = rs.getBoolean("step_up_required"),
            reasonCode = rs.getString("reason_code"),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
        )
    }
}
