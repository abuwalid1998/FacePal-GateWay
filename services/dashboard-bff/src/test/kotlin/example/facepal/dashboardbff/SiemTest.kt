package example.facepal.dashboardbff

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.SiemForwarder
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import javax.net.ssl.SSLSocket

/** AD-06 and NF-15: the audit log reaches the bank's SIEM, over TLS, every entry, none twice in a row. */
class SiemTest : BffTest() {
    @Autowired lateinit var forwarder: SiemForwarder

    @Autowired lateinit var audit: AuditLog

    @Autowired lateinit var props: DashboardProperties

    private fun position(m: String) = Regex(" position=\"(\\d+)\"").find(m)!!.groupValues[1].toLong()

    /** The fake SIEM reads each connection on its own thread: wait until [p] has arrived. */
    private fun arrived(p: Long) {
        val until = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (siem.messages.none { position(it) == p } && System.nanoTime() < until) Thread.sleep(10)
    }

    @Test
    fun `AD-06 entries reach the SIEM as RFC 5424 over TLS, in order, and a failed send is sent again`() {
        // Whatever earlier tests logged, which may be more than one batch, and may still be arriving.
        while (forwarder.forward(forwarder.sockets()) > 0) Unit

        val a = audit.append("sbka", "u_adm_9", listOf("ADM"), "report.run", "RP-01:rpr_x\"]", "OK")
        val b = audit.append("sbka", "u_adm_9", listOf("ADM"), "logout", "dashboard", "OK")
        assertEquals(2, forwarder.forward(forwarder.sockets()))
        arrived(b.position)
        assertEquals(listOf(a.position, b.position), siem.messages.map(::position).filter { it >= a.position })
        val first = siem.messages.first { position(it) == a.position }
        assertTrue(
            first.startsWith("<109>1 ${a.at} facepal-dashboard-sbka dashboard-bff - report.run [facepal@32473 tenant=\"sbka\""),
            first,
        )
        assertTrue("object=\"RP-01:rpr_x\\\"\\]\"" in first, "SD values are escaped: $first")
        assertTrue("hash=\"${a.hash}\"" in first && "prev=\"${a.prevHash}\"" in first)
        assertEquals(0, forwarder.forward(forwarder.sockets()), "nothing new, nothing sent")
        assertEquals(0L, forwarder.lag)

        siem.down = true
        val c = audit.append("sbka", "u_adm_9", listOf("ADM"), "login", "dashboard", "OK")
        assertEquals(-1, forwarder.forward(forwarder.sockets()))
        TestClock.advance(Duration.ofSeconds(20))
        forwarder.forward(forwarder.sockets())
        assertTrue(forwarder.lag >= 20, "the lag shows on dashboard_siem_lag_seconds")
        siem.down = false
        assertEquals(1, forwarder.forward(forwarder.sockets()))
        arrived(c.position)
        assertEquals(c.position, position(siem.messages.last()))
        assertEquals(0L, forwarder.lag)
    }

    @Test
    fun `AD-06 a SIEM whose certificate the bank did not give is not sent anything`() {
        audit.append("sbka", "u_adm_9", listOf("ADM"), "login", "dashboard", "OK")
        val before = siem.messages.size
        val untrusted = SiemForwarder.tlsFactory("") // the JDK's trust store does not know the test CA
        val (host, port) = props.siem.address.split(':')
        val sent =
            forwarder.forward {
                (untrusted.createSocket(host, port.toInt()) as SSLSocket).apply { startHandshake() }
            }
        assertEquals(-1, sent)
        assertEquals(before, siem.messages.size)
        assertTrue(forwarder.forward(forwarder.sockets()) >= 1, "the entry is still waiting and goes once trusted")
    }

    @Test
    fun `AD-06 the forwarder runs well within 60 seconds by default`() {
        assertTrue(DashboardProperties.Siem().every <= Duration.ofSeconds(10))
        assertEquals("tls", DashboardProperties.Siem().transport)
    }
}
