package example.facepal.dashboardbff.audit

import example.facepal.dashboardbff.DashboardProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * AD-06 and NF-15: every audit entry reaches the bank's SIEM within 60 seconds, as RFC 5424
 * syslog over TLS (RFC 5425, octet-counted frames). The cursor in `siem_cursor` moves only after
 * the whole batch is written, so an entry is sent at least once and never skipped; the SIEM can
 * drop a repeat by `id`. The cursor row is locked while a batch is sent, so only one replica
 * sends at a time. Entries carry IDs and codes only, as in the log itself.
 */
@Component
class SiemForwarder(
    private val props: DashboardProperties,
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val clock: Clock,
    meters: ObjectProvider<MeterRegistry>,
) {
    private val log = LoggerFactory.getLogger(SiemForwarder::class.java)
    private val cfg = props.siem
    private val lagSeconds = AtomicLong(0)

    init {
        meters.ifAvailable { it.gauge("dashboard_siem_lag_seconds", lagSeconds) }
    }

    /** How old, in seconds, the oldest entry not yet forwarded was after the last run. */
    val lag: Long get() = lagSeconds.get()

    @Scheduled(fixedDelayString = "\${dashboard-bff.siem.every:PT5S}")
    fun tick() {
        if (cfg.address.isBlank()) return
        val open = sockets()
        // A full batch means more may be waiting: keep going, a bounded number of times.
        repeat(MAX_BATCHES_PER_TICK) { if (forward(open) < cfg.batch) return }
    }

    /** Sends what is new for this bank; returns how many entries went, or -1 when the SIEM did not take them. */
    fun forward(open: () -> Socket): Int {
        val tenant = props.tenant
        jdbc.sql("INSERT INTO siem_cursor (tenant_id, position, forwarded_at) VALUES (:t, 0, :now) ON CONFLICT (tenant_id) DO NOTHING")
            .param("t", tenant)
            .param("now", Timestamp.from(clock.instant()))
            .update()
        val sent =
            tx.execute {
                val from =
                    jdbc.sql("SELECT position FROM siem_cursor WHERE tenant_id = :t FOR UPDATE SKIP LOCKED")
                        .param("t", tenant)
                        .query(Long::class.java)
                        .optional()
                        .orElse(null) ?: return@execute 0 // another replica is sending
                val batch =
                    jdbc.sql(
                        """
                        SELECT position, id, at, user_id, roles, event, object, outcome, unmasked, trace_id, prev_hash, hash
                        FROM audit_log WHERE tenant_id = :t AND position > :p ORDER BY position LIMIT :n
                        """.trimIndent(),
                    ).param("t", tenant)
                        .param("p", from)
                        .param("n", cfg.batch.coerceIn(1, 5000))
                        .query { rs, _ ->
                            AuditEntry(
                                rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5),
                                rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getString(10),
                                rs.getString(11), rs.getString(12),
                            )
                        }.list()
                if (batch.isEmpty()) return@execute 0
                try {
                    open().use { socket ->
                        val out = socket.getOutputStream().buffered()
                        batch.forEach { out.write(frame(message(tenant, it))) }
                        out.flush()
                    }
                } catch (e: java.io.IOException) {
                    log.warn("SIEM did not take {} audit entries; will retry ({})", batch.size, e.javaClass.simpleName)
                    return@execute -1
                }
                jdbc.sql("UPDATE siem_cursor SET position = :p, forwarded_at = :now WHERE tenant_id = :t")
                    .param("p", batch.last().position)
                    .param("now", Timestamp.from(clock.instant()))
                    .param("t", tenant)
                    .update()
                batch.size
            }!!
        updateLag(tenant)
        return sent
    }

    private fun updateLag(tenant: String) {
        val oldest =
            jdbc.sql(
                """
                SELECT min(a.at) FROM audit_log a JOIN siem_cursor c ON c.tenant_id = a.tenant_id
                WHERE a.tenant_id = :t AND a.position > c.position
                """.trimIndent(),
            ).param("t", tenant).query { rs, _ -> rs.getTimestamp(1)?.toInstant() }
                .list()
                .firstOrNull()
        lagSeconds.set(oldest?.let { Duration.between(it, clock.instant()).seconds.coerceAtLeast(0) } ?: 0)
    }

    /** A new connection to the SIEM: TLS 1.2 or 1.3 with the host name checked, or plain TCP in local tests. */
    fun sockets(): () -> Socket {
        val (host, port) = cfg.address.substringBeforeLast(':') to cfg.address.substringAfterLast(':').toInt()
        val timeout = cfg.timeout.toMillis().toInt()
        if (cfg.transport == "tcp") {
            return {
                Socket().apply {
                    connect(InetSocketAddress(host, port), timeout)
                    soTimeout = timeout
                }
            }
        }
        require(cfg.transport == "tls") { "dashboard-bff.siem.transport must be tls (or tcp in tests)" }
        val factory = tlsFactory(cfg.caFile)
        return {
            val plain = Socket().apply {
                connect(InetSocketAddress(host, port), timeout)
                soTimeout = timeout
            }
            (factory.createSocket(plain, host, port, true) as SSLSocket).apply {
                enabledProtocols = enabledProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                startHandshake()
            }
        }
    }

    companion object {
        /** RFC 5424 PRI: facility 13 (log audit), severity 5 (notice). */
        const val PRI = 13 * 8 + 5
        const val MAX_BATCHES_PER_TICK = 20

        /** SD-ID under 32473, the enterprise number RFC 5612 keeps for examples; a bank may ask for its own. */
        const val SD_ID = "facepal@32473"
        private val STAMP = DateTimeFormatter.ISO_INSTANT

        fun message(tenant: String, e: AuditEntry): String {
            val sd =
                listOf(
                    "tenant" to tenant, "position" to e.position.toString(), "id" to e.id, "user" to e.userId, "roles" to e.roles,
                    "object" to e.obj, "outcome" to e.outcome, "unmasked" to e.unmasked.toString(), "trace" to (e.traceId ?: ""),
                    "prev" to e.prevHash, "hash" to e.hash,
                ).joinToString(" ") { (k, v) -> "$k=\"${escape(v)}\"" }
            val msgId = e.event.filter { it in '!'..'~' }.take(32).ifEmpty { "-" }
            return "<$PRI>1 ${STAMP.format(e.at)} facepal-dashboard-$tenant dashboard-bff - $msgId [$SD_ID $sd] ${e.event} ${e.outcome}"
        }

        /** RFC 6587 octet counting: the message's length in bytes, a space, the message. */
        fun frame(message: String): ByteArray {
            val bytes = message.toByteArray(Charsets.UTF_8)
            return "${bytes.size} ".toByteArray(Charsets.US_ASCII) + bytes
        }

        private fun escape(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"").replace("]", "\\]")

        fun tlsFactory(caFile: String): SSLSocketFactory = tlsContext(caFile).socketFactory

        /** TLS trusting only the CA in [caFile] (the JDK's trust store when empty); also the notification relay's. */
        fun tlsContext(caFile: String): SSLContext {
            if (caFile.isBlank()) return SSLContext.getDefault()
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            File(caFile).inputStream().use { input ->
                CertificateFactory.getInstance("X.509").generateCertificates(input).forEachIndexed { i, c ->
                    store.setCertificateEntry("ca$i", c)
                }
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        }
    }
}
