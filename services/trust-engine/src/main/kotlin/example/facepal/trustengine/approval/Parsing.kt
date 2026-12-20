package example.facepal.trustengine.approval

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.JsonNodeType
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** Input that does not follow its contract. [field] names the first offending member. */
class FormatException(val field: String, message: String) : RuntimeException("$field: $message")

/**
 * Strict JSON for signed and hashed input: duplicate member names refused (two parsers must
 * never read the same bytes differently), big decimals kept exact, nothing coerced.
 */
internal object StrictJson {
    private val mapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(JsonParser.Feature.ALLOW_COMMENTS)
            .build()

    fun objectOf(bytes: ByteArray, what: String, maxBytes: Int): Fields {
        if (bytes.size > maxBytes) throw FormatException(what, "larger than $maxBytes bytes")
        val node =
            try {
                mapper.readTree(bytes)
            } catch (e: Exception) {
                throw FormatException(what, "not JSON")
            }
        if (node == null || !node.isObject) throw FormatException(what, "not a JSON object")
        return Fields(node, what)
    }
}

/** Reads members of one JSON object, enforcing the contract's rules for each. */
internal class Fields(private val node: JsonNode, private val prefix: String) {
    private val read = mutableSetOf<String>()

    private fun get(name: String, required: Boolean): JsonNode? {
        read += name
        val v = node.get(name)
        if (v == null && required) throw FormatException(path(name), "missing")
        return v
    }

    private fun path(name: String) = if (prefix.isEmpty()) name else "$prefix.$name"

    fun string(name: String, pattern: Regex? = null, min: Int = 1, max: Int, required: Boolean = true): String? {
        val v = get(name, required) ?: return null
        if (v.nodeType != JsonNodeType.STRING) throw FormatException(path(name), "must be a string")
        val s = v.textValue()
        if (s.length < min || s.length > max) throw FormatException(path(name), "length out of range")
        if (pattern != null && !pattern.matches(s)) throw FormatException(path(name), "bad format")
        return s
    }

    fun req(name: String, pattern: Regex? = null, min: Int = 1, max: Int): String = string(name, pattern, min, max)!!

    fun instant(name: String): Instant {
        val s = req(name, DATE_TIME, max = 40)
        return try {
            OffsetDateTime.parse(s).toInstant()
        } catch (e: DateTimeParseException) {
            throw FormatException(path(name), "not an RFC 3339 date-time")
        }
    }

    fun boolean(name: String, required: Boolean = true): Boolean? {
        val v = get(name, required) ?: return null
        if (v.nodeType != JsonNodeType.BOOLEAN) throw FormatException(path(name), "must be a boolean")
        return v.booleanValue()
    }

    fun integer(name: String, required: Boolean = true, min: Long = 0): Long? {
        val v = get(name, required) ?: return null
        if (!v.isIntegralNumber || !v.canConvertToLong()) throw FormatException(path(name), "must be an integer")
        if (v.longValue() < min) throw FormatException(path(name), "below $min")
        return v.longValue()
    }

    fun score(name: String): BigDecimal {
        val v = get(name, true)!!
        if (!v.isNumber) throw FormatException(path(name), "must be a number")
        val d = v.decimalValue()
        if (d < BigDecimal.ZERO || d > BigDecimal.ONE) throw FormatException(path(name), "must be between 0 and 1")
        return d
    }

    fun oneOf(name: String, values: Set<String>): String {
        val s = req(name, max = 40)
        if (s !in values) throw FormatException(path(name), "unexpected value")
        return s
    }

    fun obj(name: String, required: Boolean = true): Fields? {
        val v = get(name, required) ?: return null
        if (!v.isObject) throw FormatException(path(name), "must be an object")
        return Fields(v, path(name))
    }

    /** Called last: anything not read is not in the contract (additionalProperties: false). */
    fun noOthers() {
        node.fieldNames().forEach { if (it !in read) throw FormatException(path(it), "not allowed") }
    }

    companion object {
        // RFC 3339 with an explicit offset; java.time rejects impossible dates.
        val DATE_TIME = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?(Z|[+-]\\d{2}:\\d{2})$")
    }
}

