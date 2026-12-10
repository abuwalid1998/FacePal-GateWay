package example.facepal.sdk.core

import java.net.URI
import java.net.URLDecoder

/** What a verified payment link binds (payment-request `LinkSigner`). */
data class VerifiedLink(
    val requestId: String,
    val tenantId: String,
    val merchantId: String,
    val terminalId: String,
    val money: Money,
    val expiresAt: Long,
)

/**
 * Checks a payment link (`https://<link host>/r/<id>?sig=<jws>`) before any payment screen opens
 * (design 4.8): the host is FacePal's, the JWS is ES256 by a key in FacePal's JWKS with
 * `typ facepal-link+jws`, it names this request, and it has not expired. A fake QR code or a fake
 * POS fails here.
 */
class LinkVerifier(private val linkHost: String, private val keys: KeySource, private val now: () -> Long) {
    fun verify(link: String): VerifiedLink {
        val uri = try {
            URI(link)
        } catch (e: Exception) {
            throw LinkRefused("LINK_MALFORMED")
        }
        if (uri.scheme != "https" || uri.host != linkHost || uri.port != -1 || uri.userInfo != null) throw LinkRefused("LINK_NOT_FACEPAL")
        val id = PATH.matchEntire(uri.rawPath ?: "")?.groupValues?.get(1) ?: throw LinkRefused("LINK_MALFORMED")
        val params = (uri.rawQuery ?: "").split('&').filter {
            it.isNotEmpty()
        }.map { it.substringBefore('=') to it.substringAfter('=', "") }
        if (params.size != 1 || params[0].first != "sig") throw LinkRefused("LINK_MALFORMED")
        val jws = try {
            Jws.parse(URLDecoder.decode(params[0].second, "UTF-8"), TYPE)
        } catch (e: IllegalArgumentException) {
            throw LinkRefused("LINK_SIGNATURE_INVALID")
        }
        val key = keys.key(jws.kid) ?: throw LinkRefused("LINK_SIGNATURE_INVALID")
        if (!jws.isSignedBy(key)) throw LinkRefused("LINK_SIGNATURE_INVALID")
        val c = jws.payload
        if (c.str("request_id") != id) throw LinkRefused("LINK_SIGNATURE_INVALID")
        val exp = c.long("exp") ?: throw LinkRefused("LINK_MALFORMED")
        val iat = c.long("iat") ?: throw LinkRefused("LINK_MALFORMED")
        val t = now()
        if (t >= exp) throw LinkRefused("REQUEST_EXPIRED")
        if (iat > t + SKEW) throw LinkRefused("LINK_SIGNATURE_INVALID")
        val money = try {
            Money(c.str("amount") ?: "", c.str("currency") ?: "")
        } catch (e: IllegalArgumentException) {
            throw LinkRefused("LINK_MALFORMED")
        }
        return VerifiedLink(
            requestId = id,
            tenantId = c.str("tenant_id") ?: throw LinkRefused("LINK_MALFORMED"),
            merchantId = c.str("merchant_id") ?: throw LinkRefused("LINK_MALFORMED"),
            terminalId = c.str("terminal_id") ?: throw LinkRefused("LINK_MALFORMED"),
            money = money,
            expiresAt = exp,
        )
    }

    companion object {
        const val TYPE = "facepal-link+jws"
        private const val SKEW = 60L
        val REQUEST_ID = Regex("^rq_[0-9A-HJKMNP-TV-Z]{26}$")
        private val PATH = Regex("^/r/(rq_[0-9A-HJKMNP-TV-Z]{26})$")
    }
}

/** Where FacePal's public keys come from: the JWKS, refreshed once when a key ID is unknown. */
fun interface KeySource {
    fun key(kid: String?): java.security.interfaces.ECPublicKey?
}

class LinkRefused(val code: String) : RuntimeException(code)
