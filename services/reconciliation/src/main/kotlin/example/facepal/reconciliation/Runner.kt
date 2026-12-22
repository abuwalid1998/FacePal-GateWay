package example.facepal.reconciliation

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.kit.ApiProblem
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import javax.sql.DataSource

data class Run(
    val id: String,
    val tenantId: String,
    val businessDate: LocalDate,
    val status: String,
    val attempt: Int,
    val facepalRecords: Int,
    val matched: Int,
    val breaks: Int,
    val carried: Int,
    val error: String?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val rail: String = Runner.BANK,
) {
    /** gateway-v1 `ReconciliationRun`, plus what only this service knows. */
    fun view() = mapOf(
        "id" to id,
        "tenant_id" to tenantId,
        "business_date" to businessDate.toString(),
        "rail" to rail,
        "status" to status,
        "matched" to matched,
        "breaks" to breaks,
        "carried" to carried,
        "facepal_records" to facepalRecords,
        "attempt" to attempt,
        "error" to error,
        "started_at" to startedAt.toString(),
        "finished_at" to finishedAt?.toString(),
    )
}

/**
 * One bank's reconciliation for one business date (ADR-0034, design 4.4): FacePal's records
 * from the engine are copied in beside the two files, one FULL JOIN is read back through a
 * cursor, [Matcher] decides each end-to-end ID, and the outcomes go to the engine in batches.
 * Rerunning a date replaces its breaks and repeats the outcomes, which the engine ignores when
 * already applied. Each finished attempt and each break it found is published on
 * `facepal.reconciliation.v1` through the outbox, in the transaction that records it (ADR-0038).
 */
