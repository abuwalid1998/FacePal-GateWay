package example.facepal.reconciliation

import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.io.InputStream
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** What the acquirers settled of a bank's card payments, from the token service (ADR-0078). */
interface Settlements {
    sealed interface Answer {
        /** No card of the bank has paid lately: there is nothing to reconcile. */
        data object None : Answer

        /** The file was read. */
        data object Read : Answer

        /** Not now; [code] is the token service's, for the run's error. */
        data class NotYet(val code: String) : Answer
    }

    fun fetch(tenant: String, date: LocalDate, read: (InputStream) -> Unit): Answer
}

class HttpSettlements(private val client: RestClient) : Settlements {
    override fun fetch(tenant: String, date: LocalDate, read: (InputStream) -> Unit): Settlements.Answer = client
        .get()
        .uri("/internal/v1/card-settlements/{date}", date.toString())
        .header(HttpEngine.TENANT, tenant)
        .accept(MediaType("text", "csv"), MediaType.APPLICATION_PROBLEM_JSON)
        .exchange { _, res ->
            when (res.statusCode.value()) {
                200 -> {
                    res.body.use(read)
                    Settlements.Answer.Read
                }
                204 -> Settlements.Answer.None
                409 -> Settlements.Answer.NotYet("SETTLEMENT_NOT_READY")
                502 -> Settlements.Answer.NotYet("SETTLEMENT_INVALID")
                else -> Settlements.Answer.NotYet("ACQUIRER_UNAVAILABLE")
            }
        }!!
}

/**
 * Starts each bank's card run (ADR-0078). There is no arrival to wait for, so it asks every
 * [ReconciliationProperties.cardEvery] for the last [ReconciliationProperties.cardDays] days that
 * have no finished run. Until [ReconciliationProperties.cardDeadline] a file that is not there is
 * only asked for again; after it the day gets a FAILED run, which the dashboard shows and the
 * next ask repeats.
 */
class CardRuns(
    private val runner: Runner,
    private val files: FileStore,
    private val settlements: Settlements,
    private val tenants: Tenants,
    private val props: ReconciliationProperties,
    private val clock: Clock,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(CardRuns::class.java)
    private var timer: ScheduledExecutorService? = null

    fun start() {
        val every = props.cardEvery.toSeconds()
        if (every <= 0) return
        timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "card-settlement").apply { isDaemon = true } }.apply {
            scheduleWithFixedDelay({ sweep() }, every, every, TimeUnit.SECONDS)
        }
    }

    override fun close() {
        timer?.shutdownNow()
    }

    fun sweep() {
        val now = clock.instant().atZone(props.zoneId)
        for (tenant in tenants.ids.sorted()) {
            for (back in props.cardDays downTo 1) {
                val day = now.toLocalDate().minusDays(back.toLong())
                val late = back > 1 || !now.toLocalTime().isBefore(LocalTime.parse(props.cardDeadline))
                runCatching { reconcile(tenant, day, late) }
                    .onFailure { log.warn("card settlement not reconciled tenant={} date={} reason={}", tenant, day, it.message) }
            }
        }
    }

    /** The day's run, or null when it is not time yet or the bank's cards paid nobody. */
    fun reconcile(tenant: String, date: LocalDate, late: Boolean = true): Run? {
        val existing = runner.findByDate(tenant, date, Runner.CARD)
        if (existing != null && existing.status != "FAILED") return existing
        return when (val answer = file(tenant, date)) {
            Settlements.Answer.None -> null
            is Settlements.Answer.NotYet -> if (late) runner.failed(tenant, date, Runner.CARD, answer.code) else null
            Settlements.Answer.Read -> runner.runNow(tenant, date, Runner.CARD)
        }
    }

    /** The day's file, from the token service unless it is already here (an operator may have put it). */
    fun file(tenant: String, date: LocalDate): Settlements.Answer = if (files.find(tenant, date, FileStore.ACQUIRER) != null) {
        Settlements.Answer.Read
    } else {
        settlements.fetch(tenant, date) { files.load(tenant, date, FileStore.ACQUIRER, "acquirer-$date", it) }
    }
}
