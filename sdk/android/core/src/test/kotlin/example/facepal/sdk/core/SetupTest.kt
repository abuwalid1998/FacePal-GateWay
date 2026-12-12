package example.facepal.sdk.core

import example.facepal.facereader.CaptureHost
import example.facepal.facereader.mock.MockFaceReader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

class SetupTest {
    private val host = object : CaptureHost {
        override val language = "en"
    }
    private val reader = MockFaceReader()
    private val key = SoftwareKey()
    private val sent = mutableListOf<Pair<String, String>>()
    private var forwardProblem: FacePalProblem? = null
    private var keyFailure: KeyCreationFailed? = null
    private val ils = { a: String -> Money(a, "ILS") }
    private val input = SetupInput(
        customerRef = "cust-1001",
        idplusVerified = true,
        accounts = listOf(
            AccountLink("account_token", "acct_tok_1", "Current", default = true),
            AccountLink("iburaq_alias", "+970599000001", null, false),
        ),
        bankCaps = Limits(ils("500.00"), ils("2000.00")),
        appVersion = "4.2.0",
    )
    private val consent = Consent(Samples.NOW, "consent-2026-12")
    private val device =
        DeviceCheck(DeviceFacts("Pixel 8", "15", rooted = false, platform = "android"), emulator = false, attestationAvailable = true)

    private fun setup(policy: DevicePolicy = DevicePolicy.STRICT) = Setup(
        reader,
        { keyFailure?.let { throw it } ?: EnrolmentKey(key, "strongbox", Attestation("play_integrity", "tok")) },
        { body, idem ->
            forwardProblem?.let { throw it }
            sent += body to idem
            EnrolmentReceipt("fp_1", Samples.DEVICE_ID)
        },
        policy,
        "1.0.0",
        { "idem-1" },
    )

    private fun run(
        consent: Consent? = this.consent,
        limits: Limits = Limits(ils("200.00"), ils("1000.00")),
        device: DeviceCheck = this.device,
        policy: DevicePolicy = DevicePolicy.STRICT,
        input: SetupInput = this.input,
    ) = setup(policy).run(input, consent, limits, device, host)

    @Test
    fun `setup enrols the attested key through the bank, with consent, accounts and limits`() {
        val ready = assertInstanceOf(SetupOutcome.Ready::class.java, run())
        assertEquals("fp_1", ready.receipt.fpid)
        assertEquals("acct_tok_1", ready.defaultAccount.reference)
        assertTrue(reader.hasTemplate())
        val (body, idem) = sent.single()
        assertEquals("idem-1", idem)
        val o = Json.parseToJsonElement(body).jsonObject
        assertEquals("strongbox", o["device"]!!.jsonObject.str("key_storage"))
        val pub = o["device"]!!.jsonObject["public_key"]!!.jsonObject
        assertEquals(key.keyId, pub.str("kid"))
        assertFalse(pub.containsKey("d"))
        assertEquals("""{"per_payment":"200.00","per_day":"1000.00","currency":"ILS"}""", o["limits"].toString())
        assertEquals("consent-2026-12", o["consent"]!!.jsonObject.str("wording_version"))
        // No field for a face image or template, whatever its name.
        listOf("image", "template", "photo", "embedding", "face_").forEach { assertFalse(body.contains(it), it) }
    }

    @Test
    fun `the enrolment body has only fields createEnrolment defines`() {
        val spec = File(System.getProperty("facepal.contracts")!!, "openapi/payment-v1.yaml").readText()
        val block = spec.substringAfter("    CreateEnrolment:").substringBefore("\n    Enrolment:")
        run()
        val o = Json.parseToJsonElement(sent.single().first).jsonObject
        o.keys.forEach { assertTrue(block.contains("        $it:"), "createEnrolment has no field $it") }
    }

