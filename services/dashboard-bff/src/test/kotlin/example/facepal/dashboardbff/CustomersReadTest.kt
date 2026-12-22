package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.hasItems
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Customers module's reads and actions (ADR-0043), named by BRD CU IDs. */
class CustomersReadTest : BffTest() {
    private val fpid = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0A"
    private val device = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B"
    private val old = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0C"

    private fun customer(status: String = "ACTIVE", active: Boolean = false) =
        """{"fpid":"$fpid","status":"$status","enrolled_at":"2026-01-02T08:00:00Z","consent_at":"2026-01-02T08:00:00Z",
           "idplus_link":"verified","masked_accounts":["••••4321"],"reenrolment_requested_at":null,
           "limits":{"per_payment":"500.00","per_day":"2000.00","currency":"ILS"},
           "limit_caps":{"per_payment":"1000.00","per_day":"4000.00","currency":"ILS","iburaq_per_payment":"1000.00","iburaq_per_day":"4000.00"},
           "payment_methods":[{"id":"acc_01JF8Q2K9D4X7M5N3P2R6S8T0E","type":"account_token","label":"Current account","masked_reference":"••••4321",
             "is_default":true,"reference":"tok_secret","card_number":"4111111111111111"}],
           "blocks":[{"id":"blk_01JF8Q2K9D4X7M5N3P2R6S8T0F","scope":"device","device_id":"$device","reason_code":"DEVICE_LOST",
             "reason":"customer called from a new number","created_at":"2026-12-01T08:00:00Z","created_by":"u_csa_1","active":$active,
             "tenant_id":"sbkb"}],
           "devices":[{"id":"$device","key_id":"kid-secret","model":"Pixel 9","os":"15","platform":"android","sdk_version":"1.2.0",
             "status":"ACTIVE","enrolled_at":"2026-01-02T08:00:00Z","attestations":[{"at":"2026-01-02T08:00:00Z","type":"android_key",
             "sha256":"${"b".repeat(64)}","evidence":"AAAA"}],"public_key":"pk"},
             {"id":"$old","model":"iPhone 13","os":"17.1","platform":"ios","status":"REVOKED","revoked_at":"2026-06-01T08:00:00Z"}],
           "face_template":"AAAA","tenant_id":"sbkb"}"""

    private val check =
        """{"id":"fc_01JF8Q2K9D4X7M5N3P2R6S8T0D","created_at":"2026-12-12T08:00:00.123Z","payment_id":"pay_1","device_id":"$device",
           "result":"passed","scores":{"match":0.97,"liveness":0.99},"template":"AAAA"}"""

    private val payment =
        """{"id":"pay_1","status":"CREDITED","amount":"120.00","currency":"ILS","merchant_id":"M-12345","customer_fpid":"$fpid",
           "masked_account":"••••4321","created_at":"2026-12-12T08:00:00Z","source_account_ref":"acct_tok_secret"}"""

    @Test
    fun `CU-01 CU-02 a fraud analyst reads the profile, devices with their last face checks, nothing about a face or a card`() {
        gateway.answer("/customers/$fpid", 200, customer(active = true))
        gateway.answer("/face-checks", 200, """{"items":[$check],"next_cursor":null}""")
        gateway.answer("/face-checks", 200, """{"items":[],"next_cursor":null}""")
        signIn("u_fra_cu01", "FRA").get("/api/customers/$fpid").andExpect {
            status { isOk() }
            jsonPath("$.fpid") { value(fpid) }
            jsonPath("$.masked") { value(false) }
            jsonPath("$.idplus_link") { value("verified") }
            jsonPath("$.limits.per_day") { value("2000.00") }
            jsonPath("$.limit_caps.iburaq_per_payment") { value("1000.00") }
            jsonPath("$.payment_methods[0].label") { value("Current account") }
            jsonPath("$.payment_methods[0].masked_reference") { value("••••4321") }
            jsonPath("$.payment_methods[0].reference") { doesNotExist() }
            jsonPath("$.payment_methods[0].card_number") { doesNotExist() }
            jsonPath("$.blocks[0].reason_code") { value("DEVICE_LOST") }
            jsonPath("$.blocks[0].reason") { value("customer called from a new number") }
            jsonPath("$.blocks[0].tenant_id") { doesNotExist() }
            jsonPath("$.devices[0].id") { value(device) }
            jsonPath("$.devices[0].model") { value("Pixel 9") }
            jsonPath("$.devices[0].attestations[0].type") { value("android_key") }
            jsonPath("$.devices[0].attestations[0].evidence") { doesNotExist() }
            jsonPath("$.devices[0].public_key") { doesNotExist() }
            jsonPath("$.devices[0].key_id") { doesNotExist() }
            jsonPath("$.devices[0].last_used_at") { value("2026-12-12T08:00:00.123Z") }
            jsonPath("$.devices[0].face_checks[0].scores.match") { value(0.97) }
            jsonPath("$.devices[0].face_checks[0].template") { doesNotExist() }
            jsonPath("$.devices[1].revoked_at") { value("2026-06-01T08:00:00Z") }
            jsonPath("$.devices[1].face_checks.length()") { value(0) }
            jsonPath("$.face_template") { doesNotExist() }
            jsonPath("$.tenant_id") { doesNotExist() }
            jsonPath("$.allowed_actions") {
                value(hasItems("block_customer", "unblock_customer", "change_customer_limits", "force_re_enrolment"))
            }
        }
        val checks = gateway.calls.filter { it.path.endsWith("/face-checks") }.takeLast(2).map { it.query }
        assertEquals(listOf("device_id=$device&limit=10", "device_id=$old&limit=10"), checks)
    }

