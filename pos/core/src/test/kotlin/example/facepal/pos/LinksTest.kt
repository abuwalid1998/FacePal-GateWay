package example.facepal.pos

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinksTest {
    private val hosts = setOf("pay.sandbox.facepal.example")
    private val id = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"

    @Test
    fun `the till presents only FacePal links for the request it created`() {
        assertTrue(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example/r/$id?sig=a.b.c", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.facepal.example/r/$id?sig=a.b.c", id)) // another environment
        assertFalse(LinkCheck(hosts).ok("http://pay.sandbox.facepal.example/r/$id?sig=a.b.c", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example/r/rq_01JF8Q2K9D4X7M5N3P2R6S8T0B?sig=a.b.c", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example/r/$id", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example/r/$id?sig=a.b", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example.evil.test/r/$id?sig=a.b.c", id))
        assertFalse(LinkCheck(hosts).ok("https://user@pay.sandbox.facepal.example/r/$id?sig=a.b.c", id))
        assertFalse(LinkCheck(hosts).ok("https://pay.sandbox.facepal.example:8443/r/$id?sig=a.b.c", id))
    }
}
