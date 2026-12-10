package example.facepal.facereader.core

import example.facepal.facereader.CameraIntegrity
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FailureReason
import example.facepal.facereader.UnavailableReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** The real C++ core through JNI, on the build machine, with a synthetic camera and stand-in models. */
class NativeFaceReaderTest {
    @TempDir
    lateinit var dir: File

    private val scene = SyntheticScene()
    private val models = scene.Models()
    private val camera = scene.Cam()

    private fun vault() = SealedTemplateVault(SoftwareKey(), FileBlobStore(File(dir, "template.bin")))

    private fun reader(m: FaceModels? = models, v: TemplateVault = vault(), c: Camera = camera) = NativeFaceReader(m, v, c)

    @Test
    fun `enrol then pay with the same face passes with plain evidence`() {
        reader().use { r ->
            assertFalse(r.hasTemplate())
            assertTrue(r.enrol(Host) is FaceCheckResult.Passed)
            assertTrue(r.hasTemplate())
            assertTrue(File(dir, "template.bin").isFile)

            val result = r.verify(Host, stepUp = false)
            assertTrue(result is FaceCheckResult.Passed, "$result")
            val e = (result as FaceCheckResult.Passed).evidence
            assertTrue(e.match > 0.95 && e.liveness > 0.9 && e.rppg > 0.6 && e.deepfake < 0.1, "$e")
            assertEquals(CameraIntegrity.REAL, e.cameraIntegrity)
            assertEquals("fr-test-1.0.0", e.modelVersion)
            assertTrue(e.checkId.matches(Regex("fc_[0-9a-f]{32}")))
            assertEquals(setOf("capture", "geometry", "rppg", "deepfake", "match"), e.durationsMs.keys)
            assertTrue(e.durationsMs.getValue("capture") in 1200..1500)
            assertEquals(e.match, e.match.toFloat().toString().toDouble()) // shortest decimal form
        }
    }

    @Test
    fun `someone else fails with no match`() {
        reader().use { r ->
            r.enrol(Host)
            scene.identity = 6
            val result = r.verify(Host, stepUp = false)
            assertEquals(FailureReason.NO_MATCH, (result as FaceCheckResult.Failed).reason)
            assertTrue(result.evidence!!.match < 0.1)
        }
    }

    @Test
    fun `a still photo is not live`() {
        reader().use { r ->
            r.enrol(Host)
            scene.pulse = 0.0
            assertEquals(FailureReason.NOT_LIVE, (r.verify(Host, stepUp = false) as FaceCheckResult.Failed).reason)
        }
    }

    @Test
    fun `without a verified model package every check is unavailable`() {
        reader(m = null).use { r ->
            assertEquals("none", r.modelVersion)
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.MODEL_INVALID), r.enrol(Host))
            assertEquals(0, camera.frames)
        }
    }

    @Test
    fun `cameras that cannot be trusted or opened are unavailable`() {
        reader().use { r ->
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.NO_TEMPLATE), r.verify(Host, stepUp = false))
            camera.physical = false
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.VIRTUAL_CAMERA), r.enrol(Host))
        }
        reader(c = { CameraOpen.NoCamera }).use {
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.NO_CAMERA), it.enrol(Host))
        }
        reader(c = { CameraOpen.PermissionDenied }).use {
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.PERMISSION_DENIED), it.enrol(Host))
        }
    }

    @Test
    fun `closing the camera cancels and dark frames ask for light`() {
        reader().use { r ->
            camera.stopAfter = 10
            assertEquals(FaceCheckResult.Cancelled, r.enrol(Host))
            camera.stopAfter = Int.MAX_VALUE
            scene.brightness = 0.15
            val result = r.enrol(Host)
            assertEquals(FailureReason.POOR_LIGHT, (result as FaceCheckResult.Failed).reason)
            assertTrue(camera.hints.count { it == Hint.MORE_LIGHT } > 10)
        }
    }

    @Test
    fun `a model that throws makes the check unavailable, never a pass`() {
        val broken =
            object : FaceModels by models {
                override fun embed(aligned: ByteArray): FloatArray = error("runtime failed")
            }
        reader(m = broken).use {
            assertEquals(FaceCheckResult.Unavailable(UnavailableReason.MODEL_INVALID), it.enrol(Host))
        }
    }

    @Test
    fun `switching off erases the sealed template and its key`() {
        val key = SoftwareKey()
        val v = SealedTemplateVault(key, FileBlobStore(File(dir, "t.bin")))
        reader(v = v).use { r ->
            r.enrol(Host)
            assertTrue(r.hasTemplate())
            r.deleteTemplate()
            assertFalse(r.hasTemplate())
            assertFalse(File(dir, "t.bin").exists())
            assertTrue(key.destroyed)
        }
    }
}

/** A software key for tests only; phones use HardwareTemplateKey (Android Keystore). */
class SoftwareKey : TemplateKey {
    private var key: SecretKey? = null
    var destroyed = false

    override fun get(): SecretKey = key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }

    override fun destroy() {
        key = null
        destroyed = true
    }
}
