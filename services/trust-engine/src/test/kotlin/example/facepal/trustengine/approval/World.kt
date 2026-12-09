package example.facepal.trustengine.approval

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.EcJwsSigner
import example.facepal.crypto.TestKeys
import java.math.BigDecimal
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

class MutableClock(var now: Instant) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now

    fun advance(d: Duration) {
        now = now.plus(d)
    }
}

class InMemoryReplayStore : ReplayStore {
    val used = ConcurrentHashMap<String, String>()

    override fun holder(nonce: String) = used[nonce]

    override fun claim(nonce: String, approvalDigest: String, ttl: Duration): String? = used.putIfAbsent(nonce, approvalDigest)
}

/**
 * A customer of Sandbox Bank A paying a merchant of Sandbox Bank B: the device key is generated
 * at test time, the request is what the payment request service stored.
 */
class World {
    val mapper = ObjectMapper()
    val clock = MutableClock(Instant.parse("2026-12-09T17:42:05Z"))
    val deviceKeys = TestKeys.p256()
    val signer: EcJwsSigner = TestKeys.signer("key-dev-1", deviceKeys)
    val device =
        Device(
            deviceId = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B",
            keyId = "key-dev-1",
            tenantId = "sbka",
            fpid = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0C",
            status = DeviceStatus.ACTIVE,
            publicKey = deviceKeys.public as ECPublicKey,
            accountRefs = setOf("acct_tok_A1", "acct_tok_A2"),
        )
    val devices = ConcurrentHashMap(mapOf(device.keyId to device))
    val replay = InMemoryReplayStore()
    val thresholds = Thresholds(BigDecimal("0.90"), BigDecimal("0.90"), BigDecimal("0.60"), BigDecimal("0.10"))
    var request =
        StoredRequest(
            id = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A",
            tenantId = "sbkb",
            status = "CREATED",
            amount = "87.50",
            currency = "ILS",
            merchantId = "mer_002",
            merchantName = "Sandbox Pharmacy Nablus",
            terminalId = "term_002_01",
            nonce = "q3Xv9bT2mL8nR4kP0sW7yA",
            issuedAt = Instant.parse("2026-12-09T17:41:55Z"),
        )
    val verifier = ApprovalVerifier({ devices[it] }, replay, { thresholds }, clock)

    fun evidenceRecord(): MutableMap<String, Any?> = linkedMapOf(
        "check_id" to "fc_01JF8Q2K9D4X7M5N3P2R6S8T0D",
        "scores" to linkedMapOf("match" to 0.97, "liveness" to 0.99, "rppg" to 0.81, "deepfake" to 0.02),
        "camera_integrity" to "real",
        "attestation" to "passed",
        "model_version" to "facereader-2026.11",
        "sdk_version" to "1.0.0",
        "device" to linkedMapOf("model" to "Pixel 9", "os_version" to "15", "rooted" to false),
        "durations_ms" to linkedMapOf("capture" to 400, "match" to 120, "signing" to 30),
    )

    fun encode(record: Map<String, Any?>): String = Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(record))

    fun sha256(encoded: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(Base64.getUrlDecoder().decode(encoded)),
    )

    /** The challenge the phone signs, built from the stored request: every field correct. */
    fun challenge(evidence: String): MutableMap<String, Any?> = linkedMapOf(
        "ver" to 1,
        "request_id" to request.id,
        "tenant_id" to request.tenantId,
        "amount" to request.amount,
        "currency" to request.currency,
        "merchant_id" to request.merchantId,
        "merchant_name" to request.merchantName,
        "terminal_id" to request.terminalId,
        "source_account_ref" to "acct_tok_A1",
        "nonce" to request.nonce,
        "issued_at" to request.issuedAt.toString(),
        "signed_at" to clock.instant().minusSeconds(1).toString(),
        "device_id" to device.deviceId,
        "key_id" to device.keyId,
        "liveness_evidence_sha256" to sha256(evidence),
    )

    fun sign(challenge: Map<String, Any?>, with: EcJwsSigner = signer): String =
        with.sign(ApprovalVerifier.TYPE, mapper.writeValueAsString(challenge))

    /** Signs [change] applied to a correct challenge and runs the trust engine on it. */
    fun approve(evidence: String = encode(evidenceRecord()), change: (MutableMap<String, Any?>) -> Unit = {}): Pair<Verdict, String> {
        val c = challenge(evidence).also(change)
        val jws = sign(c)
        return verifier.verify("sbka", request, jws, evidence) to jws
    }
}
