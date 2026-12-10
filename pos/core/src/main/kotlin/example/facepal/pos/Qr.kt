package example.facepal.pos

import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

/** A QR symbol's dark (true) and light modules, without the quiet zone. */
class QrMatrix(val size: Int, private val dark: BooleanArray) {
    init {
        require(dark.size == size * size)
    }

    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]
}

/**
 * Turns the request's QR text into modules. Behind an interface (stage Q prompt) so a terminal
 * vendor's own encoder, or one the PMA "Quick" specification requires, can replace it.
 */
fun interface QrEncoder {
    fun encode(text: String): QrMatrix
}

/** ZXing, error correction M: survives a scuffed screen and still fits a 500-character signed link. */
class ZxingQrEncoder : QrEncoder {
    override fun encode(text: String): QrMatrix {
        val code = Encoder.encode(text, ErrorCorrectionLevel.M, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        val m = code.matrix
        return QrMatrix(m.width, BooleanArray(m.width * m.height) { m.get(it % m.width, it / m.width).toInt() == 1 })
    }
}

/**
 * What the till accepts as QR text for a request. The PMA unified QR ("Quick") specification is not
 * yet confirmed (design 6, open points; ADR-0021): the gateway's `qr_payload` is the signed link
 * today, so the till shows nothing else. When the specification arrives, a check for its format
 * replaces this one and "the QR passes the PMA format check" (Q.md) becomes a test here.
 */
fun interface QrPayloadCheck {
    fun accepts(payload: String, request: PresentedRequest): Boolean
}

object SignedLinkQr : QrPayloadCheck {
    override fun accepts(payload: String, request: PresentedRequest) = payload == request.linkUrl
}
