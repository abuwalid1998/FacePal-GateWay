package example.facepal.reconciliation

import com.fasterxml.jackson.annotation.JsonProperty
import example.facepal.common.Ids
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.Enumeration

data class CreateUpload(
    @JsonProperty("business_date") val businessDate: String,
    @JsonProperty("source") val source: String,
    @JsonProperty("size") val size: Long,
    @JsonProperty("sha256") val sha256: String,
)

data class Upload(
    val id: String,
    val tenantId: String,
    val businessDate: LocalDate,
    val source: String,
    val size: Long,
    val sha256: String,
    val partSize: Int,
    val parts: Int,
    val receivedParts: Int,
    val status: String,
    val rows: Int?,
    val kept: Int?,
    val key: String,
    val expiresAt: Instant,
) {
    fun view() = buildMap<String, Any?> {
        put("file_id", id)
        put("business_date", businessDate.toString())
        put("source", source)
        put("size", size)
        put("sha256", sha256)
        put("part_size", partSize)
        put("parts", parts)
        put("received_parts", receivedParts)
        put("status", status)
        rows?.let { put("rows", it) }
        kept?.let { put("kept", it) }
        put("expires_at", expiresAt.toString())
    }
}

/**
 * A connector's upload in parts (ADR-0035): announced with size and SHA-256, parts kept in the
 * database so any replica takes any part, then joined and loaded through [FileStore] in one
 * pass, which checks size and digest before anything is kept.
 */
