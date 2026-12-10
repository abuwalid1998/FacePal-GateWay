package example.facepal.facereader.mock

import example.facepal.facereader.CameraIntegrity
import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FaceReader
import example.facepal.facereader.FailureReason
import example.facepal.facereader.LivenessEvidence
import example.facepal.facereader.UnavailableReason
import java.security.SecureRandom

/**
 * Stand-in FaceReader until stage R: no camera, no model, scripted outcomes. It keeps no image
 * and no template, only whether "a template exists", so the SDK's setup and payment flows run
 * end to end in tests, in the sample apps and on device-farm phones.
 *
 * Its scores are fixed and its model version says `mock`, so the trust engine can tell its
 * evidence apart; production configuration must never accept it (stage R replaces it).
 */
class MockFaceReader(
    @Volatile var script: Script = Script.PASS,
    private val templateStore: TemplateFlag = TemplateFlag.InMemory(),
    private val random: SecureRandom = SecureRandom(),
) : FaceReader {
    enum class Script { PASS, NO_MATCH, NOT_LIVE, NO_CAMERA, VIRTUAL_CAMERA, CANCEL }

    /** Where the mock remembers that a template was "made". On Android, shared preferences. */
    interface TemplateFlag {
        var present: Boolean

        class InMemory(override var present: Boolean = false) : TemplateFlag
    }

    override val modelVersion = MODEL_VERSION

    override fun enrol(host: CaptureHost): FaceCheckResult = run(enrolling = true)

    override fun verify(host: CaptureHost, stepUp: Boolean): FaceCheckResult =
        if (!templateStore.present) FaceCheckResult.Unavailable(UnavailableReason.NO_TEMPLATE) else run(enrolling = false)

    override fun hasTemplate() = templateStore.present

    override fun deleteTemplate() {
        templateStore.present = false
    }

    private fun run(enrolling: Boolean): FaceCheckResult = when (script) {
        Script.PASS -> {
            if (enrolling) templateStore.present = true
            FaceCheckResult.Passed(evidence(match = 0.97, liveness = 0.99))
        }
        Script.NO_MATCH -> FaceCheckResult.Failed(FailureReason.NO_MATCH, evidence(match = 0.41, liveness = 0.99))
        Script.NOT_LIVE -> FaceCheckResult.Failed(FailureReason.NOT_LIVE, evidence(match = 0.95, liveness = 0.12))
        Script.NO_CAMERA -> FaceCheckResult.Unavailable(UnavailableReason.NO_CAMERA)
        Script.VIRTUAL_CAMERA -> FaceCheckResult.Unavailable(UnavailableReason.VIRTUAL_CAMERA)
        Script.CANCEL -> FaceCheckResult.Cancelled
    }

    private fun evidence(match: Double, liveness: Double): LivenessEvidence {
        val id = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        return LivenessEvidence(
            checkId = "fc_$id",
            match = match,
            liveness = liveness,
            rppg = 0.91,
            deepfake = 0.02,
            cameraIntegrity = CameraIntegrity.REAL,
            modelVersion = MODEL_VERSION,
            durationsMs = mapOf("capture" to 400, "geometry" to 90, "rppg" to 950, "deepfake" to 210, "match" to 60),
        )
    }

    companion object {
        const val MODEL_VERSION = "facereader-0.1.0-mock"
    }
}