    @Test
    fun `CU-01 an auditor sees the customer masked, no free text, no actions, and the view is not audited as unmasked`() {
        gateway.answer("/customers/$fpid", 200, customer())
        signIn("u_aud_cu01", "AUD").get("/api/customers/$fpid").andExpect {
            status { isOk() }
            jsonPath("$.masked") { value(true) }
            jsonPath("$.fpid") { value("fp_…T0A") }
            jsonPath("$.devices[0].id") { value("dev_…T0B") }
            jsonPath("$.blocks[0].device_id") { value("dev_…T0B") }
            jsonPath("$.blocks[0].reason") { doesNotExist() }
            jsonPath("$.payment_methods[0].id") { value("acc_…T0E") }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        // Customer support may act on a customer but has no face checks: devices come without them.
        gateway.answer("/customers/$fpid", 200, customer())
        val before = gateway.calls.size
        signIn("u_csa_cu01", "CSA").get("/api/customers/$fpid").andExpect {
            status { isOk() }
            jsonPath("$.devices[0].face_checks") { doesNotExist() }
            jsonPath("$.allowed_actions") { value(hasItems("block_customer", "force_re_enrolment")) }
            jsonPath("$.allowed_actions") { value(not(hasItem("unblock_customer"))) }
        }
        assertTrue(gateway.calls.drop(before).none { it.path.endsWith("/face-checks") })
        for ((user, role) in listOf("u_eng_cu01" to "ENG", "u_exe_cu01" to "EXE")) {
            signIn(user, role).get("/api/customers/$fpid").andExpect { status { isForbidden() } }
        }
        signIn("u_ops_cuid", "OPS").get("/api/customers/..%2Fpayments").andExpect { status { is4xxClientError() } }
    }

    @Test
    fun `CU-01 a switched-off customer offers no actions, and a masked reader reaches a customer by payment`() {
        gateway.answer("/customers/$fpid", 200, customer(status = "SWITCHED_OFF"))
        signIn("u_frm_cu01", "FRM").get("/api/customers/$fpid").andExpect {
            jsonPath("$.status") { value("SWITCHED_OFF") }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        gateway.answer("/payments/pay_1", 200, payment)
        gateway.answer("/customers/$fpid", 200, customer())
        signIn("u_aud_cu01b", "AUD").get("/api/customers/pay_1").andExpect {
            status { isOk() }
            jsonPath("$.fpid") { value("fp_…T0A") }
        }
        assertTrue(gateway.calls.last { !it.path.endsWith("/face-checks") }.path.endsWith("/customers/$fpid"))
        gateway.answer("/payments/pay_2", 200, payment.replace("\"customer_fpid\":\"$fpid\",", ""))
        signIn("u_aud_cu01c", "AUD").get("/api/customers/pay_2").andExpect { status { isNotFound() } }
    }

    @Test
    fun `CU-05 the customer's payments are their devices' payments, shaped as transaction search shapes them`() {
        gateway.answer("/customers/$fpid", 200, customer())
        gateway.answer("/payments", 200, """{"items":[$payment],"next_cursor":"bmV4dA"}""")
        signIn("u_ops_cu05", "OPS").get("/api/customers/$fpid/payments?status=CREDITED&cursor=abc&device_id=dev_other").andExpect {
            status { isOk() }
            jsonPath("$.items[0].amount") { value("120.00") }
            jsonPath("$.items[0].customer_fpid") { value(fpid) }
            jsonPath("$.items[0].source_account_ref") { doesNotExist() }
            jsonPath("$.next_cursor") { value("bmV4dA") }
        }
        assertEquals("status=CREDITED&cursor=abc&device_id=$device&device_id=$old", gateway.calls.last().query)

        gateway.answer("/customers/$fpid", 200, customer())
        gateway.answer("/face-checks", 200, """{"items":[$check],"next_cursor":null}""")
        signIn("u_fra_cu05", "FRA").get("/api/customers/$fpid/face-checks?result=failed&device_id=dev_other").andExpect {
            status { isOk() }
            jsonPath("$.items[0].result") { value("passed") }
            jsonPath("$.items[0].template") { doesNotExist() }
        }
        assertEquals("result=failed&device_id=$device&device_id=$old", gateway.calls.last().query)

        // A customer with no devices has no payments to search for: nothing is asked.
        gateway.answer("/customers/$fpid", 200, """{"fpid":"$fpid","status":"ACTIVE","devices":[]}""")
        val before = gateway.calls.size
        signIn("u_ops_cu05b", "OPS").get("/api/customers/$fpid/payments").andExpect {
            jsonPath("$.items.length()") { value(0) }
        }
        assertEquals(before + 1, gateway.calls.size)
    }

    @Test
    fun `TX-01 an FPID in the search box finds the payments of that customer's devices`() {
        gateway.answer("/customers/$fpid", 200, customer())
        gateway.answer("/payments", 200, """{"items":[$payment],"next_cursor":null}""")
        val ops = signIn("u_ops_tx01f", "OPS")
        ops.get("/api/payments?q=$fpid&status=CREDITED").andExpect {
            status { isOk() }
            jsonPath("$.items[0].customer_fpid") { value(fpid) }
        }
        assertEquals("status=CREDITED&device_id=$device&device_id=$old", gateway.calls.last().query)

        // Nobody by that FPID in this bank, or nobody with a device: an empty list, as for any other key.
        for ((status, body) in listOf(
            404 to """{"code":"CUSTOMER_NOT_FOUND"}""",
            200 to """{"fpid":"$fpid","status":"ACTIVE","devices":[]}""",
        )) {
            gateway.answer("/customers/$fpid", status, body)
            val before = gateway.calls.size
            ops.get("/api/payments?q=$fpid").andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(0) }
            }
            assertEquals(before + 1, gateway.calls.size)
        }
    }

