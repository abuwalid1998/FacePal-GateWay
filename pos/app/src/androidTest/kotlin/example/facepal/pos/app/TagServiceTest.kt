package example.facepal.pos.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import example.facepal.pos.QrMatrix
import example.facepal.pos.Type4Reader
import example.facepal.pos.ZxingQrEncoder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** On a device or emulator: the HCE service answers a phone's Type 4 reads with the presented link. */
@RunWith(AndroidJUnit4::class)
class TagServiceTest {
    private val link = "https://pay.sandbox.facepal.example/r/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A?sig=a.b.c"

    @After
    fun stop() = PresentedTag.tag.stop()

    @Test
    fun theServiceServesThePresentedLink() {
        val service = FacePalTagService()
        PresentedTag.tag.present(link)
        assertEquals(link, Type4Reader.readLink({ service.processCommandApdu(it, null) }))
    }

    @Test
    fun theQrBitmapHasTheQuietZoneAndModules() {
        val m: QrMatrix = ZxingQrEncoder().encode(link)
        val bmp = m.toBitmap(scale = 2)
        assertEquals((m.size + 8) * 2, bmp.width)
        assertEquals(android.graphics.Color.WHITE, bmp.getPixel(0, 0))
        assertEquals(android.graphics.Color.BLACK, bmp.getPixel(8, 8)) // the finder pattern's corner
    }
}
