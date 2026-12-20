package example.facepal.sdk.core

import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal

/** Face check thresholds, decimal and compared exactly. */
data class Thresholds(val minMatch: BigDecimal, val minLiveness: BigDecimal, val minRppg: BigDecimal, val maxDeepfake: BigDecimal) {
    /** The stricter of the two on every score: remote settings can tighten, never loosen. */
    fun atLeast(floor: Thresholds) = Thresholds(
        minMatch.max(floor.minMatch),
        minLiveness.max(floor.minLiveness),
        minRppg.max(floor.minRppg),
        maxDeepfake.min(floor.maxDeepfake),
    )

    fun passes(match: Double, liveness: Double, rppg: Double, deepfake: Double): Boolean =
        dec(match) >= minMatch && dec(liveness) >= minLiveness && dec(rppg) >= minRppg && dec(deepfake) <= maxDeepfake

    private fun dec(d: Double) = BigDecimal(d.toString())

    companion object {
        /** Built into the SDK; no setting goes below them (techstack "SDK settings"). */
        val BUILT_IN = Thresholds(BigDecimal("0.85"), BigDecimal("0.85"), BigDecimal("0.50"), BigDecimal("0.20"))
    }
}

data class DevicePolicy(val blockRooted: Boolean, val requireAttestation: Boolean, val blockEmulators: Boolean) {
    fun atLeast(floor: DevicePolicy) = DevicePolicy(
        blockRooted || floor.blockRooted,
        requireAttestation || floor.requireAttestation,
        blockEmulators || floor.blockEmulators,
    )

    companion object {
        val STRICT = DevicePolicy(blockRooted = true, requireAttestation = true, blockEmulators = true)
        val NONE = DevicePolicy(blockRooted = false, requireAttestation = false, blockEmulators = false)
    }
}

/** The bank's settings as FacePal signed them (contracts/sdk-settings.schema.json). */
data class SdkSettings(
    val tenantId: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val enabled: Boolean,
    val rolloutPercent: Int,
    /** Cohorts offered FacePal whatever [rolloutPercent] says (ADR-0058); empty when the settings name none. */
    val cohorts: Set<String>,
    val minSdkVersion: String,
    val fallback: Fallback,
    val devicePolicy: DevicePolicy,
    val thresholds: Thresholds,
    /**
     * Which approved rollout change these settings carry (ADR-0062), echoed in the evidence so the
     * bank sees which phones hold it; null from a server that does not sign one.
     */
    val rolloutVersion: Int? = null,
    /** The JWS as received, for the cache. */
    val jws: String,
) {
    enum class Fallback { BANK_CONFIRMATION, NONE }

    companion object {
        const val TYPE = "facepal-settings+jws"
        private const val SKEW = 300L

        /**
         * Verifies and reads settings. [held] is the copy already on the phone: anything older is
         * refused, so a replayed old copy cannot switch FacePal back on after a kill switch.
         */
        fun verify(jws: String, tenantId: String, keys: KeySource, now: Long, held: SdkSettings?): SdkSettings {
            val parsed = try {
                Jws.parse(jws, TYPE)
            } catch (e: IllegalArgumentException) {
                throw SettingsRefused("settings are not a FacePal settings JWS")
            }
            val key = keys.key(parsed.kid) ?: throw SettingsRefused("settings are signed by an unknown key")
            if (!parsed.isSignedBy(key)) throw SettingsRefused("settings signature does not verify")
            val c = parsed.payload
            if (c.long("ver") != 1L) throw SettingsRefused("unknown settings version")
            if (c.str("tenant_id") != tenantId) throw SettingsRefused("settings are for another bank")
            val iat = c.long("iat") ?: throw SettingsRefused("settings have no issue time")
            val exp = c.long("exp") ?: throw SettingsRefused("settings have no expiry")
            if (now >= exp) throw SettingsRefused("settings have expired")
            if (iat > now + SKEW) throw SettingsRefused("settings are from the future")
            if (held != null && iat < held.issuedAt) throw SettingsRefused("settings are older than the copy held")
            val policy = c["device_policy"] as? JsonObject ?: throw SettingsRefused("settings have no device policy")
            val face = c["face_check"] as? JsonObject ?: throw SettingsRefused("settings have no thresholds")
            fun score(k: String) =
                face.str(k)?.let { runCatching { BigDecimal(it) }.getOrNull() }?.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal.ONE }
                    ?: throw SettingsRefused("threshold $k is not a decimal string between 0 and 1")
            val rollout = c.long("rollout_percent")?.toInt()?.takeIf { it in 0..100 } ?: throw SettingsRefused("bad rollout")
            val min = c.str("min_sdk_version")?.takeIf { SemVer.PATTERN.matches(it) } ?: throw SettingsRefused("bad minimum version")
            val cohorts = cohorts(c["cohorts"])
            val rolloutVersion =
                if ("rollout_version" in c) {
                    c.long("rollout_version")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
                        ?: throw SettingsRefused("rollout version must be a whole number from 0")
                } else {
                    null
                }
            return SdkSettings(
                tenantId = tenantId,
                issuedAt = iat,
                expiresAt = exp,
                enabled = c.bool("enabled") ?: throw SettingsRefused("no kill switch"),
                rolloutPercent = rollout,
                cohorts = cohorts,
                minSdkVersion = min,
                fallback = when (c.str("fallback")) {
                    "bank_confirmation" -> Fallback.BANK_CONFIRMATION
                    "none" -> Fallback.NONE
                    else -> throw SettingsRefused("unknown fallback")
                },
                devicePolicy = DevicePolicy(
                    policy.bool("block_rooted") ?: true,
                    policy.bool("require_attestation") ?: true,
                    policy.bool("block_emulators") ?: true,
                ),
                thresholds = Thresholds(score("min_match"), score("min_liveness"), score("min_rppg"), score("max_deepfake")),
                rolloutVersion = rolloutVersion,
                jws = jws,
            )
        }
    }
}

