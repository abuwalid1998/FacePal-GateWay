package example.facepal.paymentrequest.settings

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import example.facepal.crypto.JwsSigner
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
) {
    private data class Signed(val jws: String, val issuedAt: Instant)

    private val signed = ConcurrentHashMap<String, Signed>()

    /** The signed settings for [tenantId], or null for a bank FacePal does not serve. */
    fun forTenant(tenantId: String): String? {
        val t = tenants[tenantId] ?: return null
        val now = clock.instant()
        return signed.compute(tenantId) { _, old ->
            if (old != null && now.isBefore(old.issuedAt.plus(reuse))) old else Signed(sign(t, now), now)
        }!!.jws
    }

    /**
     * What the bank's dashboard shows of [tenantId]'s settings (gateway-v1 getSdkSettings,
     * ADR-0059): the same values the phone is signed, without a signature, or null for a bank
     * FacePal does not serve. Nothing here is secret; the device policy stays out of the contract.
     */
    fun view(tenantId: String): Map<String, Any?>? {
        val t = tenants[tenantId] ?: return null
        return linkedMapOf(
            "min_version" to t.minSdkVersion,
            "rollout_percent" to t.rolloutPercent,
            "cohorts" to t.cohorts,
            "kill_switch" to !t.enabled,
            // gateway-v1 spells the bank's own confirmation with a hyphen; the signed settings with an underscore.
            "fallback" to if (t.fallback == "bank_confirmation") "bank-confirmation" else t.fallback,
            "face_check" to t.faceCheck.mapValues { it.value.toPlainString() },
        )
    }

    private fun sign(t: TenantSdk, now: Instant): String {
        val payload =
            linkedMapOf(
                "ver" to 1,
                "tenant_id" to t.tenantId,
                "iat" to now.epochSecond,
                "exp" to now.plus(lifetime).epochSecond,
                "enabled" to t.enabled,
                "rollout_percent" to t.rolloutPercent,
                "cohorts" to t.cohorts,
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
