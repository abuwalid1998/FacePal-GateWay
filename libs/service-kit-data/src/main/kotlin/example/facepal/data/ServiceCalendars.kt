package example.facepal.data

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.WorkCalendar
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Instant

/** gateway-v1 `BankCalendar` (ADR-0070). [approvedAt] orders the versions; holidays are dates without their names. */
data class BankCalendar(
    @JsonProperty("approved_at") val approvedAt: String,
    @JsonProperty("time_zone") val timeZone: String,
    @JsonProperty("business_days") val businessDays: List<String>,
    val holidays: List<String>,
    @JsonProperty("work_start") val workStart: String,
    @JsonProperty("work_end") val workEnd: String,
) {
    fun calendar(): WorkCalendar = WorkCalendar.of(timeZone, businessDays, holidays, workStart, workEnd)
}

/**
 * The bank calendar a cell service counts its service levels with (BR-13, ADR-0070), handed over
 * by the dashboard through gateway-v1 `putBankCalendar` once a second administrator approved it.
 * A service that uses it creates the `bank_calendars` table in its own migration. A bank without
 * one has its service levels counted around the clock, as before.
 */
class ServiceCalendars(private val jdbc: JdbcClient, private val idempotency: IdempotentResponses) {
    private val json: ObjectMapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    fun of(tenant: String): WorkCalendar? = jdbc
        .sql("SELECT calendar FROM bank_calendars WHERE tenant_id = :t")
        .param("t", tenant)
        .query(String::class.java)
        .optional()
        .map { json.readValue<BankCalendar>(it).calendar() }
        .orElse(null)

    /**
     * Keeps [raw] if it was approved after the one in force, and answers the one in force: a late
     * retry of an older approval changes nothing. The verified [actor] and [checker] are required.
     */
    fun put(tenant: String, raw: String, actor: String?, checker: String?, key: String?): StoredResponse {
        if (key.isNullOrBlank() || key.length > 80) throw bad("IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        actor ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a change needs an acting user")
        checker ?: throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "the bank calendar needs a second person")
        if (checker == actor) throw ApiProblem(HttpStatus.FORBIDDEN, "SAME_PERSON", "the checker cannot be the maker (BR-09)")
        val body =
            try {
                json.readValue<BankCalendar>(raw)
            } catch (e: Exception) {
                throw bad("INVALID_REQUEST", "request body does not follow the contract")
            }
        val approved =
            runCatching { Instant.parse(body.approvedAt) }.getOrElse { throw bad("INVALID_REQUEST", "approved_at") }
        try {
            body.calendar()
        } catch (e: IllegalArgumentException) {
            throw bad("INVALID_REQUEST", e.message ?: "calendar")
        }
        return idempotency.execute("bank-calendar", key, tenant, IdempotentResponses.fingerprint("bank-calendar", raw)) {
            jdbc.sql(
                """
                INSERT INTO bank_calendars (tenant_id, approved_at, calendar, changed_by, approved_by)
                VALUES (:t, :at, :c, :by, :checker)
                ON CONFLICT (tenant_id) DO UPDATE SET approved_at = EXCLUDED.approved_at, calendar = EXCLUDED.calendar,
                    changed_by = EXCLUDED.changed_by, approved_by = EXCLUDED.approved_by
                WHERE bank_calendars.approved_at < EXCLUDED.approved_at
                """.trimIndent(),
            ).param("t", tenant)
                .param("at", Timestamp.from(approved))
                .param("c", json.writeValueAsString(body))
                .param("by", actor)
                .param("checker", checker)
                .update()
            StoredResponse(
                200,
                jdbc.sql("SELECT calendar FROM bank_calendars WHERE tenant_id = :t").param("t", tenant).query(String::class.java).single(),
            )
        }
    }

    private fun bad(code: String, detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, detail)
}
