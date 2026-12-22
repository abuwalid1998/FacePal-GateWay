package example.facepal.dashboardbff

import example.facepal.dashboardbff.reports.Filter
import example.facepal.dashboardbff.reports.Reports
import example.facepal.dashboardbff.reports.Shape
import example.facepal.dashboardbff.support.BffTest
import example.facepal.kit.ApiProblem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The report builder (RP-F6, ADR-0073): columns, filters and totals over a catalogue report's own rows. */
class CustomReportsTest : BffTest() {
    private val rp07 = Reports.CATALOGUE.first { it.id == "RP-07" }

    // month, channel, funding_source, currency, payments, share_of_month, credited_value
    private val rows =
        listOf(
            listOf("2026-11", "in_store", "account", "ILS", "1200", "0.5", "10250.40"),
            listOf("2026-11", "online", "account", "ILS", "400", "0.2", "99.60"),
            listOf("2026-11", "online", "card", "JOD", "9", "0.1", "0.125"),
            listOf("2026-12", "online", "card", "JOD", "10", "0.2", null),
        )

    private val answer =
        """{"columns":["month","channel","funding_source","currency","payments","share_of_month","credited_value"],
            "rows":[["2026-11","in_store","account","ILS","1200","0.5","10250.40"],["2026-11","online","account","ILS","400","0.2","99.60"]]}"""

    @Test
    fun `RP-F6 totals are per group, decimal, and in the report's order`() {
        val (columns, out) = Shape(groupBy = listOf("currency"), sums = listOf("payments", "credited_value")).apply(rp07, rows)
        assertEquals(listOf("currency", "row_count", "payments", "credited_value"), columns)
        assertEquals(listOf(listOf("ILS", "2", "1600", "10350.00"), listOf("JOD", "2", "19", "0.125")), out)
        val (_, empty) = Shape(
            groupBy = listOf("month", "currency"),
            sums = listOf("credited_value"),
            filters = listOf(Filter("month", "gte", "2026-12")),
        ).apply(rp07, rows)
        assertNull(empty.single()[3], "nothing to add up is no value, not zero")
    }

    @Test
    fun `RP-F6 filters compare numbers as numbers and the rest as text`() {
        fun kept(vararg f: Filter) = Shape(columns = listOf("payments"), filters = f.toList()).apply(rp07, rows).second.map { it[0] }
        assertEquals(listOf("1200", "400"), kept(Filter("payments", "gte", "10.5")), "9 and 10 are less, though not as text")
        assertEquals(listOf("400", "9", "10"), kept(Filter("channel", "contains", "ONLINE")))
        assertEquals(listOf("9"), kept(Filter("channel", "eq", "online"), Filter("credited_value", "lte", "1")))
        assertEquals(listOf("1200", "400", "10"), kept(Filter("credited_value", "ne", "0.125")), "an empty cell is not 0.125")
    }

    @Test
    fun `RP-F6 a shape that would mislead is refused`() {
        val wrong =
            listOf(
                Shape(),
                Shape(columns = listOf("customer_fpid")),
                Shape(columns = listOf("month", "month")),
                Shape(columns = listOf("month"), sums = listOf("payments")),
                Shape(groupBy = listOf("month"), sums = listOf("share_of_month")),
                Shape(groupBy = listOf("month"), sums = listOf("credited_value")),
                Shape(groupBy = listOf("month"), columns = listOf("channel")),
                Shape(columns = listOf("month"), filters = listOf(Filter("month", "like", "x"))),
                Shape(columns = listOf("month"), filters = List(6) { Filter("month", "eq", "2026-11") }),
            )
        wrong.forEach { s -> assertEquals("INVALID_REQUEST", assertThrows<ApiProblem>(s.toString()) { s.check(rp07) }.code) }
        Shape(groupBy = listOf("month", "currency"), sums = listOf("credited_value")).check(rp07)
    }

    @Test
    fun `RP-F6 every column that can be added up is a column some report has`() {
        assertEquals(emptySet<String>(), Shape.SUMMABLE - Reports.CATALOGUE.flatMap { it.columns }.toSet())
    }

    @Test
    fun `RP-F6 a saved report runs like any other, is its owner's alone, and asks the policy for its base`() {
        val user = signIn("u_ops_custom", "OPS")
        val body = """{"name":"Value by currency","report_id":"RP-07","group_by":["currency"],"sums":["credited_value"]}"""
        val saved = user.post("/api/reports/custom", body, key = "c1").andExpect {
            status { isCreated() }
        }.andReturn().response.contentAsString
        assertEquals(saved, user.post("/api/reports/custom", body, key = "c1").andReturn().response.contentAsString)
        user.post("/api/reports/custom", body.replace("Value", "Other"), key = "c1").andExpect { status { isConflict() } }
        val id = Regex("rpc_[0-9a-f]{24}").find(saved)!!.value
        user.get("/api/reports/custom").andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].shape.group_by[0]") { value("currency") }
        }

        gateway.answer("/reports/RP-07", 200, answer)
        val period = """"report_id":"RP-07","from":"2026-11-01","to":"2026-11-30","custom_id":"$id""""
        val run =
            user.post("/api/reports/runs", "{$period}", key = "c2").andExpect {
                status { isCreated() }
                jsonPath("$.custom_name") { value("Value by currency") }
                jsonPath("$.columns[1]") { value("row_count") }
                jsonPath("$.rows[0][2]") { value("10350.00") }
            }.andReturn().response.contentAsString
        val runId = Regex("rpr_[0-9a-f]{24}").find(run)!!.value
        val csv = user.get("/api/reports/runs/$runId/file").andReturn().response.contentAsByteArray.decodeToString()
        assertTrue(csv.contains("FacePal RP-07 (Value by currency) from 2026-11-01"), csv)
        user.get("/api/reports/runs/$runId/file?format=xlsx&lang=ar").andExpect { status { isOk() } }

        val other = signIn("u_ops_custom2", "OPS")
        other.get("/api/reports/custom").andExpect { jsonPath("$.items.length()") { value(0) } }
        other.post("/api/reports/runs", "{$period}").andExpect { status { isNotFound() } }
        other.post("/api/reports/custom/$id/delete").andExpect { status { isNotFound() } }
        other.post("/api/reports/custom", """{"name":"Audit","report_id":"RP-32","columns":["at"]}""").andExpect {
            status { isForbidden() }
        }

        user.post("/api/reports/custom/$id/delete").andExpect { status { isNoContent() } }
        user.post("/api/reports/runs", "{$period}").andExpect { status { isNotFound() } }
        user.get("/api/reports/runs/$runId/file").andExpect { status { isOk() } }
    }
}