/** The signed approval challenge, contracts/challenge.schema.json (ADR-0007). */
data class Challenge(
    val requestId: String,
    val tenantId: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val merchantName: String,
    val terminalId: String,
    val sourceAccountRef: String,
    val nonce: String,
    val issuedAt: Instant,
    val signedAt: Instant,
    val deviceId: String,
    val keyId: String,
    val livenessEvidenceSha256: String,
    val stepUp: Boolean,
) {
    companion object {
        const val MAX_BYTES = 4096
        private val ULID = "[0-9A-HJKMNP-TV-Z]{26}"
        private val REQUEST_ID = Regex("^rq_$ULID$")
        private val DEVICE_ID = Regex("^dev_$ULID$")
        private val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
        private val CURRENCY = Regex("^[A-Z]{3}$")
        private val NONCE = Regex("^[A-Za-z0-9_-]{22}$")
        private val SHA256 = Regex("^[A-Za-z0-9_-]{43}$")

        fun parse(bytes: ByteArray): Challenge {
            val f = StrictJson.objectOf(bytes, "challenge", MAX_BYTES)
            if (f.integer("ver") != 1L) throw FormatException("ver", "must be 1")
            val c =
                Challenge(
                    requestId = f.req("request_id", REQUEST_ID, max = 29),
                    tenantId = f.req("tenant_id", max = 40),
                    amount = f.req("amount", AMOUNT, max = 15),
                    currency = f.req("currency", CURRENCY, max = 3),
                    merchantId = f.req("merchant_id", max = 40),
                    merchantName = f.req("merchant_name", max = 140),
                    terminalId = f.req("terminal_id", max = 40),
                    sourceAccountRef = f.req("source_account_ref", max = 64),
                    nonce = f.req("nonce", NONCE, max = 22),
                    issuedAt = f.instant("issued_at"),
                    signedAt = f.instant("signed_at"),
                    deviceId = f.req("device_id", DEVICE_ID, max = 30),
                    keyId = f.req("key_id", max = 80),
                    livenessEvidenceSha256 = f.req("liveness_evidence_sha256", SHA256, max = 43),
                    stepUp = f.boolean("step_up", required = false) ?: false,
                )
            f.noOthers()
            return c
        }
    }
}

/** The liveness evidence record, contracts/liveness-evidence.schema.json. Scores only. */
data class LivenessEvidence(
    val match: BigDecimal,
    val liveness: BigDecimal,
    val rppg: BigDecimal,
    val deepfake: BigDecimal,
    val cameraIntegrity: String,
    val attestation: String,
    val rooted: Boolean,
    val modelVersion: String,
    val sdkVersion: String,
    val deviceModel: String,
    val osVersion: String,
    /** Milliseconds per SDK step (capture, geometry, rppg, deepfake, match, signing), as sent. */
    val durations: Map<String, Long> = emptyMap(),
    /** The rollout version of the signed settings the SDK applied (ADR-0062); null from older SDKs. */
    val settingsVersion: Int? = null,
) {
    companion object {
        const val MAX_BYTES = 12288

        fun parse(bytes: ByteArray): LivenessEvidence {
            val f = StrictJson.objectOf(bytes, "evidence", MAX_BYTES)
            f.req("check_id", max = 40)
            val scores = f.obj("scores")!!
            val device = f.obj("device")!!
            val e =
                LivenessEvidence(
                    match = scores.score("match"),
                    liveness = scores.score("liveness"),
                    rppg = scores.score("rppg"),
                    deepfake = scores.score("deepfake"),
                    cameraIntegrity = f.oneOf("camera_integrity", setOf("real", "virtual", "unknown")),
                    attestation = f.oneOf("attestation", setOf("passed", "failed", "not_available")),
                    rooted = device.boolean("rooted")!!,
                    modelVersion = f.req("model_version", max = 40),
                    sdkVersion = f.req("sdk_version", max = 20),
                    deviceModel = device.req("model", max = 64),
                    osVersion = device.req("os_version", max = 20),
                    settingsVersion = settingsVersion(f),
                )
            scores.noOthers()
            device.noOthers()
            val durations = f.obj("durations_ms")!!
            val steps = mutableMapOf<String, Long>()
            for (step in STEPS) durations.integer(step, required = false)?.let { steps[step] = it }
            durations.noOthers()
            f.noOthers()
            return e.copy(durations = steps)
        }

        private fun settingsVersion(f: Fields): Int? {
            val v = f.integer("settings_version", required = false) ?: return null
            if (v > Int.MAX_VALUE) throw FormatException("evidence.settings_version", "above ${Int.MAX_VALUE}")
            return v.toInt()
        }

        val STEPS = listOf("capture", "geometry", "rppg", "deepfake", "match", "signing")
    }
}
