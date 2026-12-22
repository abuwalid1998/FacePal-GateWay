package example.facepal.reconciliation

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.util.Base64

data class RunRequest(@JsonProperty("business_date") val businessDate: String, val rail: String = Runner.BANK)

/**
 * In-cell API (ADR-0034); the bank is in X-FacePal-Tenant. Banks' connectors send files through
 * payment-v1 in parts ([UploadsController], ADR-0035); the PUT here is for operators and tests.
 */
@RestController
@RequestMapping("/internal/v1/reconciliation")
class ReconciliationController(
    private val files: FileStore,
    private val runner: Runner,
    private val cards: CardRuns,
    private val tenants: Tenants,
    private val jdbc: JdbcClient,
    private val idempotency: IdempotentResponses,
    mapper: ObjectMapper,
) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val json = mapper

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        private val RUN_ID = Regex("^rcr_[A-Za-z0-9]{1,40}$")
    }

    private fun bank(tenant: String) {
        if (tenants.find(tenant) == null) throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "no such bank in this cell")
    }

    private fun date(v: String?): LocalDate = runCatching {
        LocalDate.parse(v)
    }.getOrElse { throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "business_date") }

    @PutMapping("/files/{date}/{source}", consumes = ["text/csv"])
    fun putFile(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable date: String,
        @PathVariable source: String,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val day = date(date)
        val (file, created) = files.load(tenant, day, source, key, request.inputStream)
        if (created) runner.fileArrived(tenant, day, source)
        return ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.OK).body(file.view())
    }

    @PostMapping("/runs")
    fun startRun(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        bank(tenant)
        val req = runCatching {
            strict.readValue(raw, RunRequest::class.java)
        }.getOrElse { throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "body") }
        val day = date(req.businessDate)
        if (req.rail != Runner.BANK && req.rail != Runner.CARD) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "rail")
        if (req.rail == Runner.CARD) {
            when (val file = cards.file(tenant, day)) {
                Settlements.Answer.Read -> {}
                Settlements.Answer.None -> throw ApiProblem(HttpStatus.CONFLICT, "FILES_MISSING", "no card of this bank has paid lately")
                is Settlements.Answer.NotYet -> throw ApiProblem(HttpStatus.CONFLICT, file.code, "the card settlement of $day has not come")
            }
        }
        val answer =
            idempotency.execute("recon-run", key, tenant, IdempotentResponses.fingerprint("recon-run", raw)) {
                example.facepal.data.StoredResponse(202, json.writeValueAsString(runner.start(tenant, day, req.rail).view()))
            }
        return ResponseEntity.status(answer.status).contentType(MediaType.APPLICATION_JSON).body(answer.body)
    }

    @GetMapping("/runs/{id}")
    fun getRun(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> {
        if (!RUN_ID.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "no such run")
        return (runner.find(tenant, id) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "no such run")).view()
    }

    /** Newest business date first; a date's bank run before its card run (ADR-0078). */
    @GetMapping("/runs")
    fun listRuns(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        if (limit !in 1..200) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit")
        // The last run seen: its date, and its rail when it is not the bank's (cursors from before ADR-0078 have none).
        val seen = cursor?.let { runCatching { String(Base64.getUrlDecoder().decode(it)).split('|') }.getOrDefault(listOf("")) }
        val before = seen?.let { date(it[0]) }
        var sql = "SELECT id FROM recon_runs WHERE tenant_id = :t"
        if (before != null) sql += " AND (business_date < :before OR (business_date = :before AND rail > :rail))"
        sql += " ORDER BY business_date DESC, rail LIMIT :n"
        var q = jdbc.sql(sql).param("t", tenant).param("n", limit + 1)
        if (before != null) q = q.param("before", before).param("rail", seen.getOrElse(1) { Runner.CARD })
        val runs = q.query(String::class.java).list().mapNotNull { runner.find(tenant, it) }
        val page = runs.take(limit)
        val next = if (runs.size >
            limit
        ) {
            Base64.getUrlEncoder().withoutPadding().encodeToString("${page.last().businessDate}|${page.last().rail}".toByteArray())
        } else {
            null
        }
        return mapOf("items" to page.map { it.view() }, "next_cursor" to next)
    }

    /** gateway-v1 `ReconciliationBreak`, plus the date and the reason codes. */
    @GetMapping("/breaks")
    fun listBreaks(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(name = "run_id", required = false) runId: String?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        if (limit !in 1..500) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit")
        if (runId != null && !RUN_ID.matches(runId)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "run_id")
        val after = cursor?.let {
            runCatching { String(Base64.getUrlDecoder().decode(it)) }.getOrNull()
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "cursor")
        }
        var sql = "SELECT * FROM recon_breaks WHERE tenant_id = :t"
        if (runId != null) sql += " AND run_id = :run"
        if (after != null) sql += " AND id > :after"
        sql += " ORDER BY id LIMIT :n"
        var q = jdbc.sql(sql).param("t", tenant).param("n", limit + 1)
        if (runId != null) q = q.param("run", runId)
        if (after != null) q = q.param("after", after)
        val rows =
            q
                .query { rs, _ ->
                    mapOf(
                        "id" to rs.getString("id"),
                        "run_id" to rs.getString("run_id"),
                        "business_date" to rs.getObject("business_date", LocalDate::class.java).toString(),
                        "end_to_end_id" to rs.getString("end_to_end_id"),
                        "payment_id" to rs.getString("payment_id"),
                        "record_kind" to rs.getString("record_kind"),
                        "kind" to rs.getString("kind"),
                        "reason" to rs.getString("reason"),
                        "exception_id" to rs.getString("exception_id"),
                        "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
                    )
                }.list()
        val page = rows.take(limit)
        val next = if (rows.size >
            limit
        ) {
            Base64.getUrlEncoder().withoutPadding().encodeToString((page.last()["id"] as String).toByteArray())
        } else {
            null
        }
        return mapOf("items" to page, "next_cursor" to next)
    }
}
