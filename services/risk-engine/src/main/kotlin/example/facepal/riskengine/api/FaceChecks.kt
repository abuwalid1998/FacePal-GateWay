package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.riskengine.scoring.Decision
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** gateway-v1 listFaceChecks filters (FC-01, FC-03); every one optional, all combine. */
data class FaceCheckFilter(
    val results: List<String> = emptyList(),
    val fraudTypes: List<String> = emptyList(),
    val fraudOnly: Boolean = false,
    val deviceModel: String? = null,
    val sdkVersion: String? = null,
    val from: Instant? = null,
    val to: Instant? = null,
    val scores: Map<String, ClosedFloatingPointRange<Double>> = emptyMap(),
    /** CU-02, CU-05 (ADR-0043): only these devices, the customer's as the FPID vault lists them. */
    val deviceIds: List<String> = emptyList(),
)

/**
 * The bank's face checks (ADR-0040): one row per check, written in the same transaction as the
 * assessment or the failure it belongs to, so it is listed as soon as the phone has its answer
 * and a retried call never adds a second one. Scores and context only.
 */
class FaceChecks(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    /** An approval the trust engine accepted: the risk engine's action decides the result. */
    fun recordAssessed(b: AssessmentRequest, d: Decision, now: Instant) {
        val blocked = d.action == "DECLINE" && d.declineCode != "LIMIT_EXCEEDED"
        val (result, reason) = when {
            d.action == "STEP_UP" -> "step_up" to "STEP_UP_REQUIRED"
            blocked -> "blocked" to d.declineCode
            else -> "passed" to null
        }
        insert(b.tenantId, b.paymentId, b.deviceId, now, result, reason, null, d.fraudType, b.faceCheck)
    }

    /** A refusal of the evidence; [fraudType] as reported (FF-08 once the device repeats). */
    fun recordRefused(b: FaceCheckFailure, fraudType: String?, now: Instant) {
        val code = b.code.substringBefore(':')
        val result = if (code in DEVICE_REFUSALS) "blocked" else "failed"
        insert(b.tenantId, b.paymentId, b.deviceId, now, result, code, FAILED_STEP[code] ?: "signing", fraudType, b.faceCheck)
    }

    fun list(tenant: String, f: FaceCheckFilter, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..500) throw invalid("limit")
        var sql = "SELECT * FROM face_checks WHERE tenant_id = :t"
        val params = mutableMapOf<String, Any>("t" to tenant)
        if (f.results.isNotEmpty()) {
            sql += " AND result IN (:results)"
            params["results"] = f.results
        }
        if (f.fraudTypes.isNotEmpty()) {
            sql += " AND fraud_type IN (:types)"
            params["types"] = f.fraudTypes
        }
        if (f.fraudOnly) sql += " AND fraud_type IS NOT NULL"
        if (f.deviceIds.isNotEmpty()) {
            sql += " AND device_id IN (:devices)"
            params["devices"] = f.deviceIds
        }
        f.deviceModel?.let {
            sql += " AND device_model = :model"
            params["model"] = it
        }
        f.sdkVersion?.let {
            sql += " AND sdk_version = :sdk"
            params["sdk"] = it
        }
        f.from?.let {
            sql += " AND created_at >= :from"
            params["from"] = Timestamp.from(it)
        }
        f.to?.let {
            sql += " AND created_at < :to"
            params["to"] = Timestamp.from(it)
        }
        for ((score, range) in f.scores) {
            // Column names come from SCORE_COLUMNS only, never from the request.
            val column = SCORE_COLUMNS.getValue(score)
            sql += " AND $column BETWEEN :${score}_min AND :${score}_max"
            params["${score}_min"] = range.start
            params["${score}_max"] = range.endInclusive
        }
        cursor?.let {
            val (at, id) = decodeCursor(it)
            sql += " AND (created_at, id) < (:at, :after)"
            params["at"] = Timestamp.from(at)
            params["after"] = id
        }
        sql += " ORDER BY created_at DESC, id DESC LIMIT :n"
        params["n"] = limit + 1
        val rows = jdbc.sql(sql).params(params).query { rs, _ -> rs.view() to rs.getTimestamp("created_at").toInstant() }.list()
        val page = rows.take(limit)
        val next = if (rows.size > limit) page.last().let { (v, at) -> encodeCursor(at, v["id"] as String) } else null
        return mapOf("items" to page.map { it.first }, "next_cursor" to next)
    }

    fun get(tenant: String, id: String): Map<String, Any?> = jdbc
        .sql("SELECT * FROM face_checks WHERE id = :id AND tenant_id = :t")
        .param("id", id)
        .param("t", tenant)
        .query { rs, _ -> rs.view() }
        .optional()
        .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "FACE_CHECK_NOT_FOUND", "no such face check") }

    /** FC-06. The label is kept on the check and written as face_check.labelled for training. */
    fun label(tenant: String, id: String, label: String, note: String?, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("face-check-label", key, tenant, fingerprint) {
            if (label !in LABELS) throw invalid("label")
            if ((note?.length ?: 0) > 500) throw invalid("note")
            val now = clock.instant()
            val n = jdbc
                .sql("UPDATE face_checks SET label = :l, label_note = :note, labelled_at = :at WHERE id = :id AND tenant_id = :t")
                .param("l", label).param("note", note).param("at", Timestamp.from(now)).param("id", id).param("t", tenant)
                .update()
            if (n == 0) throw ApiProblem(HttpStatus.NOT_FOUND, "FACE_CHECK_NOT_FOUND", "no such face check")
            val check = get(tenant, id)

            @Suppress("UNCHECKED_CAST")
            val scores = (check["scores"] as Map<String, Any?>?).orEmpty()
            outbox.write(
                OutboxEvent(
                    "facepal.face_check.v1",
                    tenant,
                    check["device_id"] as String,
                    "FACE_CHECK_LABELLED",
                    mapper.writeValueAsString(
                        mapOf(
                            "id" to Ids.new("evt"),
                            "occurred_at" to now.toEpochMilli(),
                            "tenant_id" to tenant,
                            "traceparent" to TraceHolder.get(),
                            "type" to "FACE_CHECK_LABELLED",
                            "check_id" to id,
                            "payment_id" to check["payment_id"],
                            "device_id" to check["device_id"],
                            "result" to check["result"],
                            "fraud_type" to check["fraud_type"],
                            "match_score" to scores["match"],
                            "liveness_score" to scores["liveness"],
                            "rppg_score" to scores["rppg"],
                            "deepfake_score" to scores["deepfake"],
                            "camera_integrity" to check["camera_integrity"],
                            "attestation" to check["attestation"],
                            "sdk_version" to check["sdk_version"],
                            "settings_version" to settingsVersion(id),
                            "model_version" to check["model_version"],
                            // The note stays on the record: it is free text, never in an event.
                            "label" to label,
                        ),
                    ),
                    TraceHolder.get(),
                ),
            )
            StoredResponse(200, mapper.writeValueAsString(check))
        }

    /** FC-04: counts for a period (default the last 24 hours); the dashboard computes the rates. */
    fun stats(tenant: String, from: Instant?, to: Instant?): Map<String, Any?> {
        val end = to ?: clock.instant()
        val start = from ?: end.minus(Duration.ofDays(1))
        if (!start.isBefore(end) || Duration.between(start, end) > Duration.ofDays(400)) throw invalid("from")
        val where = "tenant_id = :t AND created_at >= :from AND created_at < :to"

        fun q(sql: String) = jdbc.sql(sql).param("t", tenant).param("from", Timestamp.from(start)).param("to", Timestamp.from(end))

        fun counts(column: String): Map<String, Long> =
            q("SELECT $column, count(*) FROM face_checks WHERE $where AND $column IS NOT NULL GROUP BY $column ORDER BY $column")
                .query { rs, _ -> rs.getString(1) to rs.getLong(2) }.list().toMap()

        fun by(column: String): List<Map<String, Any>> = q(
            """
            SELECT $column, count(*),
                   count(*) FILTER (WHERE result IN ('failed', 'blocked')),
                   count(*) FILTER (WHERE fraud_type IS NOT NULL)
            FROM face_checks WHERE $where AND $column IS NOT NULL
            GROUP BY $column ORDER BY count(*) DESC, $column LIMIT 50
            """.trimIndent(),
        ).query { rs, _ -> mapOf("key" to rs.getString(1), "total" to rs.getLong(2), "failed" to rs.getLong(3), "fraud" to rs.getLong(4)) }
            .list()
        val byResult = counts("result")
        return mapOf(
            "from" to start.toString(),
            "to" to end.toString(),
            "total" to byResult.values.sum(),
            "by_result" to byResult,
            "by_failed_step" to counts("failed_step"),
            "by_fraud_type" to counts("fraud_type"),
            "by_device_model" to by("device_model"),
            "by_sdk_version" to by("sdk_version"),
        )
    }

    /**
     * IN-09 (ADR-0062): the bank's phones with a check FacePal could read in the last [DEVICE_DAYS]
     * days, each counted once by its latest such check. Counts only: no device is named.
     */
    fun deviceSummary(tenant: String): Map<String, Any?> {
        val now = clock.instant()
        val latest =
            """
            SELECT DISTINCT ON (device_id) device_id, settings_version, sdk_version FROM face_checks
            WHERE tenant_id = :t AND created_at >= :since AND match_score IS NOT NULL
            ORDER BY device_id, created_at DESC, id DESC
            """.trimIndent()

        fun q(sql: String) = jdbc.sql(sql).param("t", tenant).param("since", Timestamp.from(now.minus(Duration.ofDays(DEVICE_DAYS))))
        val bySettings = q(
            "SELECT settings_version, count(*) FROM ($latest) l WHERE settings_version IS NOT NULL GROUP BY 1 ORDER BY 1 DESC LIMIT 50",
        ).query { rs, _ -> mapOf("version" to rs.getInt(1), "devices" to rs.getLong(2)) }.list()
        val bySdk = q(
            "SELECT sdk_version, count(*) FROM ($latest) l WHERE sdk_version IS NOT NULL GROUP BY 1 ORDER BY 2 DESC, 1 DESC LIMIT 50",
        ).query { rs, _ -> mapOf("sdk_version" to rs.getString(1), "devices" to rs.getLong(2)) }.list()
        val (devices, unreported) = q(
            "SELECT count(*), count(*) FILTER (WHERE settings_version IS NULL) FROM ($latest) l",
        ).query { rs, _ -> rs.getLong(1) to rs.getLong(2) }.single()
        return linkedMapOf(
            "as_of" to now.toString(),
            "days" to DEVICE_DAYS,
            "devices" to devices,
            "by_settings_version" to bySettings,
            "not_reported" to unreported,
            "by_sdk_version" to bySdk,
        )
    }

    /** ADR-0062: kept with the check but not part of the dashboard's view of it. */
    private fun settingsVersion(id: String): Int? = jdbc.sql("SELECT settings_version FROM face_checks WHERE id = :id").param("id", id)
        .query { rs, _ -> rs.getInt(1).takeUnless { rs.wasNull() } }.optional().orElse(null)

    private fun insert(
        tenant: String,
        paymentId: String?,
        deviceId: String,
        now: Instant,
        result: String,
        reason: String?,
        step: String?,
        fraudType: String?,
        fc: FaceCheckScores?,
    ) {
        jdbc.sql(
            """
            INSERT INTO face_checks (id, tenant_id, payment_id, device_id, created_at, result, reason_code, failed_step, fraud_type,
              match_score, liveness_score, rppg_score, deepfake_score, rppg_pulse, camera_integrity, attestation, rooted,
              model_version, sdk_version, device_model, os_version, durations_ms, settings_version)
            VALUES (:id, :t, :p, :d, :at, :result, :reason, :step, :ff, :match, :liveness, :rppg, :deepfake, :pulse, :camera,
              :attestation, :rooted, :model, :sdk, :device_model, :os, :durations, :settings)
            """.trimIndent(),
        ).param("id", Ids.new("fc", now)).param("t", tenant).param("p", paymentId).param("d", deviceId)
            .param("at", Timestamp.from(now)).param("result", result).param("reason", reason).param("step", step)
            .param("ff", fraudType).param("match", fc?.matchScore).param("liveness", fc?.livenessScore).param("rppg", fc?.rppgScore)
            .param("deepfake", fc?.deepfakeScore).param("pulse", fc?.rppgPulse).param("camera", fc?.cameraIntegrity)
            .param("attestation", fc?.attestation).param("rooted", fc?.rooted).param("model", fc?.modelVersion)
            .param("sdk", fc?.sdkVersion).param("device_model", fc?.deviceModel).param("os", fc?.osVersion)
            .param("durations", fc?.durationsMs?.let { mapper.writeValueAsString(it) })
            .param("settings", fc?.settingsVersion)
            .update()
    }

    private fun ResultSet.view(): Map<String, Any?> {
        fun score(c: String): Double? = getDouble(c).takeUnless { wasNull() }

        fun flag(c: String): Boolean? = getBoolean(c).takeUnless { wasNull() }
        val scores = mapOf(
            "match" to score("match_score"),
            "liveness" to score("liveness_score"),
            "rppg" to score("rppg_score"),
            "deepfake" to score("deepfake_score"),
        ).filterValues { it != null }
        val model = getString("device_model")
        return mapOf(
            "id" to getString("id"),
            "created_at" to getTimestamp("created_at").toInstant().toString(),
            "payment_id" to getString("payment_id"),
            "device_id" to getString("device_id"),
            "result" to getString("result"),
            "reason_code" to getString("reason_code"),
            "failed_step" to getString("failed_step"),
            "fraud_type" to getString("fraud_type"),
            "scores" to scores.ifEmpty { null },
            "rppg_pulse" to flag("rppg_pulse"),
            "camera_integrity" to getString("camera_integrity"),
            "attestation" to getString("attestation"),
            "device" to model?.let { mapOf("model" to it, "os_version" to getString("os_version"), "rooted" to flag("rooted")) },
            "model_version" to getString("model_version"),
            "sdk_version" to getString("sdk_version"),
            "durations_ms" to getString("durations_ms")?.let { mapper.readValue<Map<String, Long>>(it) },
            "label" to getString("label"),
            "labelled_at" to getTimestamp("labelled_at")?.toInstant()?.toString(),
        ).filterValues { it != null }
    }

    private fun encodeCursor(at: Instant, id: String) =
        Base64.getUrlEncoder().withoutPadding().encodeToString("${at.toEpochMilli()}|$id".toByteArray())

    private fun decodeCursor(c: String): Pair<Instant, String> = runCatching {
        val (ms, id) = String(Base64.getUrlDecoder().decode(c)).split('|', limit = 2)
        Instant.ofEpochMilli(ms.toLong()) to id.also { require(ID.matches(it)) }
    }.getOrElse { throw invalid("cursor") }

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val DEVICE_DAYS = 30L
        val RESULTS = setOf("passed", "step_up", "failed", "blocked")
        val FRAUD_TYPES = (1..9).map { "FF-0$it" }.toSet()
        val LABELS = setOf("genuine", "confirmed_fraud")
        val SCORE_COLUMNS = mapOf("match" to "match_score", "liveness" to "liveness_score", "deepfake" to "deepfake_score")
        val ID = Regex("^fc_[0-9A-HJKMNP-TV-Z]{26}$")

        /** The device or its camera was refused: the check is blocked, not failed (ADR-0040). */
        private val DEVICE_REFUSALS = setOf("EVIDENCE_ATTESTATION_FAILED", "EVIDENCE_DEVICE_ROOTED", "EVIDENCE_CAMERA_NOT_REAL")

        /** FC-02: the SDK step each refusal names; anything else about the record is `signing`. */
        private val FAILED_STEP = mapOf(
            "EVIDENCE_CAMERA_NOT_REAL" to "capture",
            "EVIDENCE_LIVENESS_LOW" to "geometry",
            "EVIDENCE_RPPG_LOW" to "rppg",
            "EVIDENCE_DEEPFAKE_HIGH" to "deepfake",
            "EVIDENCE_MATCH_LOW" to "match",
        )
    }
}
