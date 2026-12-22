package example.facepal.fpidvault.enrolment

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import example.facepal.common.Ids
import example.facepal.common.Money
import example.facepal.crypto.FieldCipher
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.cards.Cards
import example.facepal.fpidvault.customers.LimitCeiling
import example.facepal.fpidvault.tenants.Tenant
import example.facepal.fpidvault.tenants.TenantDirectory
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

/**
 * A device as the trust engine needs it, with the FPID's account references decrypted.
 * A block or a re-enrolment request (ADR-0043) makes an active device SUSPENDED, which every
 * trust engine refuses, and names why in [refusal] (FACEPAL_BLOCKED or REENROLMENT_REQUIRED).
 * [limits] are the customer's own, for the risk engine.
 */
data class DeviceLookup(
    val deviceId: String,
    val keyId: String,
    val tenantId: String,
    val fpid: String,
    val status: String,
    val publicJwk: Map<String, Any>,
    val accountRefs: List<String>,
    val refusal: String? = null,
    val limits: Map<String, String>? = null,
)

data class DeviceKey(val deviceId: String, val keyId: String, val tenantId: String, val status: String, val publicJwk: Map<String, Any>)

/**
 * The FPID vault's writes (design 4.9, ADR-0015): enrolment, device revocation and switch-off.
 * Reference fields go through [FieldCipher] before they reach SQL; events and logs carry IDs only.
 * Enrolment and revocation run inside [IdempotentResponses], so a repeat gets the first answer.
 */