/** Absent or null names no cohort; anything but a short list of distinct cohort names is refused. */
private fun cohorts(e: kotlinx.serialization.json.JsonElement?): Set<String> {
    if (e == null || e is kotlinx.serialization.json.JsonNull) return emptySet()
    val list = (e as? kotlinx.serialization.json.JsonArray)?.map {
        (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(Cohort::valid)
            ?: throw SettingsRefused("cohorts must be names")
    } ?: throw SettingsRefused("cohorts must be a list")
    if (list.size > Cohort.MAX ||
        list.toSet().size != list.size
    ) {
        throw SettingsRefused("cohorts must be at most ${Cohort.MAX} different names")
    }
    return list.toSet()
}

/** A cohort the bank's app names for its signed-in customer, such as staff (ADR-0058). */
object Cohort {
    const val MAX = 8
    private val NAME = Regex("^[a-z][a-z0-9_]{1,19}$")

    fun valid(name: String) = NAME.matches(name)

    /** The name unchanged, or an error for the bank's developer: a name that can never match. */
    fun check(name: String?): String? {
        require(name == null || valid(name)) { "a cohort is a lower-case name like staff" }
        return name
    }
}

class SettingsRefused(message: String) : RuntimeException(message)

/** Whether FacePal may run on this installation now, and if not, why (the app then falls back). */
sealed interface Availability {
    /** [settingsVersion] is the settings' rollout version, for the evidence (ADR-0062). */
    data class Available(val thresholds: Thresholds, val devicePolicy: DevicePolicy, val settingsVersion: Int? = null) : Availability

    data class Unavailable(val reason: Reason, val fallback: SdkSettings.Fallback) : Availability

    enum class Reason { NO_SETTINGS, SETTINGS_EXPIRED, SWITCHED_OFF, NOT_IN_ROLLOUT, SDK_TOO_OLD }

    companion object {
        /**
         * [installId] is a random ID made once per installation; its hash places the installation
         * in a rollout bucket, so the same phone stays in or out as the percentage grows. [cohort]
         * is what the bank's app names for its signed-in customer; one the settings list lets the
         * installation in whatever the percentage (ADR-0058).
         */
        fun of(
            settings: SdkSettings?,
            now: Long,
            sdkVersion: String,
            installId: String,
            floors: Floors,
            cohort: String? = null,
        ): Availability {
            settings ?: return Unavailable(Reason.NO_SETTINGS, SdkSettings.Fallback.BANK_CONFIRMATION)
            val fb = settings.fallback
            return when {
                now >= settings.expiresAt -> Unavailable(Reason.SETTINGS_EXPIRED, fb)
                !settings.enabled -> Unavailable(Reason.SWITCHED_OFF, fb)
                SemVer.compare(sdkVersion, settings.minSdkVersion) < 0 -> Unavailable(Reason.SDK_TOO_OLD, fb)
                bucket(settings.tenantId, installId) >= settings.rolloutPercent && cohort !in settings.cohorts ->
                    Unavailable(Reason.NOT_IN_ROLLOUT, fb)
                else -> Available(
                    settings.thresholds.atLeast(floors.thresholds),
                    settings.devicePolicy.atLeast(floors.devicePolicy),
                    settings.rolloutVersion,
                )
            }
        }

        fun bucket(tenantId: String, installId: String): Int {
            val h = sha256("facepal-rollout.$tenantId.$installId")
            return ((h[0].toInt() and 0xff) shl 8 or (h[1].toInt() and 0xff)) % 100
        }
    }
}

/** The minimums built into this build of the SDK, per environment. */
data class Floors(val thresholds: Thresholds, val devicePolicy: DevicePolicy)

object SemVer {
    val PATTERN = Regex("^([0-9]+)\\.([0-9]+)\\.([0-9]+)$")

    fun compare(a: String, b: String): Int {
        val x = PATTERN.matchEntire(a)?.groupValues?.drop(1)?.map { it.toInt() } ?: throw IllegalArgumentException("not a version: $a")
        val y = PATTERN.matchEntire(b)?.groupValues?.drop(1)?.map { it.toInt() } ?: throw IllegalArgumentException("not a version: $b")
        for (i in 0..2) if (x[i] != y[i]) return x[i].compareTo(y[i])
        return 0
    }
}
