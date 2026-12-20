package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.security.MessageDigest
import java.time.Duration

/** Reports (BRD 'Report catalogue', RP-F1 and RP-F3 to RP-F5, ADR-0030) as the BFF runs them. */
class ReportsTest : BffTest() {
    @Autowired lateinit var jdbc: JdbcClient

    private val rp01 =
        """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"UTC","generated_at":"2026-12-01T09:00:00Z",
            "columns":["date","funding_source","currency","payments","credited","failed","in_progress","success_rate","credited_value"],
            "rows":[["2026-11-30","account","ILS","5","2","2","1","0.4000","11.05"]]}"""

    private fun body(report: String, from: String = "2026-11-30", to: String = "2026-11-30") =
        """{"report_id":"$report","from":"$from","to":"$to","time_zone":"UTC"}"""

    private fun ids(json: String) = Regex("\"id\":\"(RP-[0-9]+)\"").findAll(json).map { it.groupValues[1] }.toList()

    @Test
    fun `RP-F1 the catalogue lists only the reports the user's roles may run`() {
        val ops = signIn("u_ops_rpc", "OPS").get("/api/reports").andReturn().response.contentAsString
        assertEquals(27, ids(ops).size, "every report but the regulatory three and the two access reports")
        assertTrue("RP-26" !in ids(ops) && "RP-31" !in ids(ops) && "RP-32" !in ids(ops))
        assertTrue(ops.contains(""""id":"RP-01","group":"payments","available":true"""))
        assertTrue(ops.contains(""""id":"RP-29","group":"regulatory","available":true"""), "the engine serves RP-29 (ADR-0063)")
        // ADR-0050: the transaction engine serves RP-02, 06, 07 and 25, the risk engine RP-09 to 11, 13 to 18, 20 and 28,
        // the FPID vault RP-12, and the lakehouse RP-08 and RP-19.
        val served = listOf("RP-02", "RP-06", "RP-07", "RP-08").map { it to "payments" } + ("RP-25" to "money") +
            listOf("RP-09", "RP-10", "RP-11", "RP-12").map { it to "face" } +
            listOf("RP-13", "RP-14", "RP-15", "RP-16", "RP-17", "RP-18", "RP-19", "RP-20").map { it to "fraud" }
        for ((id, group) in served) {
            assertTrue(ops.contains(""""id":"$id","group":"$group","available":true"""), id)
        }

        val audit = signIn("u_aud_rpc", "AUD").get("/api/reports").andReturn().response.contentAsString
        assertEquals(32, ids(audit).size)
        assertTrue(audit.contains(""""id":"RP-28","group":"regulatory","available":true"""))
        assertTrue(audit.contains(""""id":"RP-27","group":"regulatory","available":false"""))
        assertEquals(emptyList<String>(), ids(signIn("u_csa_rpc", "CSA").get("/api/reports").andReturn().response.contentAsString))
    }

    @Test
    fun `RP-F1 RP-F3 RP-F4 a run is watermarked, hashed, kept and audited`() {
        val user = signIn("u_ops_rp01", "OPS")
        gateway.answer("/reports/RP-01", 200, rp01)
        val run =
            user.post("/api/reports/runs", body("RP-01"), key = "rp01-key").andExpect {
                status { isCreated() }
                jsonPath("$.report_id") { value("RP-01") }
                jsonPath("$.row_count") { value(1) }
                jsonPath("$.rows[0][8]") { value("11.05") }
                jsonPath("$.watermark") {
                    value("Requested by Test u_ops_rp01 (u_ops_rp01) at ${TestClock.now}. Confidential: for the bank's staff only.")
                }
                jsonPath("$.keep_until") { value(TestClock.now.atOffset(java.time.ZoneOffset.UTC).plusMonths(13).toInstant().toString()) }
            }.andReturn().response.contentAsString
        val call = gateway.calls.single()
        assertEquals("/reports/RP-01", call.path)
        assertEquals("from=2026-11-30&to=2026-11-30&time_zone=UTC", call.query)
        val id = Regex("\"id\":\"(rpr_[0-9a-f]+)\"").find(run)!!.groupValues[1]

        val file = user.get("/api/reports/runs/$id/file").andExpect { status { isOk() } }.andReturn().response
        val bytes = file.contentAsByteArray
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(hash, file.getHeader("X-Content-SHA256"))
        assertTrue(run.contains("\"sha256\":\"$hash\""), "the stored hash matches the delivered file")
        assertTrue(file.getHeader("Content-Disposition")!!.contains("RP-01_"))
        val lines = bytes.decodeToString().removePrefix("﻿").trimEnd().split("\r\n")
        assertEquals("FacePal RP-01 from 2026-11-30 to 2026-11-30 (UTC)", lines[0])
        assertTrue(lines[1].startsWith("Requested by Test u_ops_rp01"))
        assertEquals("date,funding_source,currency,payments,credited,failed,in_progress,success_rate,credited_value", lines[2])
        assertEquals("2026-11-30,account,ILS,5,2,2,1,0.4000,11.05", lines[3])
        assertEquals(lines[1], lines.last(), "the watermark closes the file too")

        user.get("/api/reports/runs").andExpect { jsonPath("$.items[0].id") { value(id) } }
        signIn("u_ops_rp01b", "OPS").get("/api/reports/runs/$id/file").andExpect { status { isNotFound() } }
        val events = jdbc.sql("SELECT event FROM audit_log WHERE user_id = 'u_ops_rp01' ORDER BY position").query(String::class.java).list()
        assertTrue(events.containsAll(listOf("report.run", "report.download")))
    }

