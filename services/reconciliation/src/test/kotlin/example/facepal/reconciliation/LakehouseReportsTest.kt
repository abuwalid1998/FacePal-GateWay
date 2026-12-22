package example.facepal.reconciliation

import example.facepal.kit.ApiProblem
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.DriverManager

/**
 * RP-08, RP-19 (ADR-0050) and RP-21 to RP-24 (ADR-0039) on DuckDB tables shaped like the dbt models: each report is cut to
 * the asking bank, money stays a decimal string, and the build time is `generated_at`.
 * dbt/test.sh runs the same queries on the real models against hand-worked results.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LakehouseReportsTest {
    private val conn = DriverManager.getConnection("jdbc:duckdb:")
    private val ds = SingleConnectionDataSource(conn, true)
    private val reports = LakehouseReports({ ds }) { it in setOf("sbkb", "sbka") }

    init {
        conn.createStatement().use { s ->
            """
            create schema reports;
            create table reports.report_built (as_of_date date, built_at timestamptz);
            insert into reports.report_built values (date '2026-12-12', timestamptz '2026-12-12 03:00:07.5+00');
            create table reports.rpt_settlement_reconciliation (tenant_id varchar, business_date date, rail varchar, run_id varchar,
              attempt integer, status varchar, facepal_records integer, matched integer, breaks integer, carried integer,
              error varchar, missing_in_iburaq integer, missing_in_facepal integer, missing_in_bank integer,
              missing_in_acquirer integer, amount_differs integer);
            insert into reports.rpt_settlement_reconciliation values
              ('sbkb', date '2026-12-10', 'bank', 'rcr_2', 2, 'BREAKS', 3, 2, 1, 0, null, 0, 0, 1, 0, 0),
              ('sbkb', date '2026-12-11', 'bank', 'rcr_3', 1, 'MATCHED', 4, 4, 0, 0, null, 0, 0, 0, 0, 0),
              ('sbkb', date '2026-12-01', 'bank', 'rcr_1', 1, 'FAILED', 0, 0, 0, 0, 'ENGINE_UNAVAILABLE', 0, 0, 0, 0, 0),
              ('sbka', date '2026-12-10', 'bank', 'rcr_9', 1, 'MATCHED', 9, 9, 0, 0, null, 0, 0, 0, 0, 0);
            create table reports.rpt_reconciliation_breaks (tenant_id varchar, business_date date, run_id varchar,
              break_id varchar, end_to_end_id varchar, payment_id varchar, kind varchar, amount decimal(18, 2), currency varchar,
              exception_id varchar, exception_status varchar, owner varchar, age_days integer, is_open boolean);
            insert into reports.rpt_reconciliation_breaks values
              ('sbkb', date '2026-12-10', 'rcr_2', 'rcb_1', 'FPL1', 'pay_1', 'missing_in_bank', 12.50, 'ILS', 'ex_1', 'OPEN', null, 2, true),
              ('sbkb', date '2026-12-10', 'rcr_2', 'rcb_2', 'FPL2', 'pay_2', 'amount_differs', 3.00, 'ILS', 'ex_2', 'RESOLVED', 'u_1', 2, false),
              ('sbka', date '2026-12-10', 'rcr_9', 'rcb_9', 'FPL9', 'pay_9', 'missing_in_bank', 1.00, 'ILS', 'ex_9', 'OPEN', null, 2, true);
            create table reports.rpt_fee_statement_by_merchant (merchant_tenant_id varchar, billing_month date, merchant_id varchar,
              currency varchar, payments integer, payment_value decimal(18, 2), fees decimal(18, 2), fee_differences integer);
            insert into reports.rpt_fee_statement_by_merchant values
              ('sbka', date '2026-11-01', 'mer_001', 'ILS', 2, 150.00, 1.35, 0),
              ('sbka', date '2026-11-01', 'mer_002', 'ILS', 1, 10.00, 0.10, 1),
              ('sbka', date '2026-12-01', 'mer_001', 'ILS', 1, 20.00, 0.18, 0),
              ('sbkb', date '2026-11-01', 'mer_777', 'ILS', 1, 5.00, 0.05, 0);
            create table reports.rpt_revenue_share_statement (payer_tenant_id varchar, billing_month date, currency varchar,
              payments integer, payment_value decimal(18, 2), fees decimal(18, 2), revenue_share decimal(18, 2), facepal_net decimal(18, 2));
            insert into reports.rpt_revenue_share_statement values
              ('sbkb', date '2026-11-01', 'ILS', 3, 160.00, 1.45, 0.36, 1.09),
              ('sbka', date '2026-11-01', 'ILS', 1, 5.00, 0.05, 0.01, 0.04);
            create table reports.rpt_merchant_activity (merchant_id varchar, merchant_tenant_id varchar, statement_month date,
              currency varchar, payments integer, payment_value decimal(18, 2), refunds integer, refund_value decimal(18, 2),
              fees decimal(18, 2), net decimal(18, 2), refund_rate_e4 bigint, risk_level varchar,
              disputes integer, dispute_rate_e4 bigint);
            insert into reports.rpt_merchant_activity values
              ('mer_001', 'sbka', date '2026-11-01', 'ILS', 3, 300.00, 1, 50.00, 2.70, 247.30, 3333, 'high', 1, 3333),
              ('mer_001', 'sbka', date '2026-12-01', 'ILS', 4, 80.00, 0, 0.00, 0.72, 79.28, 0, 'low', 0, 0),
              ('mer_002', 'sbka', date '2026-11-01', 'ILS', 0, 0.00, 1, 10.00, 0.00, -10.00, null, null, 1, null),
              ('mer_777', 'sbkb', date '2026-11-01', 'ILS', 1, 5.00, 0, 0.00, 0.05, 4.95, 0, 'low', 0, 0);
            """.trimIndent().split(";").filter {
                it.isNotBlank()
            }.forEach { s.execute(it) }
        }
    }

    @AfterAll
    fun close() = conn.close()

    private fun run(tenant: String, id: String, from: String, to: String, merchant: String? = null) =
        reports.run(tenant, id, from, to, "Asia/Hebron", merchant)

    @Suppress("UNCHECKED_CAST")
    private fun rows(r: Map<String, Any?>) = r["rows"] as List<List<String?>>

    @Test
    fun `RP-21 is the bank's own runs in the period, with the build time as generated_at`() {
        val r = run("sbkb", "RP-21", "2026-12-02", "2026-12-11")
        assertEquals(
            listOf(
                "business_date", "rail", "run_id", "attempt", "status", "facepal_records", "matched", "breaks", "carried", "error",
                "missing_in_iburaq", "missing_in_facepal", "missing_in_bank", "missing_in_acquirer", "amount_differs",
            ),
            r["columns"],
        )
        assertEquals(listOf("rcr_2", "rcr_3"), rows(r).map { it[2] })
        assertEquals(listOf("2026-12-10", "bank", "rcr_2", "2", "BREAKS", "3", "2", "1", "0", null, "0", "0", "1", "0", "0"), rows(r)[0])
        assertEquals("2026-12-12T03:00:07Z", r["generated_at"])
        assertEquals("2026-12-02", r["from"])
    }

    @Test
    fun `RP-22 is the bank's open breaks, amounts as decimal strings`() {
        val r = run("sbkb", "RP-22", "2026-12-01", "2026-12-31")
        assertEquals(
            listOf(listOf("2026-12-10", "rcr_2", "rcb_1", "FPL1", "pay_1", "missing_in_bank", "12.50", "ILS", "ex_1", "OPEN", null, "2")),
            rows(r),
        )
    }

    @Test
    fun `RP-23 counts whole months from the month of from and can be cut to one merchant`() {
        assertEquals(
            listOf(
                listOf("2026-11-01", "mer_001", "ILS", "2", "150.00", "1.35", "0"),
                listOf("2026-11-01", "mer_002", "ILS", "1", "10.00", "0.10", "1"),
            ),
            rows(run("sbka", "RP-23", "2026-11-20", "2026-11-30")),
        )
        assertEquals(listOf("2026-11-01", "2026-12-01"), rows(run("sbka", "RP-23", "2026-11-20", "2026-12-31", "mer_001")).map { it[0] })
    }

    @Test
    fun `RP-24 is the payer bank's share and never another bank's`() {
        assertEquals(
            listOf(listOf("2026-11-01", "ILS", "3", "160.00", "1.45", "0.36", "1.09")),
            rows(run("sbkb", "RP-24", "2026-11-01", "2026-11-30")),
        )
        assertEquals(emptyList<Any>(), rows(run("sbkb", "RP-24", "2026-12-01", "2026-12-31")))
    }

    @Test
    fun `RP-08 merchant activity per month, from the month of from, net as written, disputes, cut to one merchant`() {
        val r = run("sbka", "RP-08", "2026-11-20", "2026-12-31")
        assertEquals(
            listOf("statement_month", "merchant_id", "currency", "payments", "payment_value") +
                listOf("refunds", "refund_value", "fees", "net", "disputes"),
            r["columns"],
        )
        assertEquals(
            listOf(
                listOf("2026-11-01", "mer_001", "ILS", "3", "300.00", "1", "50.00", "2.70", "247.30", "1"),
                listOf("2026-11-01", "mer_002", "ILS", "0", "0.00", "1", "10.00", "0.00", "-10.00", "1"),
                listOf("2026-12-01", "mer_001", "ILS", "4", "80.00", "0", "0.00", "0.72", "79.28", "0"),
            ),
            rows(r),
        )
        assertEquals(listOf("2026-11-01", "2026-12-01"), rows(run("sbka", "RP-08", "2026-11-01", "2026-12-31", "mer_001")).map { it[0] })
        assertEquals(emptyList<Any>(), rows(run("sbka", "RP-08", "2026-11-01", "2026-12-31", "mer_777")))
    }

    @Test
    fun `RP-19 merchant risk, the refund and dispute rates as four-digit decimals and none for a month without payments`() {
        val r = run("sbka", "RP-19", "2026-11-01", "2026-11-30")
        assertEquals(
            listOf("statement_month", "merchant_id", "currency", "payments", "refunds") +
                listOf("refund_rate", "risk_level", "disputes", "dispute_rate"),
            r["columns"],
        )
        assertEquals(
            listOf(
                listOf("2026-11-01", "mer_001", "ILS", "3", "1", "0.3333", "high", "1", "0.3333"),
                listOf("2026-11-01", "mer_002", "ILS", "0", "1", null, null, "1", null),
            ),
            rows(r),
        )
    }

    @Test
    fun `wrong requests are refused with their codes`() {
        fun code(block: () -> Unit) = assertThrows<ApiProblem> { block() }.code
        assertEquals("NOT_FOUND", code { run("sbkb", "RP-01", "2026-12-01", "2026-12-02") })
        assertEquals("TENANT_NOT_FOUND", code { run("sbkz", "RP-21", "2026-12-01", "2026-12-02") })
        assertEquals("INVALID_REQUEST", code { run("sbkb", "RP-21", "2026-12-02", "2026-12-01") })
        assertEquals("INVALID_REQUEST", code { run("sbkb", "RP-21", "2026-12-01", "2026-12-02", "mer_001") })
        assertEquals("INVALID_REQUEST", code { run("sbka", "RP-23", "2026-12-01", "2026-12-02", "mer_0'1") })
        assertEquals("INVALID_REQUEST", code { run("sbka", "RP-19", "2026-12-01", "2026-12-02", "mer_0'1") })
        assertEquals("INVALID_REQUEST", code { run("sbkb", "RP-22", "2026-12-01", "2026-12-02", "mer_001") })
        assertEquals("INVALID_REQUEST", code { reports.run("sbkb", "RP-21", "2026-12-01", "2026-12-02", "Mars/Base", null) })
        val none = LakehouseReports({ null }) { true }
        assertEquals("LAKEHOUSE_NOT_CONFIGURED", code { none.run("sbkb", "RP-21", "2026-12-01", "2026-12-02", "UTC", null) })
    }

    @Test
    fun `before the first build the reports say so`() {
        val c = DriverManager.getConnection("jdbc:duckdb:")
        c.createStatement().use {
            it.execute("create schema reports")
            it.execute("create table reports.report_built (as_of_date date, built_at timestamptz)")
        }
        val r = LakehouseReports({ SingleConnectionDataSource(c, true) }) { true }
        assertEquals("REPORTS_NOT_BUILT", assertThrows<ApiProblem> { r.run("sbkb", "RP-24", "2026-12-01", "2026-12-02", "UTC", null) }.code)
        c.close()
    }

    @Test
    fun `cells are strings and a float is never one`() {
        assertEquals("0.10", LakehouseReports.cell(java.math.BigDecimal("0.10")))
        assertThrows<IllegalStateException> { LakehouseReports.cell(0.1) }
        val (sql, names) = LakehouseReports.bind("-- :ignored\nselect 1 where a = :bank and (:merchant = '' or m = :merchant)")
        assertEquals("select 1 where a = ? and (? = '' or m = ?)", sql)
        assertEquals(listOf("bank", "merchant", "merchant"), names)
    }
}
