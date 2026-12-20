package example.facepal.sdk.core

import example.facepal.facereader.LivenessEvidence
import java.math.BigDecimal

/** Facts about the phone that go into the evidence record and the enrolment. */
data class DeviceFacts(val model: String, val osVersion: String, val rooted: Boolean, val platform: String)

/**
 * The liveness evidence record as bytes (contracts/liveness-evidence.schema.json, ADR-0007): the
 * SDK sends `base64url(bytes)` and signs `SHA-256(bytes)` inside the challenge, so the server
 * needs no JSON canonicalisation. Scores and context only.
 */
class EvidenceRecord private constructor(val bytes: ByteArray) {
    val base64url: String get() = B64.url(bytes)
    val sha256: String get() = B64.url(sha256(bytes))

    companion object {
        /** [settingsVersion] is the rollout version of the settings the check ran under (ADR-0062), when they named one. */
        fun of(
            e: LivenessEvidence,
            attestation: String,
            device: DeviceFacts,
            sdkVersion: String,
            settingsVersion: Int? = null,
        ): EvidenceRecord {
            require(settingsVersion == null || settingsVersion >= 0)
            require(attestation in setOf("passed", "failed", "not_available"))
            val durations = e.durationsMs.entries.sortedBy { it.key }.joinToString(",") { "${quote(it.key)}:${it.value}" }
            val json = buildString {
                append("{\"check_id\":").append(quote(e.checkId))
                append(",\"scores\":{\"match\":").append(score(e.match))
                append(",\"liveness\":").append(score(e.liveness))
                append(",\"rppg\":").append(score(e.rppg))
                append(",\"deepfake\":").append(score(e.deepfake)).append('}')
                append(",\"camera_integrity\":").append(quote(e.cameraIntegrity.wire))
                append(",\"attestation\":").append(quote(attestation))
                append(",\"model_version\":").append(quote(e.modelVersion))
                append(",\"sdk_version\":").append(quote(sdkVersion))
                settingsVersion?.let { append(",\"settings_version\":").append(it) }
                append(",\"device\":{\"model\":").append(quote(device.model.take(64)))
                append(",\"os_version\":").append(quote(device.osVersion.take(20)))
                append(",\"rooted\":").append(device.rooted).append('}')
                append(",\"durations_ms\":{").append(durations).append("}}")
            }
            return EvidenceRecord(json.toByteArray(Charsets.UTF_8))
        }

        /** Shortest decimal for a score, never exponent notation. */
        internal fun score(d: Double): String = BigDecimal(d.toString()).stripTrailingZeros().toPlainString()
    }
}
