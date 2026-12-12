package example.facepal.trustengine.approval

import com.nimbusds.jose.util.Base64URL
import example.facepal.crypto.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.security.interfaces.ECPublicKey

/** The other checks of the trust engine, and their order. */
class ChecksTest {
    private fun refusal(w: World, jws: String, evidence: String = w.encode(w.evidenceRecord())) =
        w.verifier.verify("sbka", w.request, jws, evidence)

    private fun b64(s: String) = Base64URL.encode(s).toString()

    @Test
    fun `a changed payload under the original signature is refused`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val parts = w.sign(w.challenge(evidence)).split('.')
        val tampered = w.challenge(evidence).also { it["amount"] = "8750.00" }
        val jws = parts[0] + "." + b64(w.mapper.writeValueAsString(tampered)) + "." + parts[2]
        assertEquals(Verdict.Refused("SIGNATURE_INVALID"), refusal(w, jws, evidence))
    }

    @Test
    fun `a signature by another key under the customer's key ID is refused`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val jws = w.sign(w.challenge(evidence), with = TestKeys.signer("key-dev-1"))
        assertEquals(Verdict.Refused("SIGNATURE_INVALID"), refusal(w, jws, evidence))
    }

    @Test
    fun `unknown, other-bank, suspended and revoked devices are refused`() {
        World().let { w ->
            assertEquals(
                Verdict.Refused("DEVICE_UNKNOWN"),
                refusal(w, w.sign(w.challenge(w.encode(w.evidenceRecord())), with = TestKeys.signer("key-nobody"))),
            )
        }
        World().let { w ->
            w.devices[w.device.keyId] = w.device.copy(tenantId = "sbkc")
            assertEquals(Verdict.Refused("DEVICE_UNKNOWN"), w.approve().first)
        }
        World().let { w ->
            w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.REVOKED)
            assertEquals(Verdict.Refused("DEVICE_REVOKED"), w.approve().first)
        }
        World().let { w ->
            w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.SUSPENDED)
            assertEquals(Verdict.Refused("DEVICE_REVOKED"), w.approve().first)
        }
        // CU-03, CU-06 (ADR-0043): the vault names a block or a re-enrolment request; anything else stays DEVICE_REVOKED.
        for (code in listOf("FACEPAL_BLOCKED", "REENROLMENT_REQUIRED")) {
            World().let { w ->
                w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.SUSPENDED, refusal = code)
                assertEquals(Verdict.Refused(code), w.approve().first)
            }
        }
        World().let { w ->
            w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.SUSPENDED, refusal = "SOMETHING_ELSE")
            assertEquals(Verdict.Refused("DEVICE_REVOKED"), w.approve().first)
        }
        World().let { w ->
            w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.REVOKED, refusal = "FACEPAL_BLOCKED")
            assertEquals(Verdict.Refused("DEVICE_REVOKED"), w.approve().first)
        }
    }

    @Test
    fun `CU-04 an acceptance carries the customer's own limits for the risk engine`() {
        val w = World()
        val limits = CustomerLimits("500.00", "2000.00", "ILS")
        w.devices[w.device.keyId] = w.device.copy(limits = limits)
        assertEquals(limits, (w.approve().first as Verdict.Accepted).customerLimits)
    }

    @Test
    fun `a device revoked after one approval cannot approve again`() {
        val w = World()
        assertInstanceOf(Verdict.Accepted::class.java, w.approve().first)
        w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.REVOKED)
        w.request = w.request.copy(id = "rq_01JF8Q2K9D4X7M5N3P2R6S8T1A", nonce = "Zz9bT2mL8nR4kP0sW7yAq3")
        assertEquals(Verdict.Refused("DEVICE_REVOKED"), w.approve().first)
    }

    @Test
    fun `requests that are not waiting are refused`() {
        for (status in listOf("AUTHORISED", "CANCELLED", "EXPIRED", "DECLINED")) {
            val w = World()
            w.request = w.request.copy(status = status)
            assertEquals(Verdict.Refused("REQUEST_NOT_PENDING"), w.approve().first, status)
        }
    }

    @Test
    fun `malformed challenges are refused`() {
        val cases: List<Pair<String, (MutableMap<String, Any?>) -> Unit>> =
            listOf(
                "unknown member" to { c -> c["note"] = "x" },
                "missing amount" to { c -> c.remove("amount") },
                "amount as a number" to { c -> c["amount"] = 87.5 },
                "amount with one decimal" to { c -> c["amount"] = "87.5" },
                "lower-case currency" to { c -> c["currency"] = "ils" },
                "date without offset" to { c -> c["issued_at"] = "2026-12-09T17:41:55" },
                "impossible date" to { c -> c["issued_at"] = "2026-02-30T17:41:55Z" },
                "step_up as a string" to { c -> c["step_up"] = "true" },
                "ver as a string" to { c -> c["ver"] = "1" },
                "short nonce" to { c -> c["nonce"] = "abc" },
            )
        for ((name, change) in cases) assertEquals(Verdict.Refused("APPROVAL_MALFORMED"), World().approve(change = change).first, name)
    }

    @Test
    fun `a payload with the amount twice is refused, whichever one a parser would pick`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val json = w.mapper.writeValueAsString(
            w.challenge(evidence),
        ).replaceFirst("\"amount\":\"87.50\"", "\"amount\":\"87.50\",\"amount\":\"0.01\"")
        assertEquals(Verdict.Refused("APPROVAL_MALFORMED"), refusal(w, w.signer.sign(ApprovalVerifier.TYPE, json), evidence))
    }

    @Test
    fun `alg none and HMAC approvals are refused`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val payload = b64(w.mapper.writeValueAsString(w.challenge(evidence)))
        for (alg in listOf("none", "HS256", "RS256")) {
            val jws = b64("""{"alg":"$alg","kid":"key-dev-1","typ":"facepal-approval+jws"}""") + "." + payload + "." + b64("x".repeat(64))
            assertEquals(Verdict.Refused("APPROVAL_MALFORMED"), refusal(w, jws, evidence), alg)
        }
    }

    @Test
    fun `the signature is checked before the fields`() {
        val w = World()
        val evidence = w.encode(w.evidenceRecord())
        val jws = w.sign(w.challenge(evidence).also { it["amount"] = "1.00" }, with = TestKeys.signer("key-dev-1"))
        assertEquals(Verdict.Refused("SIGNATURE_INVALID"), refusal(w, jws, evidence))
    }

    @Test
    fun `evidence that fails a check is refused and the request can still be approved`() {
        fun record(w: World, change: (MutableMap<String, Any?>) -> Unit) = w.evidenceRecord().also(change)

        @Suppress("UNCHECKED_CAST")
        fun scores(r: MutableMap<String, Any?>) = r["scores"] as MutableMap<String, Any?>

        @Suppress("UNCHECKED_CAST")
        fun device(r: MutableMap<String, Any?>) = r["device"] as MutableMap<String, Any?>
        val cases: List<Triple<String, (MutableMap<String, Any?>) -> Unit, String>> =
            listOf(
                Triple("attestation failed", { r -> r["attestation"] = "failed" }, "EVIDENCE_ATTESTATION_FAILED"),
                Triple("attestation unavailable", { r -> r["attestation"] = "not_available" }, "EVIDENCE_ATTESTATION_FAILED"),
                Triple("virtual camera", { r -> r["camera_integrity"] = "virtual" }, "EVIDENCE_CAMERA_NOT_REAL"),
                Triple("rooted phone", { r -> device(r)["rooted"] = true }, "EVIDENCE_DEVICE_ROOTED"),
                Triple("weak match", { r -> scores(r)["match"] = 0.89 }, "EVIDENCE_MATCH_LOW"),
                Triple("weak liveness", { r -> scores(r)["liveness"] = 0.5 }, "EVIDENCE_LIVENESS_LOW"),
                Triple("no pulse", { r -> scores(r)["rppg"] = 0.1 }, "EVIDENCE_RPPG_LOW"),
                Triple("deepfake", { r -> scores(r)["deepfake"] = 0.4 }, "EVIDENCE_DEEPFAKE_HIGH"),
                Triple("an image field", { r -> r["image"] = "iVBORw0KGgo=" }, "EVIDENCE_MALFORMED"),
                Triple("score above one", { r -> scores(r)["match"] = 1.5 }, "EVIDENCE_MALFORMED"),
            )
        for ((name, change, code) in cases) {
            val w = World()
            val bad = w.encode(record(w, change))
            // The signature has proved the device by now: the refusal names it, so failed checks count (FF-08).
            val refused = w.approve(evidence = bad).first as Verdict.Refused
            assertEquals(code, refused.code, name)
            assertEquals(w.device.deviceId, refused.deviceId, name)
            // ADR-0040: a record that was read travels with its refusal (scores only); a malformed one never.
            if (code == "EVIDENCE_MALFORMED") {
                assertEquals(null, refused.evidence, name)
            } else {
                assertEquals(code != "EVIDENCE_RPPG_LOW", refused.rppgPulse, name)
                assertEquals(400L, refused.evidence!!.durations["capture"], name)
            }
            assertInstanceOf(Verdict.Accepted::class.java, w.approve().first, "$name: a new look can still approve")
        }
    }

    @Test
    fun `scores exactly on a threshold pass`() {
        val w = World()
        val r = w.evidenceRecord()

        @Suppress("UNCHECKED_CAST")
        val s = r["scores"] as MutableMap<String, Any?>
        s["match"] = 0.90
        s["liveness"] = 0.90
        s["rppg"] = 0.60
        s["deepfake"] = 0.10
        assertInstanceOf(Verdict.Accepted::class.java, w.approve(evidence = w.encode(r)).first)
    }

    @Test
    fun `evidence that is not base64url is refused`() {
        val w = World()
        for (bad in listOf("not base64!", "A", "")) {
            val jws = w.sign(w.challenge(w.encode(w.evidenceRecord())))
            assertEquals(Verdict.Refused("EVIDENCE_MALFORMED", w.device.deviceId), w.verifier.verify("sbka", w.request, jws, bad), bad)
        }
    }

    @Test
    fun `a device key on another curve is never accepted`() {
        val w = World()
        val p384 =
            java.security.KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp384r1")) }
                .generateKeyPair()
        w.devices[w.device.keyId] = w.device.copy(publicKey = p384.public as ECPublicKey)
        assertEquals(Verdict.Refused("SIGNATURE_INVALID"), w.approve().first)
    }
}