@Component
class Runner(
    private val jdbc: JdbcClient,
    private val ds: DataSource,
    txm: PlatformTransactionManager,
    private val files: FileStore,
    private val engine: Engine,
    private val props: ReconciliationProperties,
    private val clock: Clock,
    private val executor: ExecutorService,
    private val meters: MeterRegistry,
    private val outbox: Outbox,
    private val mapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(Runner::class.java)
    private val tx = TransactionTemplate(txm)
    private val readTx = TransactionTemplate(txm).apply { isReadOnly = true }
    private val writeTx = TransactionTemplate(txm).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    private val copier = Copier(ds)

    companion object {
        const val BANK = "bank"
        const val CARD = "card"

        /** A RUNNING run older than this is taken to have died with its process. */
        private val STALE: Duration = Duration.ofMinutes(30)
        private val FACEPAL_COLUMNS = listOf("run_id", "end_to_end_id", "kind", "payment_id", "amount", "currency", "status", "settled_at")
        private val JOIN =
            """
            SELECT j.*,
                   EXISTS (SELECT 1 FROM recon_matched m WHERE m.tenant_id = ? AND m.end_to_end_id = j.e2e AND m.business_date <> ?) AS matched_before,
                   EXISTS (SELECT 1 FROM recon_breaks x WHERE x.tenant_id = ? AND x.end_to_end_id = j.e2e AND x.business_date < ?) AS broken_before
              FROM (SELECT COALESCE(f.end_to_end_id, i.end_to_end_id, b.end_to_end_id) AS e2e,
                           f.kind, f.payment_id, f.amount AS f_amount, f.currency AS f_currency, f.status AS f_status, f.settled_at,
                           i.amount AS i_amount, i.currency AS i_currency, i.status AS i_status, i.at AS i_at,
                           b.amount AS b_amount, b.currency AS b_currency, b.status AS b_status, b.at AS b_at
                      FROM (SELECT * FROM recon_facepal WHERE run_id = ?) f
                      FULL JOIN (SELECT * FROM recon_rows WHERE file_id = ?) i ON i.end_to_end_id = f.end_to_end_id
                      FULL JOIN (SELECT DISTINCT ON (end_to_end_id) * FROM recon_rows WHERE file_id IN (?, ?)
                                  ORDER BY end_to_end_id, (file_id = ?) DESC) b
                             ON b.end_to_end_id = COALESCE(f.end_to_end_id, i.end_to_end_id)) j
            """.trimIndent()
    }

    /** Claims the date and runs it on another thread; the answer is the run as it starts. */
    fun start(tenant: String, date: LocalDate, rail: String = BANK): Run {
        val run = claim(tenant, date, rail)
        executor.submit { execute(run) }
        return run
    }

    /** Claims the date and runs it here (tests, and the hand-run in operations). */
    fun runNow(tenant: String, date: LocalDate, rail: String = BANK): Run = execute(claim(tenant, date, rail))

    /** A day that cannot run because its file did not come: a FAILED run with the [code], once per day. */
    fun failed(tenant: String, date: LocalDate, rail: String, code: String): Run {
        findByDate(tenant, date, rail)?.let { if (it.status == "FAILED" && it.error == code) return it }
        return fail(claim(tenant, date, rail, filesNeeded = false), code)
    }

    fun find(tenant: String, id: String): Run? = jdbc
        .sql("SELECT * FROM recon_runs WHERE id = :id AND tenant_id = :t")
        .param("id", id)
        .param("t", tenant)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    fun findByDate(tenant: String, date: LocalDate, rail: String = BANK): Run? = jdbc
        .sql("SELECT * FROM recon_runs WHERE tenant_id = :t AND business_date = :d AND rail = :rail")
        .param("t", tenant)
        .param("d", date)
        .param("rail", rail)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun sources(rail: String) = if (rail == CARD) listOf(FileStore.ACQUIRER) else listOf("iburaq", "bank")

    /** A file arrived: start the date once its rail's files are in and it has not run (or failed). */
    fun fileArrived(tenant: String, date: LocalDate, source: String) {
        if (!props.autoRun) return
        val rail = if (source == FileStore.ACQUIRER) CARD else BANK
        if (sources(rail).any { files.find(tenant, date, it) == null }) return
        val existing = findByDate(tenant, date, rail)
        if (existing != null && existing.status != "FAILED") return
        runCatching {
            start(tenant, date, rail)
        }.onFailure { log.info("reconciliation not started tenant={} date={} reason={}", tenant, date, it.message) }
    }

    private fun claim(tenant: String, date: LocalDate, rail: String, filesNeeded: Boolean = true): Run = tx.execute {
        if (filesNeeded) {
            sources(rail).firstOrNull { files.find(tenant, date, it) == null }?.let {
                throw ApiProblem(HttpStatus.CONFLICT, "FILES_MISSING", "the $it file for $date has not arrived")
            }
        }
        val now = clock.instant()
        val existing =
            jdbc
                .sql("SELECT * FROM recon_runs WHERE tenant_id = :t AND business_date = :d AND rail = :rail FOR UPDATE")
                .param("t", tenant)
                .param("d", date)
                .param("rail", rail)
                .query { rs, _ -> row(rs) }
                .optional()
                .orElse(null)
        if (existing == null) {
            val id = Ids.new("rcr", now)
            jdbc
                .sql(
                    "INSERT INTO recon_runs (id, tenant_id, business_date, rail, status, started_at) VALUES (:id, :t, :d, :rail, 'RUNNING', :now)",
                ).param("id", id)
                .param("rail", rail)
                .param("t", tenant)
                .param("d", date)
                .param("now", Timestamp.from(now))
                .update()
        } else {
            if (existing.status == "RUNNING" && existing.startedAt.plus(STALE).isAfter(now)) {
                throw ApiProblem(HttpStatus.CONFLICT, "RUN_IN_PROGRESS", "$date is being reconciled")
            }
            for (t in listOf("recon_facepal", "recon_breaks", "recon_matched")) {
                jdbc.sql("DELETE FROM $t WHERE run_id = :id").param("id", existing.id).update()
            }
            jdbc
                .sql(
                    """
                    UPDATE recon_runs SET status = 'RUNNING', attempt = attempt + 1, facepal_records = 0, matched = 0, breaks = 0,
                           carried = 0, error = NULL, started_at = :now, finished_at = NULL WHERE id = :id
                    """.trimIndent(),
                ).param("now", Timestamp.from(now))
                .param("id", existing.id)
                .update()
        }
        findByDate(tenant, date, rail)!!
    }!!

    private fun execute(run: Run): Run {
        val started = System.nanoTime()
        return try {
            val zone = props.zoneId
            val dayStart = run.businessDate.atStartOfDay(zone).toInstant()
            val nextDay = run.businessDate.plusDays(1).atStartOfDay(zone).toInstant()
            val records = loadFacePal(run, dayStart.minus(Duration.ofDays(1)), nextDay.plus(props.carryWindow))
            // A card settles days after its authorisation; an iBURAQ transfer the same day (ADR-0078).
            val lateFrom = if (run.rail == CARD) nextDay.minus(props.cardSettlement) else nextDay.minus(props.carryWindow)
            val counts = match(run, lateFrom)
            val status = if (counts.breaks > 0) "BREAKS" else "MATCHED"
            tx.executeWithoutResult {
                jdbc
                    .sql(
                        """
                        UPDATE recon_runs SET status = :s, facepal_records = :f, matched = :m, breaks = :b, carried = :c, finished_at = :now
                        WHERE id = :id
                        """.trimIndent(),
                    ).param("s", status)
                    .param("f", records)
                    .param("m", counts.matched)
                    .param("b", counts.breaks)
                    .param("c", counts.carried)
                    .param("now", Timestamp.from(clock.instant()))
                    .param("id", run.id)
                    .update()
                finished(run, status, records, counts.matched, counts.breaks, counts.carried, null)
            }
            meters.timer("reconciliation_run_seconds", "status", status).record(Duration.ofNanos(System.nanoTime() - started))
            log.info(
                "reconciliation finished run_id={} tenant={} date={} status={} matched={} breaks={} carried={}",
                run.id,
                run.tenantId,
                run.businessDate,
                status,
                counts.matched,
                counts.breaks,
                counts.carried,
            )
            find(run.tenantId, run.id)!!
        } catch (e: Exception) {
            val code = if (e is EngineUnavailable) {
                "ENGINE_UNAVAILABLE"
            } else if (e is FileProblem) {
                "INVALID_ENGINE_RECORDS"
            } else {
                "RUN_FAILED"
            }
            log.error("reconciliation failed run_id={} tenant={} date={} code={}", run.id, run.tenantId, run.businessDate, code, e)
            fail(run, code)
        }
    }

    private fun fail(run: Run, code: String): Run {
        tx.executeWithoutResult {
            jdbc
                .sql("UPDATE recon_runs SET status = 'FAILED', error = :e, finished_at = :now WHERE id = :id")
                .param("e", code)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", run.id)
                .update()
            val failed = find(run.tenantId, run.id)!!
            finished(run, "FAILED", failed.facepalRecords, failed.matched, failed.breaks, failed.carried, code)
        }
        meters.counter("reconciliation_runs_failed_total").increment()
        return find(run.tenantId, run.id)!!
    }

    private fun loadFacePal(run: Run, from: Instant, to: Instant): Int {
        var n = 0L
        engine.records(run.tenantId, from, to, run.rail) { input ->
            n =
                writeTx.execute {
                    copier.copy(
                        "recon_facepal",
                        FACEPAL_COLUMNS,
                        Parsers.facepal(input).map {
                            val r = it.record
                            listOf(run.id, it.endToEndId, r.kind, r.paymentId, r.amount, r.currency, r.status, r.settledAt?.toString())
                        },
                    )
                }!!
        }
        return n.toInt()
    }

    private data class Counts(var matched: Int = 0, var breaks: Int = 0, var carried: Int = 0)

    private data class Pending(val joined: Joined, val decision: Decision)

    private fun match(run: Run, carryFrom: Instant): Counts {
        val card = run.rail == CARD
        // For cards the acquirers' rows take iBURAQ's place and the bank has none (ADR-0078).
        val ib = files.find(run.tenantId, run.businessDate, if (card) FileStore.ACQUIRER else "iburaq")!!.id
        val bk = if (card) "" else files.find(run.tenantId, run.businessDate, "bank")!!.id
        // A payment carried past midnight was booked by the bank the day before (ADR-0034).
        val bkBefore = if (card) "" else files.find(run.tenantId, run.businessDate.minusDays(1), "bank")?.id ?: bk
        val counts = Counts()
        var pending = ArrayList<Pending>(props.batchSize)
        var batch = 0
        val inFlight = InFlight(executor, props.outcomesInFlight)
        val cursor = JdbcTemplate(ds).apply { fetchSize = 10_000 }
        readTx.executeWithoutResult {
            cursor.query(
                JOIN,
                { rs ->
                    val j = joined(rs)
                    val d = if (card) Matcher.decideCard(j, carryFrom) else Matcher.decide(j, carryFrom)
                    when (d) {
                        Decision.Skip -> {}
                        Decision.Carry -> counts.carried++
                        is Decision.Match -> {
                            counts.matched++
                            pending += Pending(j, d)
                        }
                        is Decision.Break -> {
                            counts.breaks++
                            pending += Pending(j, d)
                            meters.counter("reconciliation_breaks_total", "kind", d.kind).increment()
                        }
                    }
                    if (pending.size >= props.batchSize) {
                        val items = pending
                        val n = ++batch
                        inFlight.submit { flush(run, n, items) }
                        pending = ArrayList(props.batchSize)
                    }
                },
                run.tenantId, run.businessDate, run.tenantId, run.businessDate, run.id, ib, bk, bkBefore, bk,
            )
        }
        if (pending.isNotEmpty()) {
            val items = pending
            val n = ++batch
            inFlight.submit { flush(run, n, items) }
        }
        inFlight.await()
        return counts
    }

    /**
     * Up to [limit] batches at the engine at once (V.6): the cursor keeps reading while they are
     * out. [await] waits for all of them and rethrows the first failure, which fails the run.
     */
    private class InFlight(private val executor: ExecutorService, limit: Int) {
        private val slots = Semaphore(limit)
        private val futures = ArrayList<Future<*>>()

        fun submit(work: () -> Unit) {
            slots.acquire()
            futures +=
                executor.submit {
                    try {
                        work()
                    } finally {
                        slots.release()
                    }
                }
        }

        fun await() {
            var failure: Throwable? = null
            for (f in futures) {
                try {
                    f.get()
                } catch (e: ExecutionException) {
                    if (failure == null) failure = e.cause ?: e
                }
            }
            failure?.let { throw it }
        }
    }

    /** One batch: the engine first (repeat-safe), then the breaks with their EX-07 IDs and the matches. */
    private fun flush(run: Run, batch: Int, items: List<Pending>) {
        val final = items.filter { (it.decision as? Decision.Match)?.finalise == true }.map { it.joined.facepal!!.paymentId }
        val breaks =
            items
                .filter { it.decision is Decision.Break && it.joined.facepal?.kind == "payment" }
                .map { BreakOutcome(it.joined.facepal!!.paymentId, (it.decision as Decision.Break).kind) }
        val applied =
            if (final.isEmpty() && breaks.isEmpty()) {
                Applied()
            } else {
                retry { engine.apply(run.tenantId, Outcomes(run.id, final, breaks), "${run.id}-a${run.attempt}-b$batch") }
            }
        if (applied.refused.isNotEmpty()) log.warn("engine refused run_id={} count={}", run.id, applied.refused.size)
        val now = Timestamp.from(clock.instant())
        writeTx.executeWithoutResult {
            for (p in items) {
                val f = p.joined.facepal
                when (val d = p.decision) {
                    is Decision.Break -> {
                        val breakId = Ids.new("rcb", clock.instant())
                        val exceptionId = f?.let { applied.exceptions[it.paymentId] }
                        jdbc
                            .sql(
                                """
                                INSERT INTO recon_breaks (id, run_id, tenant_id, business_date, end_to_end_id, record_kind, payment_id, kind, reason,
                                                          exception_id, created_at)
                                VALUES (:id, :run, :t, :d, :e2e, :rk, :pay, :kind, :reason, :ex, :now)
                                """.trimIndent(),
                            ).param("id", breakId)
                            .param("run", run.id)
                            .param("t", run.tenantId)
                            .param("d", run.businessDate)
                            .param("e2e", p.joined.endToEndId)
                            .param("rk", f?.kind, java.sql.Types.VARCHAR)
                            .param("pay", f?.paymentId, java.sql.Types.VARCHAR)
                            .param("kind", d.kind)
                            .param("reason", d.reason)
                            .param("ex", exceptionId, java.sql.Types.VARCHAR)
                            .param("now", now)
                            .update()
                        val j = p.joined
                        publish(
                            run,
                            "RECONCILIATION_BREAK_FOUND",
                            mapOf(
                                "break_id" to breakId,
                                "end_to_end_id" to j.endToEndId,
                                "payment_id" to f?.paymentId,
                                "record_kind" to f?.kind,
                                "kind" to d.kind,
                                "amount" to (f?.amount ?: j.iburaq?.amount ?: j.bank?.amount),
                                "currency" to (f?.currency ?: j.iburaq?.currency ?: j.bank?.currency),
                                "exception_id" to exceptionId,
                            ),
                        )
                    }
                    is Decision.Match ->
                        jdbc
                            .sql(
                                """
                                INSERT INTO recon_matched (tenant_id, end_to_end_id, business_date, run_id) VALUES (:t, :e2e, :d, :run)
                                ON CONFLICT (tenant_id, end_to_end_id) DO NOTHING
                                """.trimIndent(),
                            ).param("t", run.tenantId)
                            .param("e2e", p.joined.endToEndId)
                            .param("d", run.businessDate)
                            .param("run", run.id)
                            .update()
                    else -> {}
                }
            }
        }
    }

    /** `reconciliation.run_finished`, inside the transaction that records the end of the attempt. */
    private fun finished(run: Run, status: String, records: Int, matched: Int, breaks: Int, carried: Int, error: String?) = publish(
        run,
        "RECONCILIATION_RUN_FINISHED",
        mapOf(
            "status" to status,
            "facepal_records" to records,
            "matched" to matched,
            "breaks" to breaks,
            "carried" to carried,
            "error" to error,
        ),
    )

    /** One event of contracts/events/reconciliation.avsc, keyed by the run ID (ADR-0038). */
    private fun publish(run: Run, type: String, fields: Map<String, Any?>) {
        val payload =
            linkedMapOf<String, Any?>(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to run.tenantId,
                "traceparent" to null,
                "type" to type,
                "run_id" to run.id,
                "attempt" to run.attempt,
                "business_date" to run.businessDate.toString(),
                "rail" to run.rail,
            )
        payload.putAll(fields)
        outbox.write(OutboxEvent("facepal.reconciliation.v1", run.tenantId, run.id, type, mapper.writeValueAsString(payload)))
    }

    private fun <T> retry(work: () -> T): T {
        var last: Exception? = null
        for (attempt in 0 until 4) {
            try {
                return work()
            } catch (e: Exception) {
                last = e
                Thread.sleep(200L shl attempt)
            }
        }
        throw EngineUnavailable(last?.message ?: "engine")
    }

    private fun joined(rs: ResultSet): Joined {
        fun file(prefix: String) = rs.getString("${prefix}_status")?.let {
            FileRecord(
                rs.getString("${prefix}_amount"),
                rs.getString("${prefix}_currency"),
                it,
                rs.getTimestamp("${prefix}_at").toInstant(),
            )
        }
        val f =
            rs.getString("kind")?.let {
                FacePalRecord(
                    it,
                    rs.getString("payment_id"),
                    rs.getString("f_amount"),
                    rs.getString("f_currency"),
                    rs.getString("f_status"),
                    rs.getTimestamp("settled_at")?.toInstant(),
                )
            }
        return Joined(rs.getString("e2e"), f, file("i"), file("b"), rs.getBoolean("matched_before"), rs.getBoolean("broken_before"))
    }

    private fun row(rs: ResultSet) = Run(
        id = rs.getString("id"),
        tenantId = rs.getString("tenant_id"),
        businessDate = rs.getObject("business_date", LocalDate::class.java),
        status = rs.getString("status"),
        attempt = rs.getInt("attempt"),
        facepalRecords = rs.getInt("facepal_records"),
        matched = rs.getInt("matched"),
        breaks = rs.getInt("breaks"),
        carried = rs.getInt("carried"),
        error = rs.getString("error"),
        startedAt = rs.getTimestamp("started_at").toInstant(),
        finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
        rail = rs.getString("rail"),
    )
}
