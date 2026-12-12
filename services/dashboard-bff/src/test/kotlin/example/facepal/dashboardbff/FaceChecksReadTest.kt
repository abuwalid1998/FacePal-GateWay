package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The Face recognition module's reads and its label action (ADR-0040), named by BRD FC IDs. */
class FaceChecksReadTest : BffTest() {
    private val check =
        """{"id":"fc_01JF8Q2K9D4X7M5N3P2R6S8T0D","created_at":"2026-12-12T08:00:00.123Z","payment_id":"pay_1",
           "device_id":"dev_01JF8Q2K9D4X7M5N3P2R6S8T0B","result":"failed","reason_code":"EVIDENCE_MATCH_LOW","failed_step":"match",
           "fraud_type":"FF-07","scores":{"match":0.41,"liveness":0.98,"rppg":0.8,"deepfake":0.01,"face_image":"iVBORw0KGgo="},
           "rppg_pulse":true,"camera_integrity":"real","attestation":"passed","device":{"model":"Pixel 9","os_version":"15","rooted":false,
           "serial":"x"},"model_version":"facereader-2026.11","sdk_version":"1.0.0","durations_ms":{"capture":400,"selfie":1},
           "template":"AAAA","tenant_id":"sbkb"}"""

    @Test
    fun `FC-01 operations read the bank's face checks, allow-listed, filters passed on`() {
        gateway.answer("/face-checks", 200, """{"items":[$check],"next_cursor":"bmV4dA"}""")
        val ops = signIn("u_ops_fc01", "OPS")
        ops.get("/api/face-checks?result=failed,blocked&device_model=SM-S921B&match_max=0.5&tenant_id=sbka&limit=20").andExpect {
            status { isOk() }
            jsonPath("$.items[0].result") { value("failed") }
            jsonPath("$.items[0].failed_step") { value("match") }
            jsonPath("$.items[0].scores.match") { value(0.41) }
            jsonPath("$.items[0].device.model") { value("Pixel 9") }
            jsonPath("$.items[0].durations_ms.capture") { value(400) }
            jsonPath("$.items[0].device_id") { value("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B") }
            jsonPath("$.next_cursor") { value("bmV4dA") }
            jsonPath("$.fraud_queue") { value(false) }
            // FC-05: nothing the gateway might add about a face, and no fields outside the allow-list.
            jsonPath("$.items[0].template") { doesNotExist() }
            jsonPath("$.items[0].scores.face_image") { doesNotExist() }
            jsonPath("$.items[0].durations_ms.selfie") { doesNotExist() }
            jsonPath("$.items[0].device.serial") { doesNotExist() }
            jsonPath("$.items[0].tenant_id") { doesNotExist() }
            // The FF classification belongs to the face fraud queue's roles.
            jsonPath("$.items[0].fraud_type") { doesNotExist() }
        }
        val call = gateway.calls.last()
        assert(call.path.endsWith("/face-checks")) { call.path }
        assertEquals("result=failed%2Cblocked&device_model=SM-S921B&match_max=0.5&limit=20", call.query)
    }

