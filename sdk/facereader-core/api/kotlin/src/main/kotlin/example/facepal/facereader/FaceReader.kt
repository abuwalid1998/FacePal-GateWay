package example.facepal.facereader

/**
 * The on-phone face check (design 4.6, component 03). The real reader (stage R) is a C++ core
 * with Kotlin and Swift bindings; until then [example.facepal.facereader.mock.MockFaceReader]
 * stands in.
 *
 * Contract every implementation keeps:
 * - Images, video frames, embeddings and the template never leave the reader. Nothing in this
 *   interface can carry them: results hold scores and context only.
 * - The template is kept in the reader's own encrypted storage, bound to the device.
 * - A check that cannot run (no camera, a virtual camera, no template) is [FaceCheckResult.Unavailable],
 *   never a pass: the SDK then offers the bank's own confirmation (fallback).
 *
 * Calls block while the camera runs; call them off the main thread.
 */
interface FaceReader {
    /** Model bundle version, e.g. `facereader-0.1.0-mock`; goes into the evidence record. */
    val modelVersion: String

    /** Setup (customer journey A.5): capture, build the template on the phone, return evidence. */
    fun enrol(host: CaptureHost): FaceCheckResult

    /** Payment: capture and compare with the on-phone template. [stepUp] asks for a stricter liveness challenge. */
    fun verify(host: CaptureHost, stepUp: Boolean = false): FaceCheckResult

    fun hasTemplate(): Boolean

    /** Switch-off and device change: the template is erased, not just forgotten. */
    fun deleteTemplate()
}

/**
 * Where the reader may show its camera view. The Android layer wraps an Activity, the iOS layer a
 * view controller; the reader decides how to draw. Opaque to the platform-neutral SDK core.
 */
interface CaptureHost {
    /** Two-letter language of the screen around the camera: `ar` or `en`. */
    val language: String
}

sealed interface FaceCheckResult {
    /** The check ran and the reader judged it a live, matching face. The server judges the scores again. */
    data class Passed(val evidence: LivenessEvidence) : FaceCheckResult

    /** The check ran and failed; the customer may try again (up to the SDK's limit). */
    data class Failed(val reason: FailureReason, val evidence: LivenessEvidence?) : FaceCheckResult

    /** The check could not run at all: offer the bank's fallback. */
    data class Unavailable(val reason: UnavailableReason) : FaceCheckResult

    /** The customer closed the camera. */
    data object Cancelled : FaceCheckResult
}

enum class FailureReason { NO_MATCH, NOT_LIVE, POOR_LIGHT, FACE_NOT_CENTRED, TIMED_OUT }

enum class UnavailableReason { NO_CAMERA, VIRTUAL_CAMERA, NO_TEMPLATE, MODEL_INVALID, PERMISSION_DENIED }

/**
 * The liveness evidence record (contracts/liveness-evidence.schema.json): scores and context,
 * never an image. Scores are probabilities in [0, 1], not money, so they are doubles; the SDK
 * compares them with decimal thresholds exactly (BigDecimal of the shortest representation).
 */
data class LivenessEvidence(
    val checkId: String,
    val match: Double,
    val liveness: Double,
    val rppg: Double,
    val deepfake: Double,
    val cameraIntegrity: CameraIntegrity,
    val modelVersion: String,
    val durationsMs: Map<String, Long>,
) {
    init {
        listOf(match, liveness, rppg, deepfake).forEach { require(it in 0.0..1.0) { "scores are between 0 and 1" } }
        require(checkId.length in 1..40) { "check_id is 1 to 40 characters" }
        require(durationsMs.keys.all { it in DURATION_STEPS } && durationsMs.values.all { it >= 0 }) { "unknown step or negative duration" }
    }

    companion object {
        val DURATION_STEPS = setOf("capture", "geometry", "rppg", "deepfake", "match", "signing")
    }
}

enum class CameraIntegrity(val wire: String) { REAL("real"), VIRTUAL("virtual"), UNKNOWN("unknown") }
