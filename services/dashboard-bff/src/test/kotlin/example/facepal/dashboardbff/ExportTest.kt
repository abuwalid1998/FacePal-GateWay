package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.notify.UnmaskedViews
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.zip.ZipInputStream

/** The payments list as a file (TX-08), large files with approval (BR-11) and the views alert (BR-10): ADR-0080. */
class ExportTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    @Autowired lateinit var views: UnmaskedViews

    private val fpid = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0B"

    private fun page(from: Int, rows: Int, next: String?, merchant: String = "mer_001"): String {
        val items = (from until from + rows).joinToString(",") {
            """{"id":"pay_$it","status":"CREDITED","amount":"87.50","currency":"ILS","merchant_id":"$merchant","customer_fpid":"$fpid",
                "created_at":"2027-01-11T08:00:00Z","smuggled":"x"}"""
        }
        return """{"items":[$items],"next_cursor":${next?.let { "\"$it\"" }}}"""
    }

    /** [pages] full pages of 500 and one last row. */
    private fun large(pages: Int = 20) {
        repeat(pages) { gateway.answer("/payments", 200, page(it * 500, 500, "c${it + 1}")) }
        gateway.answer("/payments", 200, page(pages * 500, 1, null))
    }

    private fun Browser.ask(target: String, params: String, reason: String = "month end"): String =
        post("/api/actions", """{"action":"export_data","target":"$target","params":$params,"reason":"$reason"}""")
            .andExpect { jsonPath("$.status") { value("PENDING") } }
            .andReturn().response.contentAsString.let { JSONObjectUtils.parse(it)["id"] as String }

    private fun approve(id: String, checker: String, role: String = "SUP") = signIn(checker, role).post("/api/actions/$id/approve")
        .andExpect { jsonPath("$.status") { value("DONE") } }

    @Test
    fun `TX-08 the list is exported with its filters and columns, page after page, and recorded in the audit log`() {
        gateway.answer("/payments", 200, page(0, 500, "c1", merchant = "=HYPERLINK(1)"))
        gateway.answer("/payments", 200, page(500, 2, null))
        val ops = signIn("u_ops_tx08", "OPS")
        val r = ops.get(
            "/api/payments/export?format=csv&columns=payment_id,amount,merchant_id,customer_fpid&status=CREDITED&evil=1&q=0599123456",
        )
            .andExpect { status { isOk() } }.andReturn().response
        assertTrue(
            r.getHeader("Content-Disposition")!!.startsWith("attachment; filename=\"payments_20"),
            r.getHeader("Content-Disposition"),
        )
        assertEquals("no-store", r.getHeader("Cache-Control"))
        val lines = r.contentAsByteArray.decodeToString().trim().lines()
        assertEquals(502 + 4, lines.size)
        assertTrue(lines[0].contains("status=CREDITED"))
        assertTrue(lines[1].contains("u_ops_tx08"), "the watermark")
        assertEquals("payment_id,amount,merchant_id,customer_fpid", lines[2])
        assertEquals("pay_0,87.50,'=HYPERLINK(1),$fpid", lines[3], "a formula is never run")
        assertEquals(
            listOf("q=0599123456&status=CREDITED&limit=500", "q=0599123456&status=CREDITED&limit=500&cursor=c1"),
            gateway.calls.filter { it.path == "/payments" }.map { it.query },
        )
        val entry = audit.recent("sbka", 5).first { it.userId == "u_ops_tx08" }
        assertEquals("payments.export", entry.event)
        assertTrue(entry.unmasked)
        assertTrue(entry.change!!.contains("\"rows\":502"), entry.change)
        assertFalse(entry.change!!.contains("0599123456"), "what was typed in the search box is not kept")
    }

    @Test
    fun `TX-08 a masked role exports masked customers, in Excel too`() {
        gateway.answer("/payments", 200, page(0, 1, null))
        val aud = signIn("u_aud_tx08", "AUD")
        val r = aud.get("/api/payments/export?format=xlsx&lang=ar").andExpect { status { isOk() } }.andReturn().response
        val sheet = ZipInputStream(ByteArrayInputStream(r.contentAsByteArray)).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == "xl/worksheets/sheet1.xml" }
            zip.readAllBytes().decodeToString()
        }
        assertTrue(sheet.contains("fp_…T0B") && sheet.contains("rightToLeft"))
        assertFalse(sheet.contains(fpid))
        assertFalse(audit.recent("sbka", 5).first { it.userId == "u_aud_tx08" }.unmasked)
    }

    @Test
    fun `TX-08 only a role with the export right sees the button and gets the file`() {
        // CSA works in the list but may not take it away; EXE may export, but not a list it cannot see.
        signIn("u_csa_tx08", "CSA").get("/api/payments").andExpect { jsonPath("$.may_export") { value(false) } }
        signIn("u_ops_tx08b", "OPS").get("/api/payments").andExpect { jsonPath("$.may_export") { value(true) } }
        gateway.calls.clear()
        signIn("u_csa_tx08", "CSA").get("/api/payments/export").andExpect { status { isForbidden() } }
        signIn("u_exe_tx08", "EXE").get("/api/payments/export").andExpect { status { isForbidden() } }
        assertTrue(gateway.calls.isEmpty())
        val ops = signIn("u_ops_tx08b", "OPS")
        listOf("format=pdf", "columns=payment_id,secret", "columns=status,status", "lang=fr").forEach {
            ops.get("/api/payments/export?$it").andExpect { status { isBadRequest() } }
        }
        // A gateway that stops half way gives an error, never half a file.
        gateway.answer("/payments", 200, page(0, 500, "c1"))
        gateway.answer("/payments", 503, """{"code":"DOWN"}""")
        ops.get("/api/payments/export").andExpect { status { isBadGateway() } }
    }

    @Test
    fun `BR-11 a list above 10,000 rows waits for a supervisor, whose approval is for that list and that person only`() {
        val ops = signIn("u_ops_br11", "OPS")
        val url = "/api/payments/export?format=csv&columns=payment_id&merchant_id=mer_001"
        large()
        ops.get(url).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("EXPORT_NEEDS_APPROVAL") }
        }
        val params = """{"format":"csv","columns":["payment_id"],"filters":{"merchant_id":"mer_001"}}"""
        val id = ops.ask("payments", params)
        ops.post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        approve(id, "u_sup_br11")

        large()
        val csv = ops.get(url).andExpect { status { isOk() } }.andReturn().response.contentAsByteArray.decodeToString()
        assertEquals(10_001 + 4, csv.trim().lines().size)
        large()
        ops.get(url.replace("mer_001", "mer_002")).andExpect { status { isConflict() } }
        gateway.answers.clear()
        large()
        signIn("u_ops_br11b", "OPS").get(url).andExpect { status { isConflict() } }
        TestClock.advance(Duration.ofHours(25))
        gateway.answers.clear()
        large()
        signIn("u_ops_br11", "OPS").get(url).andExpect { status { isConflict() } }
    }

    @Test
    fun `BR-11 an approval names a real list or report run`() {
        val ops = signIn("u_ops_br11c", "OPS")
        fun refused(target: String, params: String, code: String) =
            ops.post("/api/actions", """{"action":"export_data","target":"$target","params":$params,"reason":"r"}""").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(code) }
            }
        refused("rpr_000000000000000000000000", "{}", "INVALID_TARGET")
        refused("payments", """{"format":"csv","columns":["secret"],"filters":{}}""", "INVALID_PARAMETER:columns")
        refused("payments", """{"format":"csv","columns":["status"],"filters":{"evil":"1"}}""", "INVALID_PARAMETER:filters")
        signIn("u_eng_br11", "ENG").post(
            "/api/actions",
            """{"action":"export_data","target":"payments","params":{"format":"csv","columns":["status"],"filters":{}},"reason":"r"}""",
        ).andExpect { status { isForbidden() } }
    }

    @Test
    fun `BR-11 a large report opens on the page, and its file waits for approval`() {
        val rows = (0 until 10_001).joinToString(",") { """["2026-11-30","account","ILS","1","1","0","0","1.0000","1.00"]""" }
        gateway.answer(
            "/reports/RP-01",
            200,
            """{"report_id":"RP-01","generated_at":"2026-12-01T09:00:00Z","rows":[$rows],"columns":["date","funding_source","currency",
                "payments","credited","failed","in_progress","success_rate","credited_value"]}""",
        )
        val body = """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"UTC"}"""
        val ops = signIn("u_ops_br11r", "OPS")
        val run = ops.post("/api/reports/runs", body).andExpect { status { isCreated() } }.andReturn().response.contentAsString
            .let { Regex("rpr_[0-9a-f]{24}").find(it)!!.value }
        ops.get("/api/reports/runs/$run").andExpect { jsonPath("$.export") { value("needs_approval") } }
        ops.get("/api/reports/runs/$run/file").andExpect { jsonPath("$.code") { value("EXPORT_NEEDS_APPROVAL") } }
        approve(ops.ask(run, "{}"), "u_frm_br11r", "FRM")
        ops.get("/api/reports/runs/$run/file").andExpect { status { isOk() } }
        ops.get("/api/reports/runs").andExpect { jsonPath("$.items[0].export") { value("allowed") } }
    }

    @Test
    fun `TX-08 an engineer reads a report on the page but takes no file`() {
        gateway.answer(
            "/reports/RP-01",
            200,
            """{"report_id":"RP-01","generated_at":"2026-12-01T09:00:00Z","rows":[],"columns":["date","funding_source","currency",
                "payments","credited","failed","in_progress","success_rate","credited_value"]}""",
        )
        val eng = signIn("u_eng_tx08r", "ENG")
        val run = eng.post("/api/reports/runs", """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"UTC"}""")
            .andExpect { jsonPath("$.export") { value("denied") } }.andReturn().response.contentAsString
            .let { Regex("rpr_[0-9a-f]{24}").find(it)!!.value }
        eng.get("/api/reports/runs/$run/file").andExpect { status { isForbidden() } }
    }

    @Test
    fun `BR-10 a user over the bank's daily number of unmasked views is named to the supervisors once`() {
        repeat(200) { audit.append("sbka", "u_ops_br10", listOf("OPS"), "payment.view", "pay_$it", "OK", unmasked = true) }
        fun told() = Regex("views\\.over_limit").findAll(
            signIn("u_sup_br10", "SUP").get("/api/notifications?state=all").andReturn().response.contentAsString,
        ).count()
        views.tick()
        assertEquals(0, told())
        audit.append("sbka", "u_ops_br10", listOf("OPS"), "payment.view", "pay_1", "OK", unmasked = true)
        views.tick()
        views.tick()
        assertEquals(1, told())
        signIn("u_ops_br10b", "OPS").get("/api/notifications?state=all").andExpect {
            jsonPath("$.items[?(@.code == 'views.over_limit')]") { isEmpty() }
        }
    }
}
