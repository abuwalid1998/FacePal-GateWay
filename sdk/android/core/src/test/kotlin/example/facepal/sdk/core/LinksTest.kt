package example.facepal.sdk.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Locale

class LinksTest {
    private val verifier = LinkVerifier(Samples.LINK_HOST, FacePalKeys.source()) { Samples.NOW.epochSecond }

    private fun refused(link: String) = assertThrows<LinkRefused> { verifier.verify(link) }.code

    @Test
    fun `a link FacePal signed opens the payment`() {
        val v = verifier.verify(Samples.link())
        assertEquals(Samples.REQUEST_ID, v.requestId)
        assertEquals("sbka", v.tenantId)
        assertEquals(Money("87.50", "ILS"), v.money)
        assertEquals("t-01", v.terminalId)
    }

    @Test
    fun `a link on another host, scheme, port or with user info is not FacePal's`() {
        val sig = Samples.link().substringAfter("?")
        assertEquals("LINK_NOT_FACEPAL", refused("https://pay.facepal.test.evil.example/r/${Samples.REQUEST_ID}?$sig"))
        assertEquals("LINK_NOT_FACEPAL", refused("http://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?$sig"))
        assertEquals("LINK_NOT_FACEPAL", refused("https://${Samples.LINK_HOST}:8443/r/${Samples.REQUEST_ID}?$sig"))
        assertEquals("LINK_NOT_FACEPAL", refused("https://x@${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?$sig"))
    }

    @Test
    fun `a fake POS cannot change the amount, the request, or sign with its own key`() {
        // Signature over a different amount, pasted under the original link.
        val forged = FacePalKeys.sign(LinkVerifier.TYPE, Samples.linkClaims(amount = "1.00"))
        val original = Samples.link()
        val (h, _, s) = original.substringAfter("sig=").split('.')
        val swapped = forged.split('.')[1]
        assertEquals("LINK_SIGNATURE_INVALID", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=$h.$swapped.$s"))
        // Another request's signature.
        val other = "rq_01JF8Z6X0Y3V5T7R9P1N3M5K7X"
        val otherSig = Samples.link(Samples.linkClaims(id = other), id = other).substringAfter("?")
        assertEquals("LINK_SIGNATURE_INVALID", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?$otherSig"))
        // Signed by a key FacePal never published, even with FacePal's kid.
        val rogue = FacePalKeys.sign(LinkVerifier.TYPE, Samples.linkClaims(), key = SoftwareKey())
        assertEquals("LINK_SIGNATURE_INVALID", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=$rogue"))
        val unknownKid = FacePalKeys.sign(LinkVerifier.TYPE, Samples.linkClaims(), kid = "nobody")
        assertEquals("LINK_SIGNATURE_INVALID", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=$unknownKid"))
    }

    @Test
    fun `an expired or malformed link is refused`() {
        assertEquals("REQUEST_EXPIRED", refused(Samples.link(Samples.linkClaims(exp = Samples.NOW.epochSecond))))
        assertEquals("LINK_SIGNATURE_INVALID", refused(Samples.link(Samples.linkClaims(iat = Samples.NOW.epochSecond + 600))))
        assertEquals("LINK_MALFORMED", refused(Samples.link(Samples.linkClaims(amount = "87.5"))))
        assertEquals("LINK_MALFORMED", refused("https://${Samples.LINK_HOST}/r/not-a-request?sig=x"))
        assertEquals("LINK_MALFORMED", refused(Samples.link() + "&amount=1.00"))
        assertEquals("LINK_MALFORMED", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}"))
        assertEquals("LINK_SIGNATURE_INVALID", refused("https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=abc"))
        assertEquals("LINK_MALFORMED", refused("https://${Samples.LINK_HOST}/r/ bad"))
    }

    @Test
    fun `money is a decimal string with a currency, shown per language`() {
        assertThrows<IllegalArgumentException> { Money("87.5", "ILS") }
        assertThrows<IllegalArgumentException> { Money("1e3", "ILS") }
        assertThrows<IllegalArgumentException> { Money("87.50", "ils") }
        assertThrows<IllegalArgumentException> { Money("-1.00", "ILS") }
        val m = Money("1234.50", "ILS")
        assertEquals(true, m.display(Locale.ENGLISH).contains("1,234.50"))
        val ar = m.display(Locale.forLanguageTag("ar-PS-u-nu-arab"))
        assertEquals(true, ar.contains('٫') || ar.contains('٥'), ar)
    }
}