@Component
class Uploads(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val files: FileStore,
    private val runner: Runner,
    private val tenants: Tenants,
    private val props: ReconciliationProperties,
    private val clock: Clock,
) {
    companion object {
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val DIGEST = Regex("^sha-256=:([A-Za-z0-9+/]{43}=):$")
        private val KEY = Regex("^[A-Za-z0-9_.:-]{1,255}$")
        const val MAX_PARTS = 512

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    private val log = LoggerFactory.getLogger(Uploads::class.java)

    private fun bank(tenant: String) =
        tenants.find(tenant) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "no such bank in this cell")

    private fun notFound(): Nothing = throw ApiProblem(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "no such upload for this bank")

    /** The upload and whether it is new (201) or a repeat under the same key (200). */
    fun create(tenant: String, key: String, req: CreateUpload): Pair<Upload, Boolean> {
        bank(tenant)
        if (!KEY.matches(key)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Idempotency-Key")
        val date =
            runCatching { LocalDate.parse(req.businessDate) }
                .getOrElse { throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "business_date is YYYY-MM-DD") }
        if (req.source !in setOf("iburaq", "bank")) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "source is iburaq or bank")
        if (!SHA.matches(req.sha256)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sha256 is 64 lower-case hex digits")
        if (req.size < 1) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "size")
        val parts = ((req.size + props.partSize - 1) / props.partSize)
        if (req.size > props.maxFileBytes || parts > MAX_PARTS) {
            throw ApiProblem(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "at most ${props.maxFileBytes} bytes")
        }
        val now = clock.instant()
        jdbc
            .sql("DELETE FROM recon_uploads WHERE status = 'UPLOADING' AND expires_at < :now")
            .param("now", Timestamp.from(now))
            .update()
        byKey(tenant, key)?.let { return repeat(it, date, req) to false }
        val id = Ids.new("rcf", now)
        try {
            jdbc
                .sql(
                    """
                    INSERT INTO recon_uploads (id, tenant_id, business_date, source, size, sha256, part_size, parts, status,
                                               idempotency_key, created_at, expires_at)
                    VALUES (:id, :t, :d, :s, :size, :sha, :ps, :parts, 'UPLOADING', :k, :now, :exp)
                    """.trimIndent(),
                ).param("id", id)
                .param("t", tenant)
                .param("d", date)
                .param("s", req.source)
                .param("size", req.size)
                .param("sha", req.sha256)
                .param("ps", props.partSize)
                .param("parts", parts.toInt())
                .param("k", key)
                .param("now", Timestamp.from(now))
                .param("exp", Timestamp.from(now.plus(props.uploadExpiry)))
                .update()
        } catch (e: DuplicateKeyException) {
            return repeat(byKey(tenant, key)!!, date, req) to false
        }
        log.info("reconciliation upload announced tenant={} date={} source={} size={} parts={}", tenant, date, req.source, req.size, parts)
        return find(tenant, id)!! to true
    }

    private fun repeat(u: Upload, date: LocalDate, req: CreateUpload): Upload {
        if (u.businessDate != date || u.source != req.source || u.size != req.size || u.sha256 != req.sha256) {
            throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "this key announced another file")
        }
        return u
    }

    fun putPart(tenant: String, id: String, number: Int, digestHeader: String?, body: InputStream) {
        bank(tenant)
        val u = find(tenant, id) ?: notFound()
        if (u.expiresAt.isBefore(clock.instant()) && u.status == "UPLOADING") notFound()
        if (number < 1 || number > u.parts) throw ApiProblem(HttpStatus.NOT_FOUND, "PART_NOT_FOUND", "parts are 1 to ${u.parts}")
        val want = if (number < u.parts) u.partSize.toLong() else u.size - (u.parts - 1).toLong() * u.partSize
        val bytes = body.readNBytes(u.partSize + 1)
        if (bytes.size.toLong() != want) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "PART_SIZE_WRONG", "part $number is $want bytes")
        }
        val claimed =
            DIGEST.matchEntire(digestHeader ?: "")?.groupValues?.get(1)
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "DIGEST_REQUIRED", "Content-Digest: sha-256=:<base64>:")
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
        if (!MessageDigest.isEqual(sha, Base64.getDecoder().decode(claimed))) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "DIGEST_MISMATCH", "Content-Digest does not match the part")
        }
        val existing = partSha(id, number)
        if (existing == null && u.status == "UPLOADING") {
            jdbc
                .sql(
                    "INSERT INTO recon_upload_parts (upload_id, part_no, sha256, bytes) VALUES (:id, :n, :sha, :b) ON CONFLICT DO NOTHING",
                ).param("id", id)
                .param("n", number)
                .param("sha", hex(sha))
                .param("b", bytes)
                .update()
        } else if (existing == null) {
            return // loaded already: its parts are gone, and the file was checked whole
        }
        if ((existing ?: partSha(id, number)) != hex(sha)) {
            throw ApiProblem(HttpStatus.CONFLICT, "PART_CONFLICT", "part $number was received with other bytes")
        }
    }

    private fun partSha(id: String, number: Int): String? = jdbc
        .sql("SELECT sha256 FROM recon_upload_parts WHERE upload_id = :id AND part_no = :n")
        .param("id", id)
        .param("n", number)
        .query(String::class.java)
        .optional()
        .orElse(null)

    /** Joins the parts and loads the file; a completed upload answers the same again. */
    fun complete(tenant: String, id: String): Upload {
        bank(tenant)
        val u = find(tenant, id) ?: notFound()
        if (u.status == "LOADED") return u
        if (u.expiresAt.isBefore(clock.instant())) notFound()
        if (u.receivedParts < u.parts) {
            val have =
                jdbc
                    .sql("SELECT part_no FROM recon_upload_parts WHERE upload_id = :id")
                    .param("id", id)
                    .query(Int::class.java)
                    .set()
            val missing = (1..u.parts).filter { it !in have }
            throw ApiProblem(
                HttpStatus.CONFLICT,
                "PARTS_MISSING",
                "missing parts: " + missing.take(20).joinToString(",") + if (missing.size > 20) ",..." else "",
            )
        }
        // One part in memory at a time: each is read when the loader reaches it.
        val parts =
            (1..u.parts).asSequence().map { n ->
                jdbc
                    .sql("SELECT bytes FROM recon_upload_parts WHERE upload_id = :id AND part_no = :n")
                    .param("id", id)
                    .param("n", n)
                    .query(ByteArray::class.java)
                    .single()
                    .inputStream()
            }
        val (file, created) =
            files.load(
                tenant,
                u.businessDate,
                u.source,
                key = id,
                body = SequenceInputStream(enumeration(parts.iterator())),
                expected = u.size to u.sha256,
                id = id,
            )
        tx.execute {
            jdbc
                .sql("UPDATE recon_uploads SET status = 'LOADED', rows_total = :n, rows_kept = :k WHERE id = :id")
                .param("n", file.rowsTotal)
                .param("k", file.rowsKept)
                .param("id", id)
                .update()
            jdbc.sql("DELETE FROM recon_upload_parts WHERE upload_id = :id").param("id", id).update()
        }
        log.info("reconciliation upload loaded tenant={} date={} source={} file={}", tenant, u.businessDate, u.source, file.id)
        if (created) runner.fileArrived(tenant, u.businessDate, u.source)
        return find(tenant, id)!!
    }

    /** SequenceInputStream asks for the next part only when one ends. */
    private fun <T> enumeration(it: Iterator<T>): Enumeration<T> = object : Enumeration<T> {
        override fun hasMoreElements() = it.hasNext()

        override fun nextElement() = it.next()
    }

    private fun byKey(tenant: String, key: String): Upload? = query("u.tenant_id = :t AND u.idempotency_key = :k", tenant, key)

    fun find(tenant: String, id: String): Upload? = query("u.tenant_id = :t AND u.id = :k", tenant, id)

    private fun query(where: String, tenant: String, k: String): Upload? = jdbc
        .sql(
            """
            SELECT u.*, (SELECT count(*) FROM recon_upload_parts p WHERE p.upload_id = u.id) AS received
            FROM recon_uploads u WHERE $where
            """.trimIndent(),
        ).param("t", tenant)
        .param("k", k)
        .query { rs, _ ->
            Upload(
                id = rs.getString("id"),
                tenantId = rs.getString("tenant_id"),
                businessDate = rs.getObject("business_date", LocalDate::class.java),
                source = rs.getString("source"),
                size = rs.getLong("size"),
                sha256 = rs.getString("sha256"),
                partSize = rs.getInt("part_size"),
                parts = rs.getInt("parts"),
                receivedParts = if (rs.getString("status") == "LOADED") rs.getInt("parts") else rs.getInt("received"),
                status = rs.getString("status"),
                rows = rs.getObject("rows_total") as Int?,
                kept = rs.getObject("rows_kept") as Int?,
                key = rs.getString("idempotency_key"),
                expiresAt = rs.getTimestamp("expires_at").toInstant(),
            )
        }.optional()
        .orElse(null)
}