    @Test
    fun `CU-03 CU-04 CU-06 the customer actions go to the gateway with their bodies`() {
        gateway.answer("/customers/$fpid/blocks", 201, customer(active = true))
        signIn("u_csa_cu03", "CSA").post(
            "/api/actions",
            """{"action":"block_customer","target":"$fpid","params":{"scope":"device","device_id":"$device","reason_code":"DEVICE_LOST"},
               "reason":"phone stolen"}""",
        ).andExpect { jsonPath("$.status") { value("DONE") } }
        val call = gateway.calls.last()
        assertEquals("POST", call.method)
        assertTrue(call.body.contains("\"reason_code\":\"DEVICE_LOST\""), call.body)
        assertTrue(call.body.contains("\"device_id\":\"$device\""), call.body)

        gateway.answer("/customers/$fpid/re-enrolments", 201, customer())
        signIn("u_fra_cu06", "FRA").post(
            "/api/actions",
            """{"action":"force_re_enrolment","target":"$fpid","params":{},"reason":"face changed after surgery"}""",
        ).andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals("""{"reason":"face changed after surgery"}""", gateway.calls.last().body)

        // CU-04 waits for a fraud manager.
        signIn("u_fra_cu04", "FRA").post(
            "/api/actions",
            """{"action":"change_customer_limits","target":"$fpid","params":{"per_payment":"300.00","per_day":"1000.00","currency":"ILS"},
               "reason":"customer asked"}""",
        ).andExpect { jsonPath("$.status") { value("PENDING") } }
    }
}
