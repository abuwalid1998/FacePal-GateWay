package example.facepal.fpidvault.cards

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.FieldCipher
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.Validation
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/** payment-v1 LinkCard. */
data class LinkCard(val scheme: String, val provisioningPayload: String, val label: String? = null, val default: Boolean? = null)

/**
 * Card links (stage T, ADR-0025): a card is tokenised by the token service and linked to the
 * FPID as a `network_token` account whose reference is the card_ref. The vault never sees a card
 * number; the provisioning payload passes through, unread and unlogged.
 *
 * Unlinking and switch-off queue the token service deletion in `card_deletions` in the same
 * transaction as the account's removal; the queue is drained at once and retried until the token
 * service confirms, so a card cannot outlive its link.
 */
class Cards(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val idempotency: IdempotentResponses,
    private val cipher: FieldCipher,
    private val tokens: TokenService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Cards::class.java)

    fun link(tenantId: String, fpid: String, key: String, body: LinkCard, fingerprint: String): StoredResponse {
        if (!Validation.FPID.matches(fpid)) throw fpidNotFound()
        Validation.linkCard(body)
        return idempotency.execute("card-link:$fpid", key, tenantId, fingerprint) {
            val status =
                jdbc
                    .sql("SELECT status FROM fpids WHERE id = :id AND tenant_id = :tenant FOR UPDATE")
                    .param("id", fpid)
                    .param("tenant", tenantId)
                    .query(String::class.java)
                    .optional()
                    .orElse(null)
            if (status != "ACTIVE") throw fpidNotFound()
            val count = jdbc.sql("SELECT count(*) FROM accounts WHERE fpid = :id").param("id", fpid).query(Long::class.java).single()
            if (count >= MAX_ACCOUNTS) {
                throw ApiProblem(HttpStatus.CONFLICT, "TOO_MANY_ACCOUNTS", "an FPID holds at most $MAX_ACCOUNTS accounts and cards")
            }
            // Derived from the caller's key: the vault's retry is the token service's retry too.
            val tokenKey = "link-" + Enrolments.sha256("$tenantId\n$fpid\n$key")
            val answer =
                try {
                    tokens.tokenise(tenantId, fpid, body.scheme, body.provisioningPayload, tokenKey)
                } catch (e: TokenServiceUnavailable) {
                    throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "SCHEME_UNAVAILABLE", "nothing was linked; retry with the same key")
                }
            when (answer) {
                is Tokenised.Refused -> StoredResponse(answer.status, answer.problem)
                is Tokenised.Linked -> StoredResponse(201, mapper.writeValueAsString(record(tenantId, fpid, body, answer.card)))
            }
        }
    }

    private fun record(tenantId: String, fpid: String, body: LinkCard, card: TokenCard): Map<String, Any?> {
        if (!Validation.CARD_REF.matches(card.cardRef)) throw TokenServiceUnavailable("token service answered a malformed card_ref")
        val now = Timestamp.from(clock.instant())
        if (body.default == true) {
            jdbc.sql("UPDATE accounts SET is_default = false WHERE fpid = :id").param("id", fpid).update()
        }
        jdbc
            .sql(
                """
                INSERT INTO accounts (id, fpid, tenant_id, type, reference_enc, label, is_default, created_at)
                VALUES (:id, :fpid, :tenant, 'network_token', :ref, :label, :def, :now)
                """.trimIndent(),
            ).param("id", Ids.new("acc", clock.instant()))
            .param("fpid", fpid)
            .param("tenant", tenantId)
            .param("ref", cipher.encrypt(card.cardRef, "$tenantId/$fpid"))
            .param("label", body.label)
            .param("def", body.default == true)
            .param("now", now)
            .update()
        log.info("card linked tenant={} fpid={} scheme={}", tenantId, fpid, card.scheme)
        return mapOf(
            "card_ref" to card.cardRef,
            "scheme" to card.scheme,
            "last4" to card.last4,
            "label" to body.label,
            "status" to if (card.status == "ACTIVE") "ACTIVE" else "SUSPENDED",
            "token_expires" to card.tokenExpires,
        )
    }

    /** Unlinks a card of the caller's bank's FPID: the card stops at once; the deletion is queued. */
    fun unlink(tenantId: String, fpid: String, cardRef: String, key: String): StoredResponse {
        if (!Validation.FPID.matches(fpid)) throw fpidNotFound()
        if (!Validation.CARD_REF.matches(cardRef)) throw cardNotFound()
        val answer =
            idempotency.execute("card-unlink:$fpid:$cardRef", key, tenantId, "unlink") {
                val status =
                    jdbc
                        .sql("SELECT status FROM fpids WHERE id = :id AND tenant_id = :tenant FOR UPDATE")
                        .param("id", fpid)
                        .param("tenant", tenantId)
                        .query(String::class.java)
                        .optional()
                        .orElse(null)
                if (status != "ACTIVE") throw fpidNotFound()
                val account =
                    jdbc
                        .sql("SELECT id, reference_enc FROM accounts WHERE fpid = :id AND type = 'network_token'")
                        .param("id", fpid)
                        .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                        .list()
                        .firstOrNull { cipher.decrypt(it.second, "$tenantId/$fpid") == cardRef } ?: throw cardNotFound()
                queueDeletion(tenantId, fpid, account.first, account.second)
                jdbc.sql("DELETE FROM accounts WHERE id = :id").param("id", account.first).update()
                log.info("card unlinked tenant={} fpid={}", tenantId, fpid)
                StoredResponse(204, "")
            }
        drain()
        return answer
    }

    /** Called inside switch-off's transaction, before the accounts are deleted. */
    fun queueAllOf(tenantId: String, fpid: String) {
        jdbc
            .sql("SELECT id, reference_enc FROM accounts WHERE fpid = :id AND type = 'network_token'")
            .param("id", fpid)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }
            .list()
            .forEach { (id, enc) -> queueDeletion(tenantId, fpid, id, enc) }
    }

    private fun queueDeletion(tenantId: String, fpid: String, accountId: String, refEnc: String) {
        val now = Timestamp.from(clock.instant())
        jdbc
            .sql(
                """
                INSERT INTO card_deletions (id, tenant_id, fpid, card_ref_enc, due_at, created_at)
                VALUES (:id, :tenant, :fpid, :ref, :now, :now) ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            ).param("id", accountId)
            .param("tenant", tenantId)
            .param("fpid", fpid)
            .param("ref", refEnc)
            .param("now", now)
            .update()
    }

    /** Asks the token service to delete every due card; a failure is retried with backoff. */
    @Scheduled(fixedDelayString = "\${fpid-vault.card-deletions-every:5s}")
    fun drain() {
        val now = clock.instant()
        val due =
            tx.execute {
                jdbc
                    .sql(
                        """
                        UPDATE card_deletions SET due_at = :lease WHERE id IN (
                          SELECT id FROM card_deletions WHERE due_at <= :now ORDER BY due_at LIMIT 20 FOR UPDATE SKIP LOCKED)
                        RETURNING id, tenant_id, fpid, card_ref_enc, tries
                        """.trimIndent(),
                    ).param("now", Timestamp.from(now))
                    .param("lease", Timestamp.from(now.plus(LEASE)))
                    .query { rs, _ -> Due(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)) }
                    .list()
            } ?: emptyList()
        for (d in due) {
            val deleted =
                try {
                    tokens.delete(d.tenantId, cipher.decrypt(d.refEnc, "${d.tenantId}/${d.fpid}"), "del-${d.id}")
                } catch (e: Exception) {
                    false
                }
            if (deleted) {
                jdbc.sql("DELETE FROM card_deletions WHERE id = :id").param("id", d.id).update()
            } else {
                val wait = Duration.ofSeconds(minOf(3600L, 5L shl minOf(d.tries, 10)))
                log.warn("card deletion not confirmed, will retry tenant={} fpid={} tries={}", d.tenantId, d.fpid, d.tries + 1)
                jdbc
                    .sql("UPDATE card_deletions SET tries = tries + 1, due_at = :due WHERE id = :id")
                    .param("due", Timestamp.from(clock.instant().plus(wait)))
                    .param("id", d.id)
                    .update()
            }
        }
    }

    private data class Due(val id: String, val tenantId: String, val fpid: String, val refEnc: String, val tries: Int)

    private fun fpidNotFound() = ApiProblem(HttpStatus.NOT_FOUND, "FPID_NOT_FOUND", "no such FPID for this bank")

    private fun cardNotFound() = ApiProblem(HttpStatus.NOT_FOUND, "CARD_NOT_FOUND", "no such card linked to this FPID")

    companion object {
        const val MAX_ACCOUNTS = 10
        private val LEASE: Duration = Duration.ofMinutes(1)
    }
}
