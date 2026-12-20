package example.facepal.sdk.core

import example.facepal.facereader.CameraIntegrity
import example.facepal.facereader.LivenessEvidence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.time.Instant

class ChallengeTest {
    private val contracts = File(System.getProperty("facepal.contracts")!!)

    private fun schema(name: String) = Json.parseToJsonElement(File(contracts, name).readText()).jsonObject

    private fun assertFollowsSchema(doc: JsonObject, schema: JsonObject) {
        val props = schema["properties"]!!.jsonObject.keys
        val required = (schema["required"] as JsonArray).map { it.jsonPrimitive.content }.toSet()
        assertTrue(props.containsAll(doc.keys), "unknown fields: ${doc.keys - props}")
        assertTrue(doc.keys.containsAll(required), "missing fields: ${required - doc.keys}")
    }

    private val evidence = LivenessEvidence(
        "fc_0123456789abcdef",
        0.97,
        0.99,
        0.91,
        0.02,
        CameraIntegrity.REAL,
        "facereader-0.1.0-mock",
        mapOf("match" to 60L, "capture" to 400L),
    )
    private val facts = DeviceFacts("Pixel 8", "15", rooted = false, platform = "android")

    @Test
    fun `the evidence record follows the contract and its hash is over the exact bytes sent`() {
        val record = EvidenceRecord.of(evidence, "passed", facts, "1.0.0")
        val doc = Json.parseToJsonElement(String(record.bytes)).jsonObject
        assertFollowsSchema(doc, schema("liveness-evidence.schema.json"))
        assertEquals(B64.url(sha256(B64.decodeUrl(record.base64url))), record.sha256)
        assertEquals("0.97", doc["scores"]!!.jsonObject["match"].toString())
        assertEquals("""{"capture":400,"match":60}""", doc["durations_ms"].toString())
        assertEquals("1.0E-4".let { EvidenceRecord.score(1.0E-4) }, "0.0001")
        assertFalse(String(record.bytes).contains("image"))
    }

    @Test
    fun `IN-09 the evidence names the settings version the check ran under, and only when the settings gave one`() {
        val with = EvidenceRecord.of(evidence, "passed", facts, "1.0.0", settingsVersion = 4)
        val doc = Json.parseToJsonElement(String(with.bytes)).jsonObject
        assertFollowsSchema(doc, schema("liveness-evidence.schema.json"))
        assertEquals("4", doc["settings_version"].toString())
        val without = Json.parseToJsonElement(String(EvidenceRecord.of(evidence, "passed", facts, "1.0.0").bytes)).jsonObject
        assertFalse("settings_version" in without)
    }

    @Test
    fun `the challenge follows the contract, in field order, and step-up is only there when asked`() {
        val request = PayerRequest.parse(Samples.payerRequest())
        val record = EvidenceRecord.of(evidence, "passed", facts, "1.0.0")
        val key = SoftwareKey()
        val text = Challenge.payload(
            request,
            "acct_tok_1",
            Samples.DEVICE_ID,
            key.keyId,
            record,
            Instant.parse("2026-12-10T10:00:05.731Z"),
            false,
        )
        val doc = Json.parseToJsonElement(text).jsonObject
        val schema = schema("challenge.schema.json")
        assertFollowsSchema(doc, schema)
        assertEquals((schema["required"] as JsonArray).map { it.jsonPrimitive.content }, doc.keys.toList())
        assertEquals("2026-12-10T10:00:05Z", doc.str("signed_at"))
        assertEquals(record.sha256, doc.str("liveness_evidence_sha256"))
        assertEquals("87.50", doc.str("amount"))
        assertFalse(doc.containsKey("step_up"))
        val stepUp = Json.parseToJsonElement(
            Challenge.payload(request, "acct_tok_1", Samples.DEVICE_ID, key.keyId, record, Samples.NOW, true),
        ).jsonObject
        assertEquals("true", stepUp["step_up"].toString())
        assertThrows<IllegalArgumentException> { Challenge.payload(request, "", Samples.DEVICE_ID, key.keyId, record, Samples.NOW, false) }
        assertThrows<IllegalArgumentException> { Challenge.payload(request, "a", "dev_x", key.keyId, record, Samples.NOW, false) }
    }

    @Test
    fun `the contract challenge example has the same fields the SDK writes`() {
        val example = Json.parseToJsonElement(File(contracts, "examples/challenge.valid.json").readText()).jsonObject
        val request = PayerRequest.parse(Samples.payerRequest())
        val record = EvidenceRecord.of(evidence, "passed", facts, "1.0.0")
        val ours = Json.parseToJsonElement(
            Challenge.payload(request, "a", Samples.DEVICE_ID, "k", record, Samples.NOW, example.containsKey("step_up")),
        ).jsonObject
        assertEquals(example.keys, ours.keys)
    }

    @Test
    fun `a payment request must say what the signed link said`() {
        val link = LinkVerifier(Samples.LINK_HOST, FacePalKeys.source()) { Samples.NOW.epochSecond }.verify(Samples.link())
        assertTrue(PayerRequest.parse(Samples.payerRequest()).matches(link))
        assertFalse(PayerRequest.parse(Samples.payerRequest(amount = "8.75")).matches(link))
        assertTrue(PayerRequest.parse(Samples.payerRequest(stepUp = true)).stepUpRequired)
        assertFalse(PayerRequest.parse(Samples.payerRequest()).stepUpRequired)
        assertThrows<IllegalArgumentException> { PayerRequest.parse(Samples.payerRequest().replace(Samples.NONCE, "short")) }
        assertThrows<IllegalArgumentException> { PayerRequest.parse(Samples.payerRequest(id = "rq_1")) }
    }
}
