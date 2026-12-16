package example.facepal.merchantapi.registry

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.webhooks.NotificationService
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.net.URI
import java.security.SecureRandom
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock

data class Merchant(val id: String, val tenantId: String, val name: String, val status: String, val webhookUrl: String?)

data class Terminal(val id: String, val merchantId: String, val location: String?, val status: String)

/** Who is calling: the merchant, and the terminal if the credential belongs to one. */
data class Caller(val merchant: Merchant, val terminalId: String?)

/** Sandbox keys, shown once: the OAuth client ID and the webhook secret. */
data class SandboxKeys(val merchantId: String, val clientId: String, val webhookSecret: String, val webhookUrl: String)

/**
 * Merchants, terminals and the credentials that act for them (M.4). The cell router has checked
 * the credential and names it in X-FacePal-Caller and X-FacePal-Client; this registry says which
 * merchant (and terminal) it belongs to, and refuses a credential of another bank.
 */
class Registry(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val notifications: NotificationService,
    private val clock: Clock,
    private val tenantsDir: String,
    private val allowHttpWebhooks: Boolean,
) {
    private val log = LoggerFactory.getLogger(Registry::class.java)
    private val yaml = ObjectMapper(YAMLFactory())

    /** The merchant for this credential, in this bank, active; 403 otherwise. */
    fun caller(tenantId: String, callerClass: String, client: String): Caller {
        val kind =
            when (callerClass) {
                "merchant" -> "oauth"
                "mtls" -> "mtls"
                else -> throw ApiProblem(HttpStatus.FORBIDDEN, "MERCHANT_UNKNOWN", "only merchants and their terminals use this API")
            }
        val (merchantId, terminalId) =
            jdbc
                .sql("SELECT merchant_id, terminal_id FROM merchant_credentials WHERE kind = :kind AND credential = :c")
                .param("kind", kind)
                .param("c", client)
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .optional()
                .orElse(null) ?: throw ApiProblem(HttpStatus.FORBIDDEN, "MERCHANT_UNKNOWN", "this credential belongs to no merchant")
        val m = merchant(merchantId)!!
        if (m.tenantId != tenantId) throw ApiProblem(HttpStatus.FORBIDDEN, "MERCHANT_UNKNOWN", "this credential belongs to no merchant")
        if (m.status != "ACTIVE") throw ApiProblem(HttpStatus.FORBIDDEN, "MERCHANT_SUSPENDED", "the merchant is suspended")
        return Caller(m, terminalId)
    }

    fun merchant(id: String): Merchant? = jdbc
        .sql("SELECT * FROM merchants WHERE id = :id")
        .param("id", id)
        .query { rs, _ -> merchantRow(rs) }
        .optional()
        .orElse(null)

    fun terminals(merchantId: String): List<Terminal> = jdbc
        .sql("SELECT * FROM terminals WHERE merchant_id = :m ORDER BY id")
        .param("m", merchantId)
        .query { rs, _ -> Terminal(rs.getString("id"), rs.getString("merchant_id"), rs.getString("location"), rs.getString("status")) }
        .list()

    fun terminal(id: String): Terminal? = jdbc
        .sql("SELECT * FROM terminals WHERE id = :id")
        .param("id", id)
        .query { rs, _ -> Terminal(rs.getString("id"), rs.getString("merchant_id"), rs.getString("location"), rs.getString("status")) }
        .optional()
        .orElse(null)

    /**
     * Sandbox keys (M.4) for a merchant of a synthetic bank: registers the OAuth client
     * `mer.<bank>.<merchant>` and issues a new webhook secret, which replaces the old one. The
     * notification service keeps the endpoint and the secret (ADR-0018); this service keeps
     * neither the secret nor anything that could replay it, so a repeated Idempotency-Key is
     * refused and a new key rotates the secret again.
     */
    fun issueSandboxKeys(merchantId: String, webhookUrl: String, key: String): SandboxKeys {
        checkWebhookUrl(webhookUrl)
        return tx.execute {
            val m = merchant(merchantId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "no such merchant")
            if (!synthetic(m.tenantId)) {
                throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_SANDBOX", "sandbox keys are for merchants of sandbox banks only")
            }
            val now = Timestamp.from(clock.instant())
            val fresh =
                jdbc
                    .sql("INSERT INTO sandbox_key_issues (idem_key, merchant_id, issued_at) VALUES (:k, :m, :now) ON CONFLICT DO NOTHING")
                    .param("k", "$merchantId:$key")
                    .param("m", merchantId)
                    .param("now", now)
                    .update()
            if (fresh == 0) {
                throw ApiProblem(HttpStatus.CONFLICT, "KEYS_ALREADY_ISSUED", "secrets are shown once; use a new Idempotency-Key to rotate")
            }
            val secret = newWebhookSecret()
            val clientId = clientIdFor(m)
            // Inside the transaction: if the notification service refuses or is away, nothing here
            // changes and the same Idempotency-Key can be tried again.
            notifications.putEndpoint(m, webhookUrl, secret, "keys:$merchantId:$key")
            jdbc
                .sql("UPDATE merchants SET webhook_url = :url, updated_at = :now WHERE id = :id")
                .param("url", webhookUrl)
                .param("now", now)
                .param("id", merchantId)
                .update()
            jdbc
                .sql(
                    "INSERT INTO merchant_credentials (kind, credential, merchant_id, created_at) VALUES ('oauth', :c, :m, :now) " +
                        "ON CONFLICT DO NOTHING",
                ).param("c", clientId)
                .param("m", merchantId)
                .param("now", now)
                .update()
            log.info("sandbox keys issued merchant_id={}", merchantId)
            SandboxKeys(merchantId, clientId, secret, webhookUrl)
        }!!
    }

    /**
     * Registers a test terminal's certificate subject for a merchant of a sandbox bank (Q.4: the
     * POS test terminal). Production terminals are registered by the acquirer's terminal
     * management, never through this. Returns the terminal's merchant.
     */
    fun registerSandboxTerminalCertificate(terminalId: String, subject: String): String {
        val t = terminal(terminalId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TERMINAL_UNKNOWN", "no such terminal")
        val m = merchant(t.merchantId)!!
        if (!synthetic(m.tenantId)) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_SANDBOX", "test terminals are for merchants of sandbox banks only")
        }
        registerTerminalCertificate(terminalId, subject)
        val owner =
            jdbc
                .sql("SELECT terminal_id FROM merchant_credentials WHERE kind = 'mtls' AND credential = :c")
                .param("c", subject)
                .query(String::class.java)
                .single()
        if (owner != terminalId) throw ApiProblem(HttpStatus.CONFLICT, "SUBJECT_TAKEN", "this subject belongs to another terminal")
        log.info("sandbox terminal certificate registered terminal_id={}", terminalId)
        return t.merchantId
    }

    /** Registers a terminal's client certificate subject; the terminal then acts only for itself. */
    fun registerTerminalCertificate(terminalId: String, subject: String) {
        val t = terminal(terminalId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TERMINAL_UNKNOWN", "no such terminal")
        jdbc
            .sql(
                "INSERT INTO merchant_credentials (kind, credential, merchant_id, terminal_id, created_at) " +
                    "VALUES ('mtls', :c, :m, :t, :now) ON CONFLICT (kind, credential) DO NOTHING",
            ).param("c", subject)
            .param("m", t.merchantId)
            .param("t", terminalId)
            .param("now", Timestamp.from(clock.instant()))
            .update()
    }

    /**
     * Loads merchants and terminals from a merchants file (sim/seed/data/merchants.yaml in the
     * sandbox) until the bank dashboard manages them (stage U). Keys and webhooks are untouched.
     */
    fun seed(merchantsFile: String) {
        val now = Timestamp.from(clock.instant())
        tx.executeWithoutResult {
            for (m in yaml.readTree(File(merchantsFile)).path("merchants")) {
                val id = m.path("id").asText()
                jdbc
                    .sql(
                        """
                        INSERT INTO merchants (id, tenant_id, name, status, category_code, fee_plan, account_last4,
                                               onboarded_at, created_at, updated_at)
                        VALUES (:id, :tenant, :name, 'ACTIVE', :mcc, :plan, :last4, :now, :now, :now)
                        ON CONFLICT (id) DO UPDATE SET tenant_id = EXCLUDED.tenant_id, name = EXCLUDED.name,
                               category_code = EXCLUDED.category_code, fee_plan = EXCLUDED.fee_plan,
                               account_last4 = EXCLUDED.account_last4, updated_at = EXCLUDED.updated_at
                        """.trimIndent(),
                    ).param("id", id)
                    .param("tenant", m.path("bank").asText())
                    .param("name", m.path("name").asText())
                    .param("mcc", m.path("mcc").textValue())
                    .param("plan", m.path("fee_plan").textValue())
                    // ADR-0044: only the account's last four characters are kept, never the IBAN.
                    .param("last4", m.path("iban").textValue()?.takeLast(4))
                    .param("now", now)
                    .update()
                for (t in m.path("terminals")) {
                    jdbc
                        .sql(
                            "INSERT INTO terminals (id, merchant_id, status, created_at) VALUES (:id, :m, 'ACTIVE', :now) " +
                                "ON CONFLICT (id) DO NOTHING",
                        ).param("id", t.asText())
                        .param("m", id)
                        .param("now", now)
                        .update()
                }
            }
        }
    }

    /**
     * Webhooks go to the merchant's server on the internet: https only (http only where
     * configured, for local runs), no credentials in the URL. Addresses are checked again at
     * delivery time, when the name is resolved.
     */
    fun checkWebhookUrl(url: String) {
        fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "WEBHOOK_URL_INVALID", detail)
        val u =
            try {
                URI(url)
            } catch (e: Exception) {
                bad("not a URL")
            }
        if (url.length > 512) bad("at most 512 characters")
        if (u.scheme != "https" && !(allowHttpWebhooks && u.scheme == "http")) bad("https only")
        if (u.host.isNullOrBlank() || u.userInfo != null || u.fragment != null) bad("a host, no user information, no fragment")
    }

    private fun synthetic(tenantId: String): Boolean {
        val f = File(tenantsDir, "$tenantId.yaml")
        return f.isFile && yaml.readTree(f).path("synthetic").asBoolean(false)
    }

    private fun merchantRow(rs: ResultSet) = Merchant(
        rs.getString("id"),
        rs.getString("tenant_id"),
        rs.getString("name"),
        rs.getString("status"),
        rs.getString("webhook_url"),
    )

    companion object {
        /** The OAuth client of a merchant: the cell router maps `mer.<bank>.` to the bank (ADR-0017). */
        fun clientIdFor(m: Merchant) = "mer.${m.tenantId}.${m.id}"

        private val random = SecureRandom()

        /** 32 random bytes, shown once to the merchant and handed to the notification service. */
        fun newWebhookSecret(): String = "whsec_" + ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