class Enrolments(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val tenants: TenantDirectory,
    private val cipher: FieldCipher,
    private val attestation: AttestationVerifier,
    private val evidence: EvidenceChecker,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val cards: Cards,
    private val limits: LimitCeiling,
) {
    private val log = LoggerFactory.getLogger(Enrolments::class.java)

    fun enrol(tenantId: String, key: String, body: CreateEnrolment, fingerprint: String): StoredResponse {
        val tenant = activeTenant(tenantId)
        if (!body.idplusVerified) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "IDENTITY_NOT_VERIFIED", "the bank must confirm the customer's iDplus identity")
        }
        val jwk = publicKey(body.device.publicKey)
        val keyId = jwk.computeThumbprint().toString()
        if (body.device.publicKey.kid != null && body.device.publicKey.kid != keyId) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "PUBLIC_KEY_INVALID", "kid must be the key's RFC 7638 thumbprint")
        }
        if (body.device.keyStorage == "software_sandbox" && !tenant.synthetic) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "KEY_STORAGE_NOT_ALLOWED", "software keys are for sandbox banks only")
        }
        return idempotency.execute("enrolment", key, tenantId, fingerprint) {
            val currency = body.limits.currency
            limits.refuseAbove(tenantId, Money.of(body.limits.perPayment, currency), Money.of(body.limits.perDay, currency))
            val attested =
                when (val a = attestation.verify(body.device.attestation.type, body.device.attestation.token, keyId, tenant)) {
                    is AttestationResult.Refused -> throw ApiProblem(HttpStatus.FORBIDDEN, a.code, a.detail)
                    is AttestationResult.Passed -> a
                }
            val expectedPlatform = PLATFORM_OF_ATTESTATION[attested.type]
            if (expectedPlatform != null && expectedPlatform != body.device.platform) {
                throw ApiProblem(
                    HttpStatus.FORBIDDEN,
                    "ATTESTATION_FAILED",
                    "${attested.type} attestation cannot vouch for a ${body.device.platform} device",
                )
            }
            if (attested.keyStorage != null && body.device.keyStorage != null && body.device.keyStorage != attested.keyStorage) {
                throw ApiProblem(
                    HttpStatus.FORBIDDEN,
                    "KEY_STORAGE_MISMATCH",
                    "the attestation shows the key in ${attested.keyStorage}, not ${body.device.keyStorage}",
                )
            }
            // What the attestation proved, not what the phone declared, is what the record keeps.
            val storage = attested.keyStorage ?: body.device.keyStorage
            val face =
                try {
                    evidence.check(tenantId, body.livenessEvidence)
                } catch (e: EvidenceUnavailable) {
                    throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "TRUST_ENGINE_UNAVAILABLE", "try again shortly")
                }
            if (!face.accepted) {
                throw ApiProblem(
                    HttpStatus.FORBIDDEN,
                    face.code ?: "EVIDENCE_REFUSED",
                    "the enrolment face scan did not pass",
                )
            }
            if (deviceIdByKey(keyId) != null) {
                throw ApiProblem(HttpStatus.CONFLICT, "DEVICE_ALREADY_ENROLLED", "this device key is already enrolled")
            }
            try {
                record(tenant, keyId, jwk, body, storage)
            } catch (e: DuplicateKeyException) {
                // Two enrolments for one customer or key at once: the second loses.
                throw ApiProblem(HttpStatus.CONFLICT, "ENROLMENT_CONFLICT", "a concurrent enrolment won; retry with the FPID")
            }
        }
    }

    private fun record(tenant: Tenant, keyId: String, jwk: ECKey, body: CreateEnrolment, storage: String?): StoredResponse {
        val now = clock.instant()
        val customerHmac = cipher.hmac("customer\u0000${tenant.id}\u0000${body.customerRef}")
        val fpid =
            if (body.fpid == null) {
                if (fpidByCustomer(tenant.id, customerHmac) != null) {
                    throw ApiProblem(HttpStatus.CONFLICT, "FPID_EXISTS", "this customer already has an FPID; send it to add a device")
                }
                newFpid(tenant.id, body, customerHmac, now)
            } else {
                extendFpid(tenant.id, body, customerHmac, now)
            }
        val context = "${tenant.id}/$fpid"
        body.accounts.forEachIndexed { i, a ->
            jdbc
                .sql(
                    """
                    INSERT INTO accounts (id, fpid, tenant_id, type, reference_enc, label, is_default, created_at)
                    VALUES (:id, :fpid, :tenant, :type, :ref, :label, :def, :now)
                    """.trimIndent(),
                ).param("id", Ids.new("acc", now))
                .param("fpid", fpid)
                .param("tenant", tenant.id)
                .param("type", a.type)
                .param("ref", cipher.encrypt(a.reference, context))
                .param("label", a.label)
                .param("def", a.default ?: (i == 0 && body.accounts.none { it.default == true }))
                .param("now", Timestamp.from(now))
                .update()
        }
        val deviceId = Ids.new("dev", now)
        val d = body.device
        jdbc
            .sql(
                """
                INSERT INTO devices (id, key_id, fpid, tenant_id, status, platform, model, os_version, sdk_version, key_storage,
                                     public_jwk, attestation_type, attestation_sha256, created_at)
                VALUES (:id, :kid, :fpid, :tenant, 'ACTIVE', :platform, :model, :os, :sdk, :storage, :jwk, :att, :attsha, :now)
                """.trimIndent(),
            ).param("id", deviceId)
            .param("kid", keyId)
            .param("fpid", fpid)
            .param("tenant", tenant.id)
            .param("platform", d.platform)
            .param("model", d.model)
            .param("os", d.osVersion)
            .param("sdk", d.sdkVersion)
            .param("storage", storage)
            .param("jwk", jwk.toPublicJWK().toJSONString())
            .param("att", d.attestation.type)
            .param("attsha", sha256(d.attestation.token))
            .param("now", Timestamp.from(now))
            .update()
        jdbc
            .sql(
                """
                INSERT INTO consents (id, fpid, tenant_id, device_id, accepted_at, wording_version, app_version)
                VALUES (:id, :fpid, :tenant, :device, :at, :wording, :app)
                """.trimIndent(),
            ).param("id", Ids.new("cns", now))
            .param("fpid", fpid)
            .param("tenant", tenant.id)
            .param("device", deviceId)
            .param("at", Timestamp.from(Instant.parse(body.consent.acceptedAt)))
            .param("wording", body.consent.wordingVersion)
            .param("app", body.consent.appVersion)
            .update()
        event(
            tenant.id,
            fpid,
            "DEVICE_ENROLLED",
            mapOf(
                "device_id" to deviceId,
                "key_id" to keyId,
                "platform" to d.platform,
                "key_storage" to storage,
                "attestation" to d.attestation.type,
            ),
        )
        log.info("enrolled tenant={} fpid={} device={} platform={}", tenant.id, fpid, deviceId, d.platform)
        val view =
            mapOf(
                "fpid" to fpid,
                "device" to mapOf("id" to deviceId, "key_id" to keyId, "status" to "ACTIVE", "platform" to d.platform),
                "status" to "READY",
            )
        return StoredResponse(201, mapper.writeValueAsString(view))
    }

    private fun newFpid(tenantId: String, body: CreateEnrolment, customerHmac: String, now: Instant): String {
        val fpid = randomFpid()
        jdbc
            .sql(
                """
                INSERT INTO fpids (id, tenant_id, status, customer_ref_enc, customer_ref_hmac, per_payment, per_day, limit_currency,
                                   idplus_verified_at, created_at, updated_at)
                VALUES (:id, :tenant, 'ACTIVE', :ref, :hmac, :pp, :pd, :cur, :now, :now, :now)
                """.trimIndent(),
            ).param("id", fpid)
            .param("tenant", tenantId)
            .param("ref", cipher.encrypt(body.customerRef, "$tenantId/$fpid"))
            .param("hmac", customerHmac)
            .param("pp", body.limits.perPayment)
            .param("pd", body.limits.perDay)
            .param("cur", body.limits.currency)
            .param("now", Timestamp.from(now))
            .update()
        return fpid
    }

    /** Another device for an existing FPID: the bank's accounts and limits replace the old ones. */
    private fun extendFpid(tenantId: String, body: CreateEnrolment, customerHmac: String, now: Instant): String {
        val fpid = body.fpid!!
        val row =
            jdbc
                .sql("SELECT status, customer_ref_hmac FROM fpids WHERE id = :id AND tenant_id = :tenant FOR UPDATE")
                .param("id", fpid)
                .param("tenant", tenantId)
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .optional()
                .orElse(null)
        if (row == null || row.first != "ACTIVE") throw fpidNotFound()
        if (!MessageDigest.isEqual(row.second.toByteArray(), customerHmac.toByteArray())) {
            throw ApiProblem(HttpStatus.CONFLICT, "FPID_CUSTOMER_MISMATCH", "the FPID belongs to another customer")
        }
        // Linked cards stay: they are not the bank's enrolment accounts (ADR-0025).
        jdbc.sql("DELETE FROM accounts WHERE fpid = :id AND type <> 'network_token'").param("id", fpid).update()
        if (body.accounts.any { it.default == true }) {
            jdbc.sql("UPDATE accounts SET is_default = false WHERE fpid = :id").param("id", fpid).update()
        }
        jdbc
            .sql(
                """
                UPDATE fpids SET per_payment = :pp, per_day = :pd, limit_currency = :cur, idplus_verified_at = :now, updated_at = :now
                WHERE id = :id
                """.trimIndent(),
            ).param("pp", body.limits.perPayment)
            .param("pd", body.limits.perDay)
            .param("cur", body.limits.currency)
            .param("now", Timestamp.from(now))
            .param("id", fpid)
            .update()
        return fpid
    }

    /** Revokes a device of the caller's bank. Its next approval fails: the trust engine reads it uncached. */
    fun revoke(tenantId: String, deviceId: String, key: String, body: Revocation, fingerprint: String): StoredResponse {
        if (!Validation.DEVICE_ID.matches(deviceId)) throw deviceNotFound()
        return idempotency.execute("revocation:$deviceId", key, tenantId, fingerprint) {
            val d = device(deviceId, tenantId, lock = true) ?: throw deviceNotFound()
            if (d.status != "REVOKED") {
                val now = clock.instant()
                jdbc
                    .sql("UPDATE devices SET status = 'REVOKED', revoked_at = :now, revoke_reason = :reason WHERE id = :id")
                    .param("now", Timestamp.from(now))
                    .param("reason", body.reason)
                    .param("id", deviceId)
                    .update()
                event(tenantId, d.fpid, "DEVICE_REVOKED", mapOf("device_id" to deviceId, "key_id" to d.keyId, "reason" to body.reason))
                log.info("device revoked tenant={} device={} reason={}", tenantId, deviceId, body.reason)
            }
            StoredResponse(200, mapper.writeValueAsString(device(deviceId, tenantId, lock = false)!!.view()))
        }
    }

    /**
     * Switch-off (K.6): deletes the FPID's account references and customer reference, revokes
     * every device and withdraws consent. The FPID row stays, holding no reference, as the
     * record that it existed. A repeat answers the same.
     */
    fun switchOff(tenantId: String, fpid: String) {
        if (!Validation.FPID.matches(fpid)) throw fpidNotFound()
        tx.executeWithoutResult {
            val status =
                jdbc
                    .sql("SELECT status FROM fpids WHERE id = :id AND tenant_id = :tenant FOR UPDATE")
                    .param("id", fpid)
                    .param("tenant", tenantId)
                    .query(String::class.java)
                    .optional()
                    .orElse(null) ?: throw fpidNotFound()
            if (status == "SWITCHED_OFF") return@executeWithoutResult
            val now = Timestamp.from(clock.instant())
            cards.queueAllOf(tenantId, fpid) // every linked card is deleted at the scheme
            jdbc.sql("DELETE FROM accounts WHERE fpid = :id").param("id", fpid).update()
            jdbc
                .sql(
                    "UPDATE devices SET status = 'REVOKED', revoked_at = :now, revoke_reason = 'switch_off' WHERE fpid = :id AND status <> 'REVOKED'",
                )
                .param("now", now)
                .param("id", fpid)
                .update()
            jdbc
                .sql("UPDATE consents SET withdrawn_at = :now WHERE fpid = :id AND withdrawn_at IS NULL")
                .param("now", now)
                .param("id", fpid)
                .update()
            jdbc
                .sql(
                    """
                    UPDATE fpids SET status = 'SWITCHED_OFF', customer_ref_enc = NULL, customer_ref_hmac = NULL,
                                     switched_off_at = :now, updated_at = :now
                    WHERE id = :id
                    """.trimIndent(),
                ).param("now", now)
                .param("id", fpid)
                .update()
            event(tenantId, fpid, "FPID_SWITCHED_OFF", mapOf("reason" to "switch_off"))
            log.info("switched off tenant={} fpid={}", tenantId, fpid)
        }
        cards.drain()
    }

    /**
     * For the trust engine (in-cell only): the device and, while device and FPID are active, the
     * FPID's account references in plaintext. A revoked device gets none.
     */
    /**
     * What the edge needs to check a phone's device proof (ADR-0020): the key and whether it may
     * be used. No references are decrypted; the router never sees them.
     */
    fun publicKeyById(keyId: String): DeviceKey? {
        if (keyId.isBlank() || keyId.length > 64) return null
        val d =
            jdbc
                .sql("SELECT id, tenant_id FROM devices WHERE key_id = :kid")
                .param("kid", keyId)
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .optional()
                .orElse(null) ?: return null
        val row = device(d.first, d.second, lock = false) ?: return null
        val fpidActive =
            jdbc.sql("SELECT status FROM fpids WHERE id = :id").param("id", row.fpid).query(String::class.java).single() == "ACTIVE"

        @Suppress("UNCHECKED_CAST")
        val jwk = mapper.readValue(row.publicJwk, Map::class.java) as Map<String, Any>
        return DeviceKey(row.id, row.keyId, row.tenantId, if (fpidActive) row.status else "REVOKED", jwk)
    }

    fun byKeyId(keyId: String): DeviceLookup? {
        if (keyId.isBlank() || keyId.length > 64) return null
        val d =
            jdbc
                .sql("SELECT id, tenant_id FROM devices WHERE key_id = :kid")
                .param("kid", keyId)
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .optional()
                .orElse(null) ?: return null
        val row = device(d.first, d.second, lock = false) ?: return null
        val f =
            jdbc
                .sql("SELECT status, per_payment, per_day, limit_currency, reenrolment_requested_at FROM fpids WHERE id = :id")
                .param("id", row.fpid)
                .query { rs, _ ->
                    FpidState(
                        rs.getString(1) == "ACTIVE",
                        mapOf("per_payment" to rs.getString(2), "per_day" to rs.getString(3), "currency" to rs.getString(4)),
                        rs.getTimestamp(5)?.toInstant(),
                    )
                }.single()
        val refusal =
            when {
                !f.active || row.status != "ACTIVE" -> null
                blocked(row.fpid, row.id) -> "FACEPAL_BLOCKED"
                f.reenrolmentAt != null && row.createdAt < f.reenrolmentAt -> "REENROLMENT_REQUIRED"
                else -> null
            }
        val status =
            when {
                !f.active -> "REVOKED"
                refusal != null -> "SUSPENDED"
                else -> row.status
            }
        val refs =
            if (status != "ACTIVE") {
                emptyList()
            } else {
                used(row.id)
                jdbc
                    .sql("SELECT reference_enc FROM accounts WHERE fpid = :id ORDER BY is_default DESC, id")
                    .param("id", row.fpid)
                    .query(String::class.java)
                    .list()
                    .map { cipher.decrypt(it, "${row.tenantId}/${row.fpid}") }
            }

        @Suppress("UNCHECKED_CAST")
        val jwk = mapper.readValue(row.publicJwk, Map::class.java) as Map<String, Any>
        return DeviceLookup(row.id, row.keyId, row.tenantId, row.fpid, status, jwk, refs, refusal, f.limits.takeIf { status == "ACTIVE" })
    }

    private data class FpidState(val active: Boolean, val limits: Map<String, String>, val reenrolmentAt: Instant?)

    /** An active block (ADR-0043) on the customer or on this device: not lifted, not expired. */
    private fun blocked(fpid: String, deviceId: String): Boolean = jdbc
        .sql(
            """
            SELECT count(*) FROM blocks
            WHERE fpid = :fpid AND lifted_at IS NULL AND (expires_at IS NULL OR expires_at > :now)
              AND (scope = 'customer' OR device_id = :device)
            """.trimIndent(),
        ).param("fpid", fpid)
        .param("device", deviceId)
        .param("now", Timestamp.from(clock.instant()))
        .query(Long::class.java)
        .single() > 0

    fun tenant(id: String): Tenant? = tenants.find(id)

    private data class DeviceRow(
        val id: String,
        val keyId: String,
        val fpid: String,
        val tenantId: String,
        val status: String,
        val platform: String,
        val publicJwk: String,
        val revokedAt: Instant?,
        val createdAt: Instant,
    ) {
        fun view(): Map<String, Any?> =
            mapOf("id" to id, "key_id" to keyId, "status" to status, "platform" to platform, "revoked_at" to revokedAt?.toString())
                .filterValues { it != null }
    }

    private fun device(id: String, tenantId: String, lock: Boolean): DeviceRow? = jdbc
        .sql(
            "SELECT id, key_id, fpid, tenant_id, status, platform, public_jwk, revoked_at, created_at FROM devices " +
                "WHERE id = :id AND tenant_id = :tenant" + if (lock) " FOR UPDATE" else "",
        ).param("id", id)
        .param("tenant", tenantId)
        .query { rs, _ ->
            DeviceRow(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getTimestamp(8)?.toInstant(),
                rs.getTimestamp(9).toInstant(),
            )
        }.optional()
        .orElse(null)

    /** CU-02 (ADR-0079): the hour a device last had an approval checked; one write an hour at most. */
    private fun used(deviceId: String) {
        val now = clock.instant()
        jdbc
            .sql("UPDATE devices SET last_used_at = :now WHERE id = :id AND (last_used_at IS NULL OR last_used_at < :before)")
            .param("now", Timestamp.from(now))
            .param("before", Timestamp.from(now.minusSeconds(3600)))
            .param("id", deviceId)
            .update()
    }

    private fun deviceIdByKey(keyId: String): String? =
        jdbc.sql("SELECT id FROM devices WHERE key_id = :kid").param("kid", keyId).query(String::class.java).optional().orElse(null)

    private fun fpidByCustomer(tenantId: String, hmac: String): String? = jdbc
        .sql("SELECT id FROM fpids WHERE tenant_id = :tenant AND customer_ref_hmac = :hmac")
        .param("tenant", tenantId)
        .param("hmac", hmac)
        .query(String::class.java)
        .optional()
        .orElse(null)

    private fun activeTenant(id: String): Tenant {
        val t = tenants.find(id) ?: throw ApiProblem(HttpStatus.FORBIDDEN, "TENANT_UNKNOWN", "unknown bank")
        if (t.suspended) throw ApiProblem(HttpStatus.FORBIDDEN, "TENANT_SUSPENDED", "the bank is suspended")
        return t
    }

    private fun publicKey(k: PublicJwkIn): ECKey = try {
        // ECKey checks that the point is on the curve; only public members are passed in.
        ECKey.Builder(Curve.P_256, com.nimbusds.jose.util.Base64URL(k.x), com.nimbusds.jose.util.Base64URL(k.y)).build()
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "PUBLIC_KEY_INVALID", "the public key is not a point on P-256")
    }

    private fun event(tenantId: String, fpid: String, type: String, fields: Map<String, Any?>) {
        val payload =
            mapOf(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to tenantId,
                "traceparent" to TraceHolder.get(),
                "type" to type,
                "fpid" to fpid,
                "device_id" to null,
                "key_id" to null,
                "platform" to null,
                "key_storage" to null,
                "attestation" to null,
                "reason" to null,
            ) + fields
        outbox.write(OutboxEvent("facepal.device.v1", tenantId, fpid, type, mapper.writeValueAsString(payload), TraceHolder.get()))
    }

    private fun fpidNotFound() = ApiProblem(HttpStatus.NOT_FOUND, "FPID_NOT_FOUND", "no such FPID for this bank")

    private fun deviceNotFound() = ApiProblem(HttpStatus.NOT_FOUND, "DEVICE_NOT_FOUND", "no such device for this bank")

    companion object {
        private val PLATFORM_OF_ATTESTATION = mapOf("play_integrity" to "android", "app_attest" to "ios")
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val random = SecureRandom()

        /** A random 128-bit FPID number (design 4.9) in the contract's fp_ + 26 base32 form. */
        fun randomFpid(): String {
            val bytes = ByteArray(16).also { random.nextBytes(it) }
            var n = java.math.BigInteger(1, bytes)
            val chars = CharArray(26)
            for (i in 25 downTo 0) {
                chars[i] = ALPHABET[n.and(java.math.BigInteger.valueOf(31)).toInt()]
                n = n.shiftRight(5)
            }
            return "fp_" + String(chars)
        }

        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
