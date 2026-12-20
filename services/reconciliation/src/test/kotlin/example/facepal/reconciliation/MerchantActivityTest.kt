package example.facepal.reconciliation

import example.facepal.kit.ApiProblem
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.DriverManager

/**
 * ME-01 (ADR-0044): gateway-v1 listMerchantActivity on a DuckDB table shaped like dbt's
 * rpt_merchant_activity. dbt/test.sh runs the same query on the real model.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MerchantActivityTest {
    private val conn = DriverManager.getConnection("jdbc:duckdb:")
    private val reports = LakehouseReports({ SingleConnectionDataSource(conn, true) }) { it in setOf("sbka", "sbkb") }

    init {
        conn.createStatement().use { s ->
            """
            create schema reports;
            create table reports.report_built (as_of_date date, built_at timestamptz);
            insert into reports.report_built values (date '2026-12-12', timestamptz '2026-12-12 03:00:07.5+00');
            create table reports.rpt_merchant_activity (merchant_id varchar, merchant_tenant_id varchar, statement_month date,
              currency varchar, payments integer, payment_value decimal(18, 2), refunds integer, refund_value decimal(18, 2),
              fees decimal(18, 2), net decimal(18, 2), refund_rate_e4 bigint, risk_level varchar,
              disputes integer, dispute_rate_e4 bigint);
            insert into reports.rpt_merchant_activity values
              ('mer_004', 'sbka', date '2026-12-01', 'ILS', 40, 2000.00, 1, 50.00, 18.00, 1932.00, 250, 'medium', 3, 750),
              ('mer_001', 'sbka', date '2026-12-01', 'ILS', 2, 137.50, 2, 50.00, 1.38, 86.12, 10000, 'high', 1, 5000),
              ('mer_001', 'sbka', date '2026-11-01', 'ILS', 3, 10.00, 0, 0.00, 0.09, 9.91, 0, 'low', 0, 0),
              ('mer_009', 'sbka', date '2026-12-01', 'ILS', 0, 0.00, 1, 5.00, 0.00, -5.00, null, null, 2, null),
              ('mer_002', 'sbkb', date '2026-12-01', 'ILS', 1, 120.00, 0, 0.00, 1.08, 118.92, 0, 'low', 0, 0)
            """.trimIndent().split(";").filter {
                it.isNotBlank()
            }.forEach { s.execute(it) }
        }
    }

    @AfterAll
    fun close() = conn.close()

    @Suppress("UNCHECKED_CAST")
    private fun items(r: Map<String, Any?>) = r["items"] as List<Map<String, Any?>>

    @Test
    fun `ME-01 ME-02 a month of the bank's merchants with decimal strings, refund rate, risk level and disputes`() {
        val r = reports.merchantActivity("sbka", "2026-12")
        assertEquals("2026-12", r["month"])
        assertEquals("2026-12-12T03:00:07Z", r["generated_at"])
        val items = items(r)
        assertEquals(listOf("mer_001", "mer_004", "mer_009"), items.map { it["merchant_id"] })
        assertEquals(
            mapOf(
                "merchant_id" to "mer_001",
                "currency" to "ILS",
                "payments" to 2,
                "payment_value" to "137.50",
                "refunds" to 2,
                "refund_value" to "50.00",
                "fees" to "1.38",
                "net" to "86.12",
                "refund_rate" to "1.0000",
                "risk_level" to "high",
                "disputes" to 1,
                "dispute_rate" to "0.5000",
            ),
            items[0],
        )
        assertEquals("0.0250", items[1]["refund_rate"])
        assertEquals("0.0750", items[1]["dispute_rate"])
        assertEquals(2, items[2]["disputes"])
        assertFalse(items[2].containsKey("dispute_rate"), "no payments, no dispute rate")
        assertEquals("-5.00", items[2]["net"])
        assertFalse(items[2].containsKey("refund_rate"), "no payments, no rate")
        assertFalse(items[2].containsKey("risk_level"))
        assertEquals(listOf("mer_002"), items(reports.merchantActivity("sbkb", "2026-12")).map { it["merchant_id"] })
    }

    @Test
    fun `ME-01 a bad month, another cell's bank or no lakehouse is refused`() {
        fun code(f: () -> Unit) = assertThrows<ApiProblem> { f() }.code
        assertEquals("INVALID_REQUEST", code { reports.merchantActivity("sbka", "2026-13") })
        assertEquals("INVALID_REQUEST", code { reports.merchantActivity("sbka", "2026-12-01") })
        assertEquals("TENANT_NOT_FOUND", code { reports.merchantActivity("sbkc", "2026-12") })
        assertEquals("LAKEHOUSE_NOT_CONFIGURED", code { LakehouseReports({ null }) { true }.merchantActivity("sbka", "2026-12") })
    }
}
