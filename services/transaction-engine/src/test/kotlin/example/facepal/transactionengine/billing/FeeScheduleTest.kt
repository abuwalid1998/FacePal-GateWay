package example.facepal.transactionengine.billing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.math.BigDecimal

/** ADR-0036: plans, rounding and the files the engine refuses to start without. */
class FeeScheduleTest {
    private val root = File(System.getProperty("facepal.root"))

    private fun sandbox() = FeeSchedule.load(
        File(root, "platform/billing/fee-plans.yaml").path,
        File(root, "sim/seed/data/merchants.yaml").path,
        File(root, "tenants").path,
    )

    @Test
    fun `the fee is the plan's rate of the amount and the payer's bank earns its share, half-even to the cent`() {
        val s = sandbox()
        // mer_001 is on standard (1.00%) and its bank, sbka, agreed standard; sbkb's customers paid.
        val q = s.quote("87.50", "mer_001", "sbka", "sbkb")
        assertEquals("standard", q.plan)
        assertEquals("1.00", q.ratePercent)
        assertEquals("0.88", q.fee) // 0.875: half-even goes to the even cent
        assertEquals("25.00", q.sharePercent)
        assertEquals("0.22", q.revenueShare)
        assertNull(q.mismatch)
        // mer_004 is on volume (0.75%); sbka's own customer paid, so sbka's 20% share.
        val v = s.quote("1000.00", "mer_004", "sbka", "sbka")
        assertEquals("7.50", v.fee)
        assertEquals("1.50", v.revenueShare)
        assertEquals("0.00", s.quote("0.01", "mer_004", "sbka", "sbka").fee)
    }

    @Test
    fun `half-even rounding does not drift over many payments`() {
        // 0.50, 1.50 ... 99.50 at 1%: every fee is exactly half a cent. Half-up would bill 0.50 too much.
        val amounts = (0..99).map { BigDecimal("$it.50") }
        val exact = amounts.fold(BigDecimal.ZERO) { a, x -> a + x.multiply(BigDecimal("0.01")) }
        val billed = amounts.fold(BigDecimal.ZERO) { a, x -> a + FeeSchedule.part(x, BigDecimal("1.00")) }
        assertEquals(0, exact.compareTo(billed), "billed $billed against $exact")
        assertEquals(BigDecimal("0.12"), FeeSchedule.part(BigDecimal("12.50"), BigDecimal("1.00")))
        assertEquals(BigDecimal("0.14"), FeeSchedule.part(BigDecimal("13.50"), BigDecimal("1.00")))
    }

    @Test
    fun `a plan the merchant's bank does not list, or lists differently, is EX-09`() {
        val s = FeeSchedule(
            plans = mapOf("standard" to BigDecimal("1.00"), "growth" to BigDecimal("0.90")),
            merchantPlans = mapOf("m1" to "standard", "m2" to "standard", "m3" to "standard"),
            shares = mapOf("b1" to BigDecimal("20.00")),
            bankPlans = mapOf("b1" to mapOf("m2" to "growth", "m3" to "platinum")),
        )
        assertEquals("fee_plan_missing", s.quote("10.00", "m1", "b1", "b1").mismatch)
        assertEquals("fee_plan_differs", s.quote("10.00", "m2", "b1", "b1").mismatch)
        assertNull(s.quoteOnBankPlan("10.00", "m1", "b1", "b1"), "no plan listed: nothing to adjust to")
        assertNull(s.quoteOnBankPlan("10.00", "m3", "b1", "b1"), "a plan FacePal does not have: nothing to adjust to")
        val adjusted = s.quoteOnBankPlan("10.00", "m2", "b1", "b1")!!
        assertEquals("growth", adjusted.plan)
        assertEquals("0.09", adjusted.fee)
        assertNull(adjusted.mismatch)
    }

    @Test
    fun `the engine does not start on a rate outside 0_75 to 1_00, a merchant without a plan or a bank without terms`(@TempDir dir: File) {
        fun files(plans: String, merchants: String, tenant: String): Exception {
            File(dir, "plans.yaml").writeText(plans)
            File(dir, "merchants.yaml").writeText(merchants)
            File(dir, "tenants").mkdirs()
            File(dir, "tenants/b1.yaml").writeText(tenant)
            return assertThrows<IllegalArgumentException> {
                FeeSchedule.load(File(dir, "plans.yaml").path, File(dir, "merchants.yaml").path, File(dir, "tenants").path)
            }
        }
        val plans = "plans:\n  standard: { rate_percent: \"1.00\" }\n"
        val merchants = "merchants:\n  - { id: m1, bank: b1, fee_plan: standard }\n"
        val tenant = "id: b1\nbilling:\n  revenue_share_percent: \"20.00\"\n"
        assertTrue(files("plans:\n  cheap: { rate_percent: \"0.50\" }\n", merchants, tenant).message!!.contains("0.75 to 1.00"))
        assertTrue(files("plans:\n  f: { rate_percent: 1.0 }\n", merchants, tenant).message!!.contains("decimal string"))
        assertTrue(files(plans, "merchants:\n  - { id: m1, bank: b1 }\n", tenant).message!!.contains("m1"))
        assertTrue(files(plans, merchants, "id: b1\n").message!!.contains("revenue_share_percent"))
        assertTrue(files(plans, merchants, "id: b1\nbilling: { revenue_share_percent: \"120.00\" }\n").message!!.contains("0 to 100"))
    }
}
