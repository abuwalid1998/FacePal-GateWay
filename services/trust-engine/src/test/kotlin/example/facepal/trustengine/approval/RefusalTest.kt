package example.facepal.trustengine.approval

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File
import java.time.Duration

/**
 * J.1: one refusal per field of the signed challenge. Each case signs a challenge that is
 * correct except for that field, with the customer's real device key, so only the trust
 * engine's comparison stands between it and the money.
 */
class RefusalTest {
    private val cases: Map<String, Pair<(World, MutableMap<String, Any?>) -> Unit, String>> =
        mapOf(
            "ver" to Pair({ _, c -> c["ver"] = 2 }, "APPROVAL_MALFORMED"),
            "request_id" to Pair({ _, c -> c["request_id"] = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0Z" }, "FIELD_MISMATCH:request_id"),
            "tenant_id" to Pair({ _, c -> c["tenant_id"] = "sbkc" }, "FIELD_MISMATCH:tenant_id"),
            "amount" to Pair({ _, c -> c["amount"] = "8.75" }, "FIELD_MISMATCH:amount"),
            "currency" to Pair({ _, c -> c["currency"] = "USD" }, "FIELD_MISMATCH:currency"),
            "merchant_id" to Pair({ _, c -> c["merchant_id"] = "mer_003" }, "FIELD_MISMATCH:merchant_id"),
            "merchant_name" to Pair({ _, c -> c["merchant_name"] = "Sandbox Cafe Hebron" }, "FIELD_MISMATCH:merchant_name"),
            "terminal_id" to Pair({ _, c -> c["terminal_id"] = "term_002_02" }, "FIELD_MISMATCH:terminal_id"),
            "source_account_ref" to Pair({ _, c ->
                c["source_account_ref"] = "acct_tok_SOMEONE_ELSE"
            }, "FIELD_MISMATCH:source_account_ref"),
            "nonce" to Pair({ _, c -> c["nonce"] = "AAAAAAAAAAAAAAAAAAAAAA" }, "FIELD_MISMATCH:nonce"),
            "issued_at" to Pair({ w, c -> c["issued_at"] = w.request.issuedAt.plusSeconds(60).toString() }, "FIELD_MISMATCH:issued_at"),
            "signed_at" to Pair({ w, c -> c["signed_at"] = w.clock.instant().plusSeconds(60).toString() }, "CLOCK_SKEW"),
            "device_id" to Pair({ _, c -> c["device_id"] = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0Z" }, "FIELD_MISMATCH:device_id"),
            "key_id" to Pair({ _, c -> c["key_id"] = "key-dev-2" }, "FIELD_MISMATCH:key_id"),
            "liveness_evidence_sha256" to Pair({ _, c -> c["liveness_evidence_sha256"] = "A".repeat(43) }, "EVIDENCE_HASH_MISMATCH"),
            "step_up" to Pair({ _, c -> c["step_up"] = true }, "FIELD_MISMATCH:step_up"),
        )

    @Test
    fun `every field of the challenge contract has a refusal case`() {
        val root = System.getProperty("facepal.root") ?: "../.."
        val schema = ObjectMapper().readTree(File(root, "contracts/challenge.schema.json"))
        val fields = schema["properties"].fieldNames().asSequence().toSet()
        assertEquals(fields, cases.keys, "add a refusal case for each new challenge field")
    }

    @Test
    fun `a correct approval is accepted`() {
        val (verdict, _) = World().approve()
        val accepted = assertInstanceOf(Verdict.Accepted::class.java, verdict)
        assertEquals("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B", accepted.deviceId)
        assertEquals("acct_tok_A1", accepted.sourceAccountRef)
    }

    @TestFactory
    fun `a change to any one signed field is refused`() = cases.map { (field, case) ->
        DynamicTest.dynamicTest(field) {
            val w = World()
            val (verdict, _) = w.approve { c -> case.first(w, c) }
            assertEquals(case.second, assertInstanceOf(Verdict.Refused::class.java, verdict).code, field)
            assertEquals(0, w.replay.used.size, "a refused approval must not use up the nonce")
        }
    }

    @Test
    fun `a reused nonce is refused`() {
        val w = World()
        val (first, _) = w.approve()
        assertInstanceOf(Verdict.Accepted::class.java, first)
        // The same customer signs again for the same request (another look): a second approval.
        w.clock.advance(Duration.ofSeconds(3))
        val (second, _) = w.approve()
        assertEquals(Verdict.Refused("REPLAY"), second)
    }

    @Test
    fun `the same approval sent twice is not a replay`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val jws = w.sign(w.challenge(evidence))
        assertInstanceOf(Verdict.Accepted::class.java, w.verifier.verify("sbka", w.request, jws, evidence))
        assertInstanceOf(Verdict.Accepted::class.java, w.verifier.verify("sbka", w.request, jws, evidence))
    }

    @Test
    fun `an expired request is refused, the last second still counts`() {
        val w = World()
        w.clock.now = w.request.issuedAt.plusSeconds(120)
        assertInstanceOf(Verdict.Accepted::class.java, w.approve().first)
        val late = World()
        late.clock.now = late.request.issuedAt.plusSeconds(121)
        assertEquals(Verdict.Refused("EXPIRED"), late.approve().first)
    }

    @Test
    fun `signed before the request existed is clock skew`() {
        val w = World()
        assertEquals(Verdict.Refused("CLOCK_SKEW"), w.approve { it["signed_at"] = w.request.issuedAt.minusSeconds(6).toString() }.first)
        val ok = World()
        assertInstanceOf(Verdict.Accepted::class.java, ok.approve { it["signed_at"] = ok.clock.instant().plusSeconds(5).toString() }.first)
    }
}
