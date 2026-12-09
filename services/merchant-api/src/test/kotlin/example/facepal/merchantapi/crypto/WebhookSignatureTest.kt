package example.facepal.merchantapi.crypto

import example.facepal.merchantapi.webhooks.HttpWebhookSender
import example.facepal.merchantapi.webhooks.WebhookNotSent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WebhookSignatureTest {
    private val secret = WebhookSignature.newSecret()
    private val body = """{"id":"evt_1","type":"merchant.credited"}""".toByteArray()
    private val at = Instant.parse("2026-12-09T10:00:00Z")

    @Test
    fun `the signature is HMAC-SHA256 over the timestamp, a dot and the raw body`() {
        val header = WebhookSignature.sign(secret, at, body)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        val expected = mac.doFinal("${at.epochSecond}.".toByteArray() + body).joinToString("") { "%02x".format(it) }
        assertEquals("t=${at.epochSecond},v1=$expected", header)
        assertTrue(header.matches(Regex("^t=[0-9]+,v1=[0-9a-f]{64}$")), "the contract's pattern")
    }

    @Test
    fun `verification refuses a changed body, another secret, old or future signatures and junk`() {
        val header = WebhookSignature.sign(secret, at, body)
        assertTrue(WebhookSignature.verify(secret, header, body, at.plus(Duration.ofMinutes(5))))
        assertFalse(WebhookSignature.verify(secret, header, body, at.plus(Duration.ofMinutes(5).plusSeconds(1))), "older than 5 minutes")
        assertFalse(WebhookSignature.verify(secret, header, body, at.minus(Duration.ofMinutes(6))), "from the future")
        assertFalse(WebhookSignature.verify(secret, header, body + ' '.code.toByte(), at))
        assertFalse(WebhookSignature.verify(WebhookSignature.newSecret(), header, body, at))
        val replayed = header.replace("t=${at.epochSecond}", "t=${at.epochSecond + 600}")
        assertFalse(WebhookSignature.verify(secret, replayed, body, at.plusSeconds(600)), "a new time needs a new MAC")
        for (junk in listOf(null, "", "v1=abc", "t=1,v1=zz", "t=1,v1=${"0".repeat(64)},v0=1")) {
            assertFalse(WebhookSignature.verify(secret, junk, body, at))
        }
    }

    @Test
    fun `secrets are 256 random bits`() {
        val a = WebhookSignature.newSecret()
        assertTrue(a.matches(Regex("^whsec_[0-9a-f]{64}$")))
        assertNotEquals(a, WebhookSignature.newSecret())
    }

    @Test
    fun `webhooks are not sent to FacePal's own network`() {
        val sender = HttpWebhookSender(Duration.ofSeconds(1), allowPrivateAddresses = false)
        for (url in listOf("https://127.0.0.1/h", "https://10.1.2.3/h", "https://169.254.169.254/latest", "https://[::1]/h")) {
            assertThrows<WebhookNotSent>(url) { sender.send(url, body, "t=1,v1=" + "0".repeat(64)) }
        }
    }
}
