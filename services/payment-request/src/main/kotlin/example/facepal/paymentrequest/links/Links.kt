package example.facepal.paymentrequest.links

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.JwsSigner
import java.time.Instant

data class SignedLink(val url: String, val jws: String)

/**
 * The link the POS shows as NFC, QR and push (design 4.8): `https://pay.facepal.example/r/<id>?sig=<jws>`.
 * The JWS, signed with FacePal's link key through PKCS#11, binds request ID, tenant, merchant,
 * terminal, amount, currency and expiry; the app checks it against the JWKS before any payment
 * screen opens, which defeats a fake QR code or POS.
 */
class LinkSigner(private val signer: JwsSigner, private val base: String, private val mapper: ObjectMapper = ObjectMapper()) {
    val keyId: String get() = signer.keyId

    fun sign(
        requestId: String,
        tenantId: String,
        merchantId: String,
        terminalId: String,
        amount: String,
        currency: String,
        issuedAt: Instant,
        expiresAt: Instant,
    ): SignedLink {
        val payload =
            linkedMapOf(
                "request_id" to requestId,
                "tenant_id" to tenantId,
                "merchant_id" to merchantId,
                "terminal_id" to terminalId,
                "amount" to amount,
                "currency" to currency,
                "iat" to issuedAt.epochSecond,
                "exp" to expiresAt.epochSecond,
            )
        val jws = signer.sign(TYPE, mapper.writeValueAsString(payload))
        return SignedLink("${base.trimEnd('/')}/r/$requestId?sig=$jws", jws)
    }

    companion object {
        const val TYPE = "facepal-link+jws"
    }
}

/**
 * Text for the QR code. Behind an interface until the PMA unified QR ("Quick") specification is
 * confirmed (design 6, open points); until then the QR carries the signed link itself.
 */
fun interface QrPayloadFormat {
    fun payload(link: SignedLink): String
}

object SignedLinkQr : QrPayloadFormat {
    override fun payload(link: SignedLink) = link.url
}
