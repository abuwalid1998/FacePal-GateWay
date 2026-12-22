package example.facepal.dashboardbff.notify

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.audit.SiemForwarder
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset

/**
 * NT-02 (ADR-0046): messages to the bank's relay, which sends the email, SMS or chat message to
 * the list or rota a route names. A new notification for a role or contact puts one row per
 * route and channel in `notification_deliveries`, due at once or, unless critical, after the
 * route's quiet hours in the bank's time zone (ADR-0070); every 5 seconds the due rows are posted as
 * JSON over HTTPS (the bank's CA), at least once, the ID letting the relay drop a repeat. A relay
 * that does not answer is asked again later, waiting longer each time; nothing is dropped
 * before [MAX_ATTEMPTS]. Messages carry codes, IDs and fixed texts in the route's language.
 */
@Component
class BankRelay(
    private val props: DashboardProperties,
    private val routes: Routes,
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val clock: Clock,
    private val settings: Settings,
) {
    private val log = LoggerFactory.getLogger(BankRelay::class.java)
    private val cfg = props.relay
    private val http: HttpClient by lazy {
        HttpClient.newBuilder().sslContext(SiemForwarder.tlsContext(cfg.caFile)).connectTimeout(cfg.timeout).build()
    }

    /** Queues [notificationId]'s messages for each route that takes it; none when no relay is configured. */
    fun enqueue(tenant: String, notificationId: String, recipient: String, severity: String) {
        if (cfg.url.isBlank()) return
        val now = clock.instant()
        val zone = settings.zone(tenant) ?: ZoneOffset.UTC
        routes.of(tenant, recipient, severity).forEach { r ->
            r.channels.forEach { channel ->
                val id = "msg_" + sha256("$tenant\u0000$notificationId\u0000$channel\u0000${r.reference}").take(24)
                jdbc.sql(
                    """
                    INSERT INTO notification_deliveries (tenant_id, id, notification_id, channel, reference, language, status, next_at, created_at)
                    VALUES (:t, :id, :n, :c, :ref, :lang, 'PENDING', :next, :now) ON CONFLICT (tenant_id, id) DO NOTHING
                    """.trimIndent(),
                ).param("t", tenant).param("id", id).param("n", notificationId).param("c", channel).param("ref", r.reference)
                    .param(
                        "lang",
                        r.language,
                    ).param("next", Timestamp.from(r.sendAt(severity, now, zone))).param("now", Timestamp.from(now))
                    .update()
            }
        }
    }

    @Scheduled(fixedDelayString = "\${dashboard-bff.relay.every:PT5S}")
    fun tick() {
        if (cfg.url.isBlank()) return
        repeat(MAX_BATCHES_PER_TICK) { if (send() < BATCH) return }
    }

    /** Posts what is due; returns how many rows it tried. */
    fun send(): Int {
        val tenant = props.tenant
        return tx.execute {
            val now = clock.instant()
            val due =
                jdbc.sql(
                    """
                    SELECT d.id, d.channel, d.reference, d.language, d.attempts, n.code, n.severity, n.object_id, n.link, n.created_at
                    FROM notification_deliveries d JOIN notifications n ON n.tenant_id = d.tenant_id AND n.id = d.notification_id
                    WHERE d.tenant_id = :t AND d.status = 'PENDING' AND d.next_at <= :now
                    ORDER BY d.next_at LIMIT :n FOR UPDATE OF d SKIP LOCKED
                    """.trimIndent(),
                ).param("t", tenant).param("now", Timestamp.from(now)).param("n", BATCH)
                    .query { rs, _ ->
                        val language = rs.getString(4)
                        val code = rs.getString(6)
                        val objectId = rs.getString(8)
                        rs.getString(1) to
                            (
                                rs.getInt(5) to
                                    linkedMapOf<String, Any?>(
                                        "message_id" to rs.getString(1),
                                        "channel" to rs.getString(2),
                                        "reference" to rs.getString(3),
                                        "language" to language,
                                        "severity" to rs.getString(7),
                                        "code" to code,
                                        "object_id" to objectId,
                                        "subject" to Texts.subject(language),
                                        "text" to Texts.text(code, language, objectId),
                                        "link" to rs.getString(9)?.let { props.publicUrl.trimEnd('/') + it },
                                        "created_at" to rs.getTimestamp(10).toInstant().toString(),
                                    )
                                )
                    }.list()
            due.forEach { (id, pair) ->
                val (attempts, message) = pair
                val ok = post(JSONObjectUtils.toJSONString(message))
                if (ok) {
                    jdbc.sql(
                        "UPDATE notification_deliveries SET status = 'SENT', attempts = attempts + 1, sent_at = :now WHERE tenant_id = :t AND id = :id",
                    )
                        .param("now", Timestamp.from(clock.instant())).param("t", tenant).param("id", id).update()
                } else {
                    val tries = attempts + 1
                    val wait = Duration.ofSeconds(5L shl tries.coerceAtMost(6)).coerceAtMost(Duration.ofMinutes(5))
                    val status = if (tries >= MAX_ATTEMPTS) "FAILED" else "PENDING"
                    if (status == "FAILED") log.warn("notification message {} given up after {} attempts", id, tries)
                    jdbc.sql(
                        "UPDATE notification_deliveries SET status = :st, attempts = :a, next_at = :next WHERE tenant_id = :t AND id = :id",
                    )
                        .param("st", status).param("a", tries).param("next", Timestamp.from(clock.instant().plus(wait)))
                        .param("t", tenant).param("id", id).update()
                }
            }
            due.size
        }!!
    }

    private fun post(json: String): Boolean = try {
        val request =
            HttpRequest.newBuilder(URI.create(cfg.url))
                .timeout(cfg.timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build()
        http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() in 200..299
    } catch (e: IOException) {
        log.debug("notification relay did not answer ({})", e.javaClass.simpleName)
        false
    }

    companion object {
        private const val BATCH = 20
        private const val MAX_BATCHES_PER_TICK = 5
        const val MAX_ATTEMPTS = 50

        private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
