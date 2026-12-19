package example.facepal.kit

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.Socket

// Finding W4-01: Tomcat refuses a malformed URI before any servlet filter runs,
// so HardeningFilter never sees it. The answer must still say nosniff.
@SpringBootTest(classes = [KitTestApp::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TomcatHardeningTest {
    @LocalServerPort
    var port: Int = 0

    private fun raw(target: String): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 5_000
        s.getOutputStream().write("GET $target HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
        s.getInputStream().readAllBytes().toString(Charsets.ISO_8859_1)
    }

    @Test
    fun `ASVS 14_4_4 an answer Tomcat gives before the filters still says nosniff`() {
        val answer = raw("/x/%c0%ae%c0%ae/etc/passwd")
        val head = answer.substringBefore("\r\n\r\n")
        assertTrue(head.startsWith("HTTP/1.1 400"), head)
        assertTrue(head.lines().any { it.equals("X-Content-Type-Options: nosniff", ignoreCase = true) }, head)
    }

    @Test
    fun `ASVS 14_4_4 an ordinary answer carries nosniff once`() {
        val head = raw("/refuse").substringBefore("\r\n\r\n")
        assertTrue(head.lines().count { it.startsWith("X-Content-Type-Options", ignoreCase = true) } == 1, head)
    }
}