    @Test
    fun `RP-F1 the same Idempotency-Key gives the same run, and never runs twice`() {
        val user = signIn("u_ops_rpidem", "OPS")
        gateway.answer("/reports/RP-01", 200, rp01)
        val first = user.post("/api/reports/runs", body("RP-01"), key = "same").andReturn().response.contentAsString
        val again = user.post("/api/reports/runs", body("RP-01"), key = "same").andReturn().response.contentAsString
        assertEquals(first, again)
        assertEquals(1, gateway.calls.size)
        user.post("/api/reports/runs", body("RP-01", to = "2026-12-01"), key = "same").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("IDEMPOTENCY_CONFLICT") }
        }
    }

    @Test
    fun `RP-F3 a column the report does not name is refused, and a formula cell is defused`() {
        val user = signIn("u_ops_rp03", "OPS")
        gateway.answer(
            "/reports/RP-03",
            200,
            """{"columns":["status","reason_code","station","payments","share_of_all","customer_fpid"],"rows":[]}""",
        )
        user.post("/api/reports/runs", body("RP-03")).andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("UNEXPECTED_REPORT") }
        }
        gateway.answer(
            "/reports/RP-03",
            200,
            """{"columns":["status","reason_code","station","payments","share_of_all"],
                "rows":[["REJECTED","=HYPERLINK(\"x\")","iburaq","1","0.2000"]]}""",
        )
        val run = user.post("/api/reports/runs", body("RP-03")).andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val id = Regex("\"id\":\"(rpr_[0-9a-f]+)\"").find(run)!!.groupValues[1]
        val csv = user.get("/api/reports/runs/$id/file").andReturn().response.contentAsByteArray.decodeToString()
        assertTrue(csv.contains("REJECTED,\"'=HYPERLINK(\"\"x\"\")\",iburaq,1,0.2000"), csv)
    }

    @Test
    fun `RP-22 from the lakehouse runs through the gateway like any report (ADR-0039)`() {
        val user = signIn("u_ops_rp22", "OPS")
        gateway.answer(
            "/reports/RP-22",
            200,
            """{"report_id":"RP-22","from":"2026-12-01","to":"2026-12-11","time_zone":"UTC","generated_at":"2026-12-12T03:00:07Z",
                "columns":["business_date","run_id","break_id","end_to_end_id","payment_id","kind","amount","currency",
                           "exception_id","exception_status","owner","age_days"],
                "rows":[["2026-12-10","rcr_2","rcb_1","FPL1","pay_1","missing_in_bank","12.50","ILS","ex_1","OPEN",null,"2"]]}""",
        )
        user.post("/api/reports/runs", body("RP-22", from = "2026-12-01", to = "2026-12-11"), key = "rp22-key").andExpect {
            status { isCreated() }
            jsonPath("$.row_count") { value(1) }
            jsonPath("$.columns[6]") { value("amount") }
            jsonPath("$.rows[0][6]") { value("12.50") }
            jsonPath("$.rows[0][10]") { value(null) }
            jsonPath("$.generated_at") { value("2026-12-12T03:00:07Z") }
        }
        assertEquals("/reports/RP-22", gateway.calls.single().path)
        gateway.answer("/reports/RP-21", 503, """{"code":"REPORTS_NOT_BUILT","title":"x","status":503}""")
        user.post("/api/reports/runs", body("RP-21"), key = "rp21-key").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("REPORT_NOT_READY") }
        }
        assertTrue(
            signIn("u_ops_rp22b", "OPS").get("/api/reports").andReturn().response.contentAsString
                .contains(""""id":"RP-24","group":"money","available":true"""),
        )
    }

    @Test
    fun `RP-29 complaints and disputes come from the engine as counts per kind, channel and outcome (ADR-0063)`() {
        val exe = signIn("u_exe_rp29", "EXE")
        gateway.answer(
            "/reports/RP-29",
            200,
            """{"report_id":"RP-29","from":"2026-12-01","to":"2026-12-11","time_zone":"UTC","generated_at":"2026-12-12T03:00:07Z",
                "columns":["kind","channel","outcome","disputes","closed","closed_in_time","median_hours_to_close"],
                "rows":[["unauthorised","call_centre","refunded","4","4","3","30"],["other","branch","open","1","0","0",null]]}""",
        )
        exe.post("/api/reports/runs", body("RP-29", from = "2026-12-01", to = "2026-12-11"), key = "rp29-key").andExpect {
            status { isCreated() }
            jsonPath("$.row_count") { value(2) }
            jsonPath("$.columns[6]") { value("median_hours_to_close") }
            jsonPath("$.rows[0][2]") { value("refunded") }
            jsonPath("$.rows[1][6]") { value(null) }
        }
        assertEquals("/reports/RP-29", gateway.calls.single().path)
    }

    @Test
    fun `RP-19 merchant risk carries the month's disputes and dispute rate from the lakehouse (ADR-0063)`() {
        gateway.answer(
            "/reports/RP-19",
            200,
            """{"report_id":"RP-19","from":"2026-11-01","to":"2026-12-31","time_zone":"UTC","generated_at":"2026-12-12T03:00:07Z",
                "columns":["statement_month","merchant_id","currency","payments","refunds","refund_rate","risk_level","disputes","dispute_rate"],
                "rows":[["2026-12-01","mer_001","ILS","2","2","1.0000","high","1","0.5000"],
                        ["2026-12-01","mer_002","ILS","0","0",null,null,"1",null]]}""",
        )
        signIn("u_frm_rp19", "FRM").post("/api/reports/runs", body("RP-19", from = "2026-11-01", to = "2026-12-31"), key = "rp19-key")
            .andExpect {
                status { isCreated() }
                jsonPath("$.columns[7]") { value("disputes") }
                jsonPath("$.columns[8]") { value("dispute_rate") }
                jsonPath("$.rows[0][8]") { value("0.5000") }
                jsonPath("$.rows[1][7]") { value("1") }
                jsonPath("$.rows[1][8]") { value(null) }
            }
    }

    @Test
    fun `RP-F1 refusals - a planned report, a regulatory one without the role, a bad period`() {
        val ops = signIn("u_ops_rpno", "OPS")
        signIn("u_cmp_rpno", "CMP").post("/api/reports/runs", body("RP-26")).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REPORT_NOT_AVAILABLE") }
        }
        ops.post("/api/reports/runs", body("RP-26")).andExpect { status { isForbidden() } }
        ops.post("/api/reports/runs", body("RP-32")).andExpect { status { isForbidden() } }
        ops.post("/api/reports/runs", body("RP-99")).andExpect { status { isNotFound() } }
        ops.post("/api/reports/runs", body("RP-01", from = "2026-12-01", to = "2026-11-01")).andExpect { status { isBadRequest() } }
        ops.post("/api/reports/runs", """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"Mars/Base"}""")
            .andExpect { status { isBadRequest() } }
        signIn("u_csa_rpno", "CSA").post("/api/reports/runs", body("RP-01")).andExpect { status { isForbidden() } }
        assertEquals(0, gateway.calls.size, "nothing refused reaches the gateway")
    }

    @Test
    fun `RP-31 RP-32 the access review and audit extract come from the BFF's own records`() {
        TestClock.advance(Duration.ofDays(1))
        val day = TestClock.now.toString().take(10)
        signIn("u_sup_rp31", "SUP")
        val aud = signIn("u_aud_rp31", "AUD")
        val review =
            aud.post("/api/reports/runs", body("RP-31", from = day, to = day)).andExpect {
                status { isCreated() }
                jsonPath("$.columns[6]") { value("dormant") }
            }.andReturn().response.contentAsString
        assertTrue(review.contains("""["u_sup_rp31","Test u_sup_rp31","SUP","${TestClock.now}","1","0","no"]"""), review)

        val extract = aud.post("/api/reports/runs", body("RP-32", from = day, to = day)).andReturn().response.contentAsString
        assertTrue(extract.contains("\"u_sup_rp31\",\"SUP\",\"login\",\"dashboard\",\"OK\",\"no\""), extract)
        assertTrue(extract.contains("\"report.run\",\"RP-31:rpr_"), "the access review run is itself in the audit log")
        assertEquals(0, gateway.calls.size)
    }
}
