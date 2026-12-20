package example.facepal.paymentrequest.settings

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import example.facepal.crypto.JwsSigner
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * A bank's SDK settings (techstack "SDK settings", BRD "Settings": fallback, device policy,
 * rollout, kill switch), from the `sdk` and `face_check` blocks of tenants/<id>.yaml.
 */
data class TenantSdk(
    val tenantId: String,
    val enabled: Boolean,
    val rolloutPercent: Int,
    /** Cohorts offered FacePal whatever [rolloutPercent] says, such as staff (ADR-0058). */
    val cohorts: List<String>,
    val minSdkVersion: String,
    val fallback: String,
    val blockRooted: Boolean,
    val requireAttestation: Boolean,
    val blockEmulators: Boolean,
    val faceCheck: Map<String, BigDecimal>,
)

/**
 * Signed settings for the phone (ADR-0020): a compact JWS (`typ facepal-settings+jws`) made with
 * FacePal's link key, so the SDK trusts them only after checking them against the JWKS, and a
 * cached copy stays trustworthy on the phone. A signature is reused for [reuse] so this public
 * endpoint costs the HSM at most one signature per bank per period.
 */
class SdkSettings(
    private val tenants: Map<String, TenantSdk>,
    private val signer: JwsSigner,
    private val clock: Clock,
    private val lifetime: Duration = Duration.ofHours(24),
    private val reuse: Duration = Duration.ofHours(1),
    private val mapper: ObjectMapper = ObjectMapper(),
    /** The rollout change in force from the dashboard (ADR-0060), applied over the tenant file. */
    private val rollouts: (String) -> Rollout? = { null },
) {
    private data class Signed(val jws: String, val issuedAt: Instant, val source: TenantSdk, val version: Int)

    private val signed = ConcurrentHashMap<String, Signed>()

    /** The signed settings for [tenantId], or null for a bank FacePal does not serve. */
    fun forTenant(tenantId: String): String? {
        val file = tenants[tenantId] ?: return null
        val r = rollouts(tenantId)
        val t = effective(file, r)
        // Which approved change the phone holds (ADR-0062): it echoes this in its evidence.
        val version = r?.version ?: 0
        val now = clock.instant()
        // A signature is reused only for the same settings: an approved change is signed at once.
        return signed.compute(tenantId) { _, old ->
            if (old != null && old.source == t && old.version == version && now.isBefore(old.issuedAt.plus(reuse))) {
                old
            } else {
                Signed(sign(t, version, now), now, t, version)
            }
        }!!.jws
    }

    /** The tenant file with the dashboard's change over it. The file's kill switch always wins. */
    private fun effective(t: TenantSdk, r: Rollout?): TenantSdk =
        if (r == null) t else t.copy(enabled = t.enabled && !r.killSwitch, rolloutPercent = r.rolloutPercent, cohorts = r.cohorts)

    /**
     * Checks a rollout change from the dashboard (gateway-v1 putSdkSettings body) against the
     * settings in force: only rollout_percent, cohorts and kill_switch may differ; the minimum
     * version, fallback and thresholds, when sent, must be the values in force (ADR-0060).
     */
    fun change(tenantId: String, body: Map<String, Any?>): RolloutChange? {
        val now = view(tenantId) ?: return null
        val unknown = body.keys - CHANGE_FIELDS
        if (unknown.isNotEmpty()) throw refuse(INVALID, "unknown fields $unknown")
        val from =
            (body["version"] as? Int)?.takeIf { it >= 0 }
                ?: throw refuse(INVALID, "version is required: the version the change was made from")
        val percent =
            (body["rollout_percent"] as? Int)?.takeIf { it in 0..100 } ?: throw refuse(INVALID, "rollout_percent must be 0 to 100")
        val raw = body["cohorts"] ?: emptyList<String>()
        val cohorts =
            (raw as? List<*>)?.takeIf { l -> l.all { it is String } }?.map { it as String }
                ?: throw refuse(INVALID, "cohorts must be a list of names")
        if (!cohorts.all { COHORT.matches(it) } || cohorts.size != cohorts.toSet().size || cohorts.size > MAX_COHORTS) {
            throw refuse(INVALID, "cohorts must be at most $MAX_COHORTS different lower-case names")
        }
        val kill = body["kill_switch"] ?: false
        if (kill !is Boolean) throw refuse(INVALID, "kill_switch must be true or false")
        for (field in listOf("min_version", "fallback", "face_check")) {
            val mayLeaveOut = field != "min_version" && field !in body
            if (!mayLeaveOut &&
                body[field] != now[field]
            ) {
                throw refuse(NOT_CHANGEABLE, "$field is changed in the tenant file, through review")
            }
        }
        return RolloutChange(from, percent, cohorts, kill)
    }

    private fun refuse(code: String, message: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, message)

    /**
     * What the bank's dashboard shows of [tenantId]'s settings (gateway-v1 getSdkSettings,
     * ADR-0059): the same values the phone is signed, without a signature, or null for a bank
     * FacePal does not serve. Nothing here is secret; the device policy stays out of the contract.
     */
    fun view(tenantId: String): Map<String, Any?>? {
        val file = tenants[tenantId] ?: return null
        val r = rollouts(tenantId)
        val t = effective(file, r)
        val shown = linkedMapOf<String, Any?>(
            "min_version" to t.minSdkVersion,
            "rollout_percent" to t.rolloutPercent,
            "cohorts" to t.cohorts,
            "kill_switch" to !t.enabled,
            // gateway-v1 spells the bank's own confirmation with a hyphen; the signed settings with an underscore.
            "fallback" to if (t.fallback == "bank_confirmation") "bank-confirmation" else t.fallback,
            "face_check" to t.faceCheck.mapValues { it.value.toPlainString() },
            "version" to (r?.version ?: 0),
        )
        if (r != null) shown["changed_at"] = r.changedAt.toString()
        return shown
    }

    /**
     * The rollout's history (gateway-v1 listSdkSettingsHistory, IN-05, ADR-0061): approved changes
     * newest first from [changes], then version 0, the tenant file's own values, or null for a bank
     * FacePal does not serve. [before] is the cursor: only versions below it.
     */
    fun history(tenantId: String, before: Int?, limit: Int, changes: (Int, Int) -> List<RolloutVersion>): Map<String, Any?>? {
        val file = tenants[tenantId] ?: return null
        val below = before ?: Int.MAX_VALUE
        val rows: List<Map<String, Any?>> =
            changes(below, limit + 1).map {
                linkedMapOf(
                    "version" to it.version,
                    "rollout_percent" to it.rolloutPercent,
                    "cohorts" to it.cohorts,
                    "kill_switch" to it.killSwitch,
                    "changed_at" to it.changedAt.toString(),
                    "changed_by" to it.changedBy,
                    "approved_by" to it.approvedBy,
                )
            }
        val base =
            linkedMapOf<String, Any?>(
                "version" to 0,
                "rollout_percent" to file.rolloutPercent,
                "cohorts" to file.cohorts,
                "kill_switch" to !file.enabled,
            )
        val all = rows + base
        val page = all.take(limit)
        return linkedMapOf("items" to page, "next_cursor" to if (all.size > limit) page.last()["version"].toString() else null)
    }

    private fun sign(t: TenantSdk, version: Int, now: Instant): String {
        val payload =
            linkedMapOf(
                "ver" to 1,
                "tenant_id" to t.tenantId,
                "iat" to now.epochSecond,
                "exp" to now.plus(lifetime).epochSecond,
                "enabled" to t.enabled,
                "rollout_percent" to t.rolloutPercent,
                "cohorts" to t.cohorts,
                "rollout_version" to version,
                "min_sdk_version" to t.minSdkVersion,
                "fallback" to t.fallback,
                "device_policy" to linkedMapOf(
                    "block_rooted" to t.blockRooted,
                    "require_attestation" to t.requireAttestation,
                    "block_emulators" to t.blockEmulators,
                ),
                // Thresholds as decimal strings: the phone compares them exactly, never as floats.
                "face_check" to t.faceCheck.mapValues { it.value.toPlainString() },
            )
        return signer.sign(TYPE, mapper.writeValueAsString(payload))
    }

    companion object {
        const val TYPE = "facepal-settings+jws"
        private val ID = Regex("^[a-z][a-z0-9]{1,39}$")
        private val VERSION = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+$")
        private val FALLBACKS = setOf("bank_confirmation", "none")
        private val COHORT = Regex("^[a-z][a-z0-9_]{1,19}$")
        private const val MAX_COHORTS = 8
        private const val INVALID = "INVALID_REQUEST"
        private const val NOT_CHANGEABLE = "SETTING_NOT_CHANGEABLE"
        private val CHANGE_FIELDS = setOf("version", "min_version", "rollout_percent", "cohorts", "kill_switch", "fallback", "face_check")
        private val DEFAULT_FACE_CHECK =
            linkedMapOf(
                "min_match" to BigDecimal("0.90"),
                "min_liveness" to BigDecimal("0.90"),
                "min_rppg" to BigDecimal("0.60"),
                "max_deepfake" to BigDecimal("0.10"),
            )

        /** Reads every tenants/<id>.yaml. A bank without an `sdk` block gets the cautious defaults: enabled, 100 %, bank fallback. */
        fun load(dir: String): Map<String, TenantSdk> {
            val files = File(dir).listFiles { f -> f.name.endsWith(".yaml") }?.sortedBy { it.name } ?: error("no tenants directory at $dir")
            val yaml = ObjectMapper(YAMLFactory())
            return files.associate { f ->
                val n = yaml.readTree(f)
                val id = n.path("id").asText()
                require(ID.matches(id) && f.name == "$id.yaml") { "tenant file ${f.name} must hold id ${f.nameWithoutExtension}" }
                id to parse(id, n.path("sdk"), n.path("face_check"))
            }
        }

        private fun parse(id: String, sdk: JsonNode, face: JsonNode): TenantSdk {
            val rollout = sdk.path("rollout_percent").asInt(100)
            require(rollout in 0..100) { "$id: sdk.rollout_percent must be 0 to 100" }
            val min = sdk.path("min_version").asText("1.0.0")
            require(VERSION.matches(min)) { "$id: sdk.min_version must be MAJOR.MINOR.PATCH" }
            val fallback = sdk.path("fallback").asText("bank_confirmation")
            require(fallback in FALLBACKS) { "$id: sdk.fallback must be one of $FALLBACKS" }
            val cohortsNode = sdk.path("cohorts")
            require(cohortsNode.isMissingNode || cohortsNode.isNull || cohortsNode.isArray) { "$id: sdk.cohorts must be a list" }
            val cohorts = cohortsNode.map { it.asText() }
            require(cohorts.all { COHORT.matches(it) }) { "$id: sdk.cohorts must be lower-case names like staff" }
            require(cohorts.size == cohorts.toSet().size && cohorts.size <= MAX_COHORTS) {
                "$id: sdk.cohorts must hold at most $MAX_COHORTS different names"
            }
            val policy = sdk.path("device_policy")
            val thresholds =
                DEFAULT_FACE_CHECK.mapValues { (k, d) ->
                    val v = face.path(k)
                    // YAML reads 0.90 as the number 0.9; the phone gets at least two places either way.
                    val read = if (v.isMissingNode || v.isNull) d else BigDecimal(v.asText())
                    val value = read.setScale(maxOf(read.scale(), 2))
                    require(value >= BigDecimal.ZERO && value <= BigDecimal.ONE) { "$id: face_check.$k must be between 0 and 1" }
                    value
                }
            return TenantSdk(
                tenantId = id,
                enabled = sdk.path("enabled").asBoolean(true) && !sdk.path("kill_switch").asBoolean(false),
                rolloutPercent = rollout,
                cohorts = cohorts,
                minSdkVersion = min,
                fallback = fallback,
                blockRooted = policy.path("block_rooted").asBoolean(true),
                requireAttestation = policy.path("require_attestation").asBoolean(true),
                blockEmulators = policy.path("block_emulators").asBoolean(true),
                faceCheck = thresholds,
            )
        }
    }
}
