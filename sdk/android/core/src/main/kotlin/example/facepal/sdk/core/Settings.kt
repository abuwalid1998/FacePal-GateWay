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
    val minSdkVersion: String,
    val fallback: Fallback,
    val devicePolicy: DevicePolicy,
    val thresholds: Thresholds,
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
            return SdkSettings(
                tenantId = tenantId,
                issuedAt = iat,
                expiresAt = exp,
                enabled = c.bool("enabled") ?: throw SettingsRefused("no kill switch"),
                rolloutPercent = rollout,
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
                jws = jws,
            )
        }
    }
}

class SettingsRefused(message: String) : RuntimeException(message)

/** Whether FacePal may run on this installation now, and if not, why (the app then falls back). */
sealed interface Availability {
    data class Available(val thresholds: Thresholds, val devicePolicy: DevicePolicy) : Availability

    data class Unavailable(val reason: Reason, val fallback: SdkSettings.Fallback) : Availability

    enum class Reason { NO_SETTINGS, SETTINGS_EXPIRED, SWITCHED_OFF, NOT_IN_ROLLOUT, SDK_TOO_OLD }

    companion object {
        /**
         * [installId] is a random ID made once per installation; its hash places the installation
         * in a rollout bucket, so the same phone stays in or out as the percentage grows.
         */
        fun of(settings: SdkSettings?, now: Long, sdkVersion: String, installId: String, floors: Floors): Availability {
            settings ?: return Unavailable(Reason.NO_SETTINGS, SdkSettings.Fallback.BANK_CONFIRMATION)
            val fb = settings.fallback
            return when {
                now >= settings.expiresAt -> Unavailable(Reason.SETTINGS_EXPIRED, fb)
                !settings.enabled -> Unavailable(Reason.SWITCHED_OFF, fb)
                SemVer.compare(sdkVersion, settings.minSdkVersion) < 0 -> Unavailable(Reason.SDK_TOO_OLD, fb)
                bucket(settings.tenantId, installId) >= settings.rolloutPercent -> Unavailable(Reason.NOT_IN_ROLLOUT, fb)
                else -> Available(settings.thresholds.atLeast(floors.thresholds), settings.devicePolicy.atLeast(floors.devicePolicy))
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