    @Test
    fun `FC-03 the face fraud queue is for the fraud roles, and an auditor sees masked devices`() {
        gateway.answer("/face-checks", 200, """{"items":[$check],"next_cursor":null}""")
        signIn("u_fra_fc03", "FRA").get("/api/face-checks?fraud_only=true").andExpect {
            status { isOk() }
            jsonPath("$.items[0].fraud_type") { value("FF-07") }
            jsonPath("$.fraud_queue") { value(true) }
        }
        assert(gateway.calls.last().query == "fraud_only=true")
        signIn("u_ops_fc03", "OPS").get("/api/face-checks?fraud_only=true").andExpect { status { isForbidden() } }
        signIn("u_sup_fc03", "SUP").get("/api/face-checks?fraud_type=FF-07").andExpect { status { isForbidden() } }

        gateway.answer("/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, check)
        signIn("u_aud_fc03", "AUD").get("/api/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D").andExpect {
            status { isOk() }
            jsonPath("$.reason_code") { value("EVIDENCE_MATCH_LOW") }
            jsonPath("$.device_id") { value("dev_…T0B") }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        // FC-06: the label button is offered only to the roles that may label.
        signIn("u_fra_fc03b", "FRA").get("/api/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D").andExpect {
            jsonPath("$.allowed_actions[0]") { value("label_face_check") }
        }
    }

    @Test
    fun `FC-01 roles without face checks in the matrix are refused`() {
        for ((user, role) in listOf("u_eng_fc" to "ENG", "u_csa_fc" to "CSA", "u_vwr_fc" to "VWR", "u_exe_fc" to "EXE")) {
            signIn(user, role).get("/api/face-checks").andExpect { status { isForbidden() } }
        }
        signIn("u_ops_fcid", "OPS").get("/api/face-checks/../payments").andExpect { status { is4xxClientError() } }
    }

    @Test
    fun `FC-04 statistics, with the FF counts for the fraud roles only`() {
        val stats =
            """{"from":"2026-12-11T00:00:00Z","to":"2026-12-12T00:00:00Z","total":6,"by_result":{"passed":1,"failed":2,"blocked":2,
               "step_up":1},"by_failed_step":{"match":1,"capture":1,"signing":1},"by_fraud_type":{"FF-05":1,"FF-07":1},
               "by_device_model":[{"key":"Pixel 9","total":4,"failed":2,"fraud":2}],"by_sdk_version":[{"key":"1.0.0","total":4,"failed":1,
               "fraud":1,"devices":["dev_1"]}],"tenant_id":"sbkb"}"""
        gateway.answer("/face-check-stats", 200, stats)
        signIn("u_frm_fc04", "FRM").get("/api/face-checks/stats?from=2026-12-11T00:00:00Z&to=2026-12-12T00:00:00Z").andExpect {
            status { isOk() }
            jsonPath("$.total") { value(6) }
            jsonPath("$.by_result.blocked") { value(2) }
            jsonPath("$.by_fraud_type.FF-07") { value(1) }
            jsonPath("$.by_device_model[0].fraud") { value(2) }
            jsonPath("$.by_sdk_version[0].devices") { doesNotExist() }
            jsonPath("$.tenant_id") { doesNotExist() }
        }
        assert(gateway.calls.last().query == "from=2026-12-11T00%3A00%3A00Z&to=2026-12-12T00%3A00%3A00Z") { gateway.calls.last().query!! }
        gateway.answer("/face-check-stats", 200, stats)
        signIn("u_ops_fc04", "OPS").get("/api/face-checks/stats").andExpect {
            status { isOk() }
            jsonPath("$.by_failed_step.match") { value(1) }
            jsonPath("$.by_fraud_type") { doesNotExist() }
            jsonPath("$.by_device_model[0].fraud") { doesNotExist() }
        }
    }

    @Test
    fun `FC-06 a fraud analyst labels a check at once, the reason goes as the note, and operations may not label`() {
        gateway.answer("/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D/labels", 200, check)
        val fra = signIn("u_fra_fc06", "FRA")
        fra.post(
            "/api/actions",
            """{"action":"label_face_check","target":"fc_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"label":"confirmed_fraud"},
               "reason":"customer reported the phone stolen"}""",
        ).andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("DONE") }
        }
        val call = gateway.calls.last()
        assertEquals("/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D/labels", call.path.substringAfter("/v1"))
        assertEquals("""{"label":"confirmed_fraud","note":"customer reported the phone stolen"}""", call.body)
        fra.post(
            "/api/actions",
            """{"action":"label_face_check","target":"fc_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"label":"maybe"},"reason":"x"}""",
        ).andExpect { status { isBadRequest() } }
        signIn("u_ops_fc06", "OPS").post(
            "/api/actions",
            """{"action":"label_face_check","target":"fc_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"label":"genuine"},"reason":"x"}""",
        ).andExpect { status { isForbidden() } }
    }
}
