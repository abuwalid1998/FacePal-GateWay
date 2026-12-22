package example.facepal.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64

class SecretsTest {
    @Test
    fun `IN-06 a pasted secret is recognised`() {
        // Made here, so no secret is ever committed.
        val random = Base64.getEncoder().encodeToString(ByteArray(33) { (it * 37 + 11).toByte() })
        listOf(
            "-----BEGIN PRIVATE KEY-----",
            "eyJ" + "hbGciOiJub25lIn0",
            "password=" + "x",
            "client_secret: " + "x",
            "https://user:" + "pass@bank.example/hook",
            "ab12".repeat(8),
            random,
            "vault:kv/" + random,
        ).forEach { assertEquals(true, Secrets.looksLikeOne(it), it.take(12)) }
    }

    @Test
    fun `IN-06 references, names and dates are not secrets`() {
        listOf(
            "vault:kv/facepal/bank-ps-001/client-credentials",
            "hsm:slot-2/connector-tls-2026",
            "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
            "Payments operations team",
            "SBKBPS22",
            "2027-03-31",
            "10.20.0.0/16, 192.0.2.10/32",
            "فريق عمليات الدفع",
        ).forEach { assertEquals(false, Secrets.looksLikeOne(it), it) }
    }
}