    @Test
    fun `each phone-side check stops setup before anything is sent`() {
        assertEquals(SetupOutcome.Stopped("CONSENT_REQUIRED"), run(consent = null))
        assertEquals(SetupOutcome.Stopped("IDENTITY_NOT_VERIFIED"), run(input = input.copy(idplusVerified = false)))
        assertEquals(SetupOutcome.Stopped("LIMITS_ABOVE_BANK_CAPS"), run(limits = Limits(ils("600.00"), ils("1000.00"))))
        assertEquals(SetupOutcome.Stopped("DEVICE_ROOTED"), run(device = device.copy(facts = device.facts.copy(rooted = true))))
        assertEquals(SetupOutcome.Stopped("DEVICE_EMULATOR"), run(device = device.copy(emulator = true)))
        assertEquals(SetupOutcome.Stopped("ATTESTATION_UNAVAILABLE"), run(device = device.copy(attestationAvailable = false)))
        reader.script = MockFaceReader.Script.NOT_LIVE
        assertEquals(SetupOutcome.Stopped("FACE_SCAN_FAILED"), run())
        reader.script = MockFaceReader.Script.VIRTUAL_CAMERA
        assertEquals(SetupOutcome.Stopped("FACE_CHECK_UNAVAILABLE"), run())
        reader.script = MockFaceReader.Script.CANCEL
        assertEquals(SetupOutcome.Cancelled, run())
        assertTrue(sent.isEmpty())
        // A sandbox bank may let its test builds run on emulators.
        reader.script = MockFaceReader.Script.PASS
        assertInstanceOf(SetupOutcome.Ready::class.java, run(device = device.copy(emulator = true), policy = DevicePolicy.NONE))
    }

    @Test
    fun `a key that cannot be made in hardware, or a refused enrolment, erases the new template`() {
        keyFailure = KeyCreationFailed("KEY_NOT_IN_HARDWARE", "software key")
        assertEquals(SetupOutcome.Stopped("KEY_NOT_IN_HARDWARE"), run())
        assertFalse(reader.hasTemplate())
        keyFailure = null
        forwardProblem = FacePalProblem(422, "ATTESTATION_FAILED")
        assertEquals(SetupOutcome.Stopped("ATTESTATION_FAILED"), run())
        assertFalse(reader.hasTemplate())
    }

    @Test
    fun `card numbers never become account references`() {
        assertTrue(AccountLink.looksLikeCardNumber("4111 1111 1111 1111"))
        assertTrue(AccountLink.looksLikeCardNumber("5500-0000-0000-0004"))
        assertFalse(AccountLink.looksLikeCardNumber("4111 1111 1111 1112"))
        assertFalse(AccountLink.looksLikeCardNumber("+970599000001"))
        assertThrows<IllegalArgumentException> { AccountLink("account_token", "4111111111111111", null, false) }
        assertThrows<IllegalArgumentException> { Limits(ils("300.00"), ils("200.00")) }
    }

    @Test
    fun `every code the SDK can show has words in both languages`() {
        val strings = Json.parseToJsonElement(File(System.getProperty("facepal.strings")!!).readText()).jsonObject
        (Messages.ALL + "facepal_confirm_title").forEach { k ->
            val entry = strings[k]?.jsonObject ?: error("missing string $k")
            assertTrue(!entry.str("en").isNullOrBlank() && !entry.str("ar").isNullOrBlank(), k)
        }
        assertEquals("facepal_error_declined_by_bank", Messages.forCode("RISK_VELOCITY"))
        // ADR-0043: a bank's block and a re-enrolment request have their own words.
        assertEquals("facepal_error_blocked", Messages.forCode("FACEPAL_BLOCKED"))
        assertEquals("facepal_error_reenrol", Messages.forCode("REENROLMENT_REQUIRED"))
        assertEquals("facepal_error_generic", Messages.forCode("SOMETHING_NEW"))
    }
}

class EnrolmentReceiptTest {
    @Test
    fun `the enrolment answer gives the FPID and device ID, checked`() {
        val device = """{"id":"${Samples.DEVICE_ID}","key_id":"k","status":"ACTIVE","platform":"android"}"""
        val ok = """{"fpid":"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H","device":$device,"status":"READY"}"""
        assertEquals(EnrolmentReceipt("fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H", Samples.DEVICE_ID), EnrolmentReceipt.parse(ok))
        assertThrows<IllegalArgumentException> { EnrolmentReceipt.parse(ok.replace("fp_01", "xx_01")) }
        assertThrows<IllegalArgumentException> { EnrolmentReceipt.parse("""{"fpid":"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H"}""") }
    }
}
