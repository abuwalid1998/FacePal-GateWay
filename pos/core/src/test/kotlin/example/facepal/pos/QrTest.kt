package example.facepal.pos

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QrTest {
    @Test
    fun `the encoder's matrix scans back to the signed link`() {
        val link = Samples.LINK
        val m = ZxingQrEncoder().encode(link)
        assertTrue(m.size >= 21 && (m.size - 17) % 4 == 0)
        assertEquals(link, scan(m))
    }

    @Test
    fun `until the PMA specification is confirmed the QR carries the signed link only`() {
        val r = Samples.request()
        assertTrue(SignedLinkQr.accepts(r.qrPayload, r))
        assertFalse(SignedLinkQr.accepts(r.qrPayload + "&x=1", r))
        assertFalse(SignedLinkQr.accepts("000201010212", r)) // an EMV-style payload is not yet expected
    }

    private fun scan(m: QrMatrix): String {
        val scale = 4
        val quiet = 4
        val side = (m.size + 2 * quiet) * scale
        val px = ByteArray(side * side) { 0xFF.toByte() }
        for (y in 0 until m.size) {
            for (x in 0 until m.size) {
                if (!m[x, y]) continue
                for (dy in 0 until scale) {
                    for (dx in 0 until scale) px[((y + quiet) * scale + dy) * side + (x + quiet) * scale + dx] = 0
                }
            }
        }
        val source =
            object : LuminanceSource(side, side) {
                override fun getRow(y: Int, row: ByteArray?): ByteArray = px.copyOfRange(y * side, (y + 1) * side)

                override fun getMatrix(): ByteArray = px
            }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    }
}
