package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Test

/** Reconciliation runs and breaks (ADR-0037) as the BFF serves them. */
class ReconciliationReadTest : BffTest() {
    @Test
    fun `RS-01 the exceptions team reads the bank's runs and one run's breaks, allow-listed`() {
        gateway.answer(
            "/reconciliation/runs",
            200,
            """{"items":[{"id":"rcr_2","tenant_id":"sbkb","business_date":"2026-12-10","status":"BREAKS","matched":11,
               "breaks":1,"error":"x","attempt":1}],"next_cursor":"MjAyNi0xMi0xMA"}""",
        )
        val user = signIn("u_ops_rc01", "OPS")
        user.get("/api/reconciliation/runs?limit=20&status=nope").andExpect {
            status { isOk() }
            jsonPath("$.items[0].id") { value("rcr_2") }
            jsonPath("$.items[0].status") { value("BREAKS") }
            jsonPath("$.items[0].breaks") { value(1) }
            jsonPath("$.items[0].tenant_id") { doesNotExist() }
            jsonPath("$.items[0].error") { doesNotExist() }
            jsonPath("$.next_cursor") { value("MjAyNi0xMi0xMA") }
        }
        assert(gateway.calls.last().path.endsWith("/reconciliation/runs"))
        assert(gateway.calls.last().query == "limit=20") { gateway.calls.last().query.toString() }

        gateway.answer(
            "/reconciliation/breaks",
            200,
            """{"items":[{"id":"rcb_1","run_id":"rcr_2","business_date":"2026-12-10","payment_id":"pay_1","end_to_end_id":"FPL1",
               "kind":"missing_in_iburaq","reason":"ACSC","record_kind":"payment","exception_id":"ex_1"}],"next_cursor":null}""",
        )
        user.get("/api/reconciliation/breaks?run_id=rcr_2").andExpect {
            status { isOk() }
            jsonPath("$.items[0].kind") { value("missing_in_iburaq") }
            jsonPath("$.items[0].exception_id") { value("ex_1") }
            jsonPath("$.items[0].record_kind") { doesNotExist() }
        }
        assert(gateway.calls.last().query == "run_id=rcr_2")
        user.get("/api/reconciliation/breaks?run_id=../x").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `RS-01 a role that does not work exceptions may not read reconciliation`() {
        signIn("u_vwr_rc01", "VWR").get("/api/reconciliation/runs").andExpect { status { isForbidden() } }
        signIn("u_aud_rc01", "AUD").get("/api/reconciliation/breaks").andExpect { status { isForbidden() } }
    }
}
