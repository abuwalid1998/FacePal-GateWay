package example.facepal.pos

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MerchantApiTest {
    @Test
    fun `with a client certificate the terminal adds no identity headers`() {
        MockWebServer().use { server ->
            server.enqueue(Samples.json(200, """{"items":[{"id":"term_001_01","location":"Ramallah","status":"ACTIVE"}]}"""))
            val terminals = MerchantApi(server.url("/").toString(), "term_001_01").terminals()
            assertEquals(listOf(TerminalEntry("term_001_01", "Ramallah", "ACTIVE")), terminals)
            val req = server.takeRequest()
            assertNull(req.getHeader("X-FacePal-Caller"))
            assertNull(req.getHeader("X-FacePal-Client"))
        }
    }

    @Test
    fun `router headers are for a local stack only`() {
        MockWebServer().use { server ->
            server.enqueue(Samples.result("WAITING"))
            val base = server.url("/")
            val api = MerchantApi(base.toString(), "term_001_01", MerchantAuth.localCell(base, "sbka", "CN=term_001_01.sbka"))
            assertEquals("WAITING", api.result(Samples.REQUEST_ID, 0).posResult)
            val req = server.takeRequest()
            assertEquals("mtls", req.getHeader("X-FacePal-Caller"))
            assertEquals("CN=term_001_01.sbka", req.getHeader("X-FacePal-Client"))
            assertEquals("sbka", req.getHeader("X-FacePal-Tenant"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MerchantAuth.localCell("https://sandbox.merchant.api.facepal.example".toHttpUrl(), "sbka", "CN=x")
        }
    }

    @Test
    fun `plain http is refused except on the local machine`() {
        assertThrows(IllegalArgumentException::class.java) { MerchantApi("http://merchant.api.facepal.example", "term_001_01") }
    }

    @Test
    fun `phone numbers are normalised and masked`() {
        assertEquals("+970599123456", PayerAlias.parse("0599-123-456")!!.e164)
        assertEquals("+972599123456", PayerAlias.parse("00972 599 123 456")!!.e164)
        assertEquals("+970599123456", PayerAlias.parse("+970599123456")!!.e164)
        assertEquals("+970 ••• ••• 456", PayerAlias.parse("+970599123456").toString())
        assertNull(PayerAlias.parse("599123456"))
        assertNull(PayerAlias.parse("+97059912345a"))
        assertNull(PayerAlias.parse("+0599123456"))
    }
}
