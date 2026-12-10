package example.facepal.facereader.mock

import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FailureReason
import example.facepal.facereader.UnavailableReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MockFaceReaderTest {
    private val host = object : CaptureHost {
        override val language = "en"
    }

    @Test
    fun `no template means the check cannot run, not that it passes`() {
        val r = MockFaceReader()
        assertEquals(FaceCheckResult.Unavailable(UnavailableReason.NO_TEMPLATE), r.verify(host))
    }

    @Test
    fun `enrolment makes a template and a payment check then passes`() {
        val r = MockFaceReader()
        assertTrue(r.enrol(host) is FaceCheckResult.Passed)
        assertTrue(r.hasTemplate())
        val passed = r.verify(host) as FaceCheckResult.Passed
        assertEquals(MockFaceReader.MODEL_VERSION, passed.evidence.modelVersion)
        r.deleteTemplate()
        assertFalse(r.hasTemplate())
    }

    @Test
    fun `scripted failures carry their reason`() {
        val r = MockFaceReader(templateStore = MockFaceReader.TemplateFlag.InMemory(true))
        r.script = MockFaceReader.Script.NO_MATCH
        assertEquals(FailureReason.NO_MATCH, (r.verify(host) as FaceCheckResult.Failed).reason)
        r.script = MockFaceReader.Script.VIRTUAL_CAMERA
        assertEquals(FaceCheckResult.Unavailable(UnavailableReason.VIRTUAL_CAMERA), r.verify(host))
        r.script = MockFaceReader.Script.CANCEL
        assertEquals(FaceCheckResult.Cancelled, r.verify(host))
    }
}
