package example.facepal.reconciliation

import example.facepal.common.Ids
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import javax.sql.DataSource

data class StoredFile(
    val id: String,
    val tenantId: String,
    val businessDate: LocalDate,
    val source: String,
    val sha256: String,
    val rowsTotal: Int,
    val rowsKept: Int,
    val receivedAt: java.time.Instant,
) {
    fun view() = mapOf(
        "id" to id,
        "tenant_id" to tenantId,
        "business_date" to businessDate.toString(),
        "source" to source,
        "sha256" to sha256,
        "rows" to rowsTotal,
        "kept" to rowsKept,
        "received_at" to receivedAt.toString(),
    )
}

/**
 * The iBURAQ file, the bank's records and the acquirers' settlement of its cards, one of each per
 * bank and business date (ADR-0034, ADR-0078).
 * The body is spooled to a temporary file while its SHA-256 is worked out, then parsed and
 * copied in one transaction: a bad line refuses the whole file and leaves nothing behind.
 */
@Component
class FileStore(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    ds: DataSource,
    private val tenants: Tenants,
    private val props: ReconciliationProperties,
    private val clock: Clock,
) {
    companion object {
        /** The card settlement the service fetches itself (ADR-0078); an operator may put one by hand. */
        const val ACQUIRER = "acquirer"
        val SOURCES = setOf("iburaq", "bank", ACQUIRER)
        private val KEY = Regex("^[A-Za-z0-9_.:-]{1,255}$")
        private val COLUMNS = listOf("file_id", "end_to_end_id", "amount", "currency", "status", "reason", "at")
    }

    private val log = LoggerFactory.getLogger(FileStore::class.java)
    private val copier = Copier(ds)

    /**
     * The stored file and whether it was new (201) or a repeat of the same bytes (200). An upload
     * in parts (ADR-0035) names the file's [id] and the [expected] size and SHA-256, checked
     * before anything is kept.
     */
    fun load(
        tenant: String,
        date: LocalDate,
        source: String,
        key: String,
        body: InputStream,
        expected: Pair<Long, String>? = null,
        id: String? = null,
    ): Pair<StoredFile, Boolean> {
        val bank = tenants.find(tenant) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "no such bank in this cell")
        if (source !in SOURCES) throw ApiProblem(HttpStatus.NOT_FOUND, "SOURCE_NOT_FOUND", "source is iburaq, bank or acquirer")
        if (!KEY.matches(key)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Idempotency-Key")
        val spool = Files.createTempFile("recon-", ".csv")
        try {
            val (size, sha) = spool(body, spool)
            if (expected != null && (expected.first != size || expected.second != sha)) {
                throw ApiProblem(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "FILE_DIGEST_MISMATCH",
                    "the parts do not make the file announced (size or SHA-256)",
                )
            }
            return try {
                tx.execute { store(bank, date, source, key, sha, spool, id) }!!
            } catch (e: org.springframework.dao.DuplicateKeyException) {
                // Another upload of the same date and source won the race (recon_files_one).
                throw ApiProblem(HttpStatus.CONFLICT, "FILE_CONFLICT", "another $source file for $date arrived at the same time")
            }
        } finally {
            Files.deleteIfExists(spool)
        }
    }

    fun find(tenant: String, date: LocalDate, source: String, lock: Boolean = false): StoredFile? = jdbc
        .sql("SELECT * FROM recon_files WHERE tenant_id = :t AND business_date = :d AND source = :s" + if (lock) " FOR UPDATE" else "")
        .param("t", tenant)
        .param("d", date)
        .param("s", source)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun spool(body: InputStream, to: Path): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        DigestInputStream(body, digest).use { input ->
            Files.newOutputStream(to).use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size >
                        props.maxFileBytes
                    ) {
                        throw ApiProblem(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "at most ${props.maxFileBytes} bytes")
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        if (size == 0L) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_FILE", "line 1: header")
        return size to digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun store(
        bank: Bank,
        date: LocalDate,
        source: String,
        key: String,
        sha: String,
        spool: Path,
        fileId: String?,
    ): Pair<StoredFile, Boolean> {
        val sameKey =
            jdbc
                .sql("SELECT sha256 FROM recon_files WHERE tenant_id = :t AND idempotency_key = :k")
                .param("t", bank.id)
                .param("k", key)
                .query(String::class.java)
                .list()
        if (sameKey.any { it != sha }) throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "this key was used for another file")
        val old = find(bank.id, date, source, lock = true)
        if (old != null && old.sha256 == sha) return old to false
        if (old != null) {
            val run =
                jdbc
                    .sql("SELECT status FROM recon_runs WHERE tenant_id = :t AND business_date = :d AND rail = :rail")
                    .param("t", bank.id)
                    .param("d", date)
                    .param("rail", if (source == ACQUIRER) Runner.CARD else Runner.BANK)
                    .query(String::class.java)
                    .optional()
                    .orElse(null)
            when (run) {
                "MATCHED", "BREAKS" -> throw ApiProblem(
                    HttpStatus.CONFLICT,
                    "FILE_ALREADY_RECONCILED",
                    "$date is reconciled; a different file is refused",
                )
                "RUNNING" -> throw ApiProblem(HttpStatus.CONFLICT, "RUN_IN_PROGRESS", "$date is being reconciled")
            }
            jdbc.sql("DELETE FROM recon_files WHERE id = :id").param("id", old.id).update()
        }
        val now = clock.instant()
        val id = fileId ?: Ids.new("rcf", now)
        jdbc
            .sql(
                """
                INSERT INTO recon_files (id, tenant_id, business_date, source, sha256, rows_total, rows_kept, idempotency_key, received_at)
                VALUES (:id, :t, :d, :s, :sha, 0, 0, :k, :now)
                """.trimIndent(),
            ).param("id", id)
            .param("t", bank.id)
            .param("d", date)
            .param("s", source)
            .param("sha", sha)
            .param("k", key)
            .param("now", Timestamp.from(now))
            .update()
        val (total, kept) =
            Files.newInputStream(spool).use { input ->
                val parsed =
                    try {
                        when (source) {
                            "iburaq" -> Parsers.iburaq(input, date, props.zoneId, bank.bic)
                            ACQUIRER -> Parsers.acquirer(input)
                            else -> Parsers.bank(input, date, props.zoneId)
                        }
                    } catch (e: FileProblem) {
                        throw invalid(e)
                    }
                val kept =
                    try {
                        copier.copy(
                            "recon_rows",
                            COLUMNS,
                            parsed.map { listOf(id, it.endToEndId, it.amount, it.currency, it.status, it.reason, it.at.toString()) },
                        )
                    } catch (e: FileProblem) {
                        throw invalid(e)
                    }
                parsed.total to kept.toInt()
            }
        jdbc.sql(
            "UPDATE recon_files SET rows_total = :n, rows_kept = :k WHERE id = :id",
        ).param("n", total).param("k", kept).param("id", id).update()
        log.info("reconciliation file loaded tenant={} date={} source={} rows={} kept={}", bank.id, date, source, total, kept)
        return find(bank.id, date, source)!! to true
    }

    private fun invalid(e: FileProblem) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_FILE", e.detail)

    private fun row(rs: java.sql.ResultSet) = StoredFile(
        id = rs.getString("id"),
        tenantId = rs.getString("tenant_id"),
        businessDate = rs.getObject("business_date", LocalDate::class.java),
        source = rs.getString("source"),
        sha256 = rs.getString("sha256"),
        rowsTotal = rs.getInt("rows_total"),
        rowsKept = rs.getInt("rows_kept"),
        receivedAt = rs.getTimestamp("received_at").toInstant(),
    )
}
