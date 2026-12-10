package example.facepal.pos

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.util.Locale

class SlipTest {
    private val shop = Shop("Sandbox Corner Grocery Ramallah", "Al-Irsal St.", "term_001_01")
    private val zone = ZoneId.of("Asia/Hebron")
    private val approved =
        SaleResult(
            Outcome.APPROVED,
            Money("87.50", "ILS"),
            "till-0042",
            Samples.REQUEST_ID,
            Samples.PAYMENT_ID,
            "E2E20261210SBKA0001",
            Samples.NOW,
        )

    @Test
    fun `the sale slip carries the shop, amount, result and references in local time`() {
        val slip = Slip.sale(approved, shop, Locale.ENGLISH, zone)
        assertEquals(
            listOf(
                "Sandbox Corner Grocery Ramallah",
                "Al-Irsal St.",
                "Terminal             term_001_01",
                "2026-12-10 17:42:05",
                "-".repeat(32),
                "FacePal sale",
                "Amount                 ILS 87.50",
                "Result                  Approved",
                "Order                  till-0042",
                "Request",
                "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A",
                "Payment",
                "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
                "iBURAQ ref   E2E20261210SBKA0001",
                "-".repeat(32),
                "Approved with a look. Keep this",
                "slip.",
            ),
            slip.lines,
        )
        assertTrue(slip.lines.all { it.length <= Slip.WIDTH })
    }

    @Test
    fun `an Arabic slip uses Arabic words and digits`() {
        val slip = Slip.sale(approved.copy(outcome = Outcome.DECLINED, endToEndId = null), shop, Locale.forLanguageTag("ar"), zone)
        assertTrue(slip.text.contains("مرفوضة"))
        assertTrue(slip.text.contains("٢٠٢٦-١٢-١٠ ١٧:٤٢:٠٥"))
        assertTrue(slip.text.contains("٨٧٫٥٠ ILS"))
        assertFalse(slip.text.contains("مرجع براق"))
        assertFalse(slip.text.contains("تمت الموافقة بنظرة"))
    }

    @Test
    fun `the refund slip names the refund and the payment it returns`() {
        val r = RefundAnswer("rf_01JF8Q2K9D4X7M5N3P2R6S8T0A", Samples.PAYMENT_ID, "PENDING", Money("20.00", "ILS"))
        val slip = Slip.refund(r, shop, Samples.NOW, Locale.ENGLISH, zone)
        assertTrue(slip.lines.contains("FacePal refund"))
        assertTrue(slip.lines.contains("Amount                 ILS 20.00"))
        assertTrue(slip.text.contains("Refund sent: money returns in"))
        assertTrue(slip.text.contains("rf_01JF8Q2K9D4X7M5N3P2R6S8T0A"))
        assertTrue(slip.lines.all { it.length <= Slip.WIDTH })
    }

    @Test
    fun `every text has an Arabic version`() {
        assertEquals(Texts.keys, Texts.arabicKeys())
        for (o in Outcome.entries) {
            assertTrue(Texts.title(o, Locale.ENGLISH).isNotBlank() && Texts.hint(o, Locale.forLanguageTag("ar")).isNotBlank())
        }
    }
}
