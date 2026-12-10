package example.facepal.sdk.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Where the SDK talks to and whom it trusts. Certificate pins are part of the build, never of
 * remote settings (ADR-0020): SPKI SHA-256 pins, at least two per host (current and backup key).
 */
class FacePalEnvironment(
    val name: String,
    val apiBase: HttpUrl,
    val linkHost: String,
    /** `sha256/<base64>` pins for [apiBase]'s host. Empty only for a test environment with its own trust. */
    val pins: List<String>,
    val floors: Floors,
    /** Sandbox attestations are accepted only by sandbox deployments; the SDK sends them only here. */
    val sandboxAttestation: Boolean,
) {
    init {
        require(apiBase.isHttps) { "FacePal is reached over HTTPS only" }
        require(pins.all { PIN.matches(it) }) { "pins are sha256/<base64 SHA-256>" }
    }

    companion object {
        private val PIN = Regex("^sha256/[A-Za-z0-9+/]{43}=$")

        /** Production floors: strict device policy and the built-in thresholds. */
        val PRODUCTION_FLOORS = Floors(Thresholds.BUILT_IN, DevicePolicy.STRICT)

        /** Sandbox lets a bank's settings allow emulators and test devices for its sample builds. */
        val SANDBOX_FLOORS = Floors(Thresholds.BUILT_IN, DevicePolicy.NONE)

        /**
         * The published environments. Pins come from `pins.properties` in this module, filled from
         * the platform team's certificate inventory at release; a build without pins refuses to
         * start rather than trust any certificate a device happens to accept.
         */
        fun production(): FacePalEnvironment =
            published("production", "https://api.facepal.example", "pay.facepal.example", PRODUCTION_FLOORS, false)

        fun sandbox(): FacePalEnvironment =
            published("sandbox", "https://sandbox.api.facepal.example", "pay.sandbox.facepal.example", SANDBOX_FLOORS, true)

        /** A local or test stack with its own certificate authority (sample app against `make e2e`, unit tests). */
        fun custom(apiBase: String, linkHost: String, pins: List<String> = emptyList(), sandboxAttestation: Boolean = true) =
            FacePalEnvironment("custom", apiBase.toHttpUrl(), linkHost, pins, SANDBOX_FLOORS, sandboxAttestation)

        private fun published(name: String, api: String, link: String, floors: Floors, sandbox: Boolean): FacePalEnvironment {
            val pins = Pins.forEnvironment(name)
            if (pins.size < 2) throw IllegalStateException("this build has no certificate pins for $name: refusing to start")
            return FacePalEnvironment(name, api.toHttpUrl(), link, pins, floors, sandbox)
        }
    }
}

internal object Pins {
    fun forEnvironment(name: String): List<String> {
        val props = java.util.Properties()
        Pins::class.java.getResourceAsStream("/example/facepal/sdk/core/pins.properties")?.use { props.load(it) }
        return props.getProperty(name, "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
