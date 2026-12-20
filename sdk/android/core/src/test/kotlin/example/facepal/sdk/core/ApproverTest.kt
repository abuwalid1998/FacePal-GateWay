package example.facepal.sdk.core

import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FailureReason
import example.facepal.facereader.mock.MockFaceReader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

class ApproverTest {
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("FacePal Test CA").build()
    private val serverCert = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("localhost").build()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val store = MemoryStore()
    private val reader = MockFaceReader()
    private val key = SoftwareKey()
    private val host = object : CaptureHost {
        override val language = "ar"
    }
    private var clock: Instant = Samples.NOW

    // What the fake FacePal answers; tests change these.
    private var payerRequest = Samples.payerRequest()
    private var approvalAnswer: () -> MockResponse = {
        MockResponse().setResponseCode(202).setBody("""{"id":"pay_1","status":"AUTHORISED"}""")
    }
    private var settingsJws = Samples.settings()

    private val ui = object : ApprovalUi {
        var account: AccountLink? = AccountLink("account_token", "acct_tok_1", "Current", default = true)
        val retries = mutableListOf<FailureReason>()
        var keepTrying = true
        var shown: PaymentSummary? = null

        override fun confirm(summary: PaymentSummary, accounts: List<AccountLink>): AccountLink? {
            shown = summary
            return account
        }

        override fun retry(reason: FailureReason, attemptsLeft: Int): Boolean {
            retries += reason
            return keepTrying
        }
    }

    @BeforeEach
    fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (request.path) {
                    "/.well-known/jwks.json" -> MockResponse().setBody(FacePalKeys.jwks())
                    "/v1/sdk-settings/sbka" -> MockResponse().setBody("""{"settings_jws":"$settingsJws"}""")
                    "/v1/payment-requests/${Samples.REQUEST_ID}" -> MockResponse().setBody(payerRequest)
                    "/v1/payment-requests/${Samples.REQUEST_ID}/approval" -> approvalAnswer()
                    else -> MockResponse().setResponseCode(404).setBody("""{"code":"NOT_FOUND"}""")
                }
            }
        }
        server.start()
        reader.enrol(host)
    }

    @AfterEach
    fun stop() = server.shutdown()

    private fun pin(cert: HeldCertificate) = okhttp3.CertificatePinner.pin(cert.certificate)

    private fun core(pins: List<String> = listOf(pin(serverCert), pin(ca))): FacePalCore {
        val env = FacePalEnvironment.custom(server.url("/").toString(), Samples.LINK_HOST, pins)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        return FacePalCore(env, "sbka", FacePalApi(env, http), store, "1.0.0", DeviceFacts("Pixel 8", "15", false, "android")) {
            clock.epochSecond
        }
    }

    private fun enrolled(core: FacePalCore = core()): FacePalCore = core.apply {
        deviceId = Samples.DEVICE_ID
        accounts = listOf(AccountLink("account_token", "acct_tok_1", "Current", default = true))
        refreshSettings()
    }

    private fun approver(core: FacePalCore = enrolled(), key: DeviceKey? = this.key) =
        Approver(core, reader, key, { "idem-approval-1" }, { clock })

    private fun approve(start: ApprovalStart = ApprovalStart.Link(Samples.link())) = approver().approve(start, ui, host)

    private fun approvals() = requests.filter { it.method == "POST" }

    @Test
    fun `a signed link, a matching request, a passing face check and the device key make one approval`() {
        val result = assertInstanceOf(FacePalResult.Approved::class.java, approve())
        assertEquals("pay_1", result.paymentId)
        assertEquals("Café Yafa", ui.shown!!.merchantName)
        val post = approvals().single()
        assertEquals("idem-approval-1", post.getHeader("Idempotency-Key"))
        val proof = Jws.parse(post.getHeader("X-FacePal-App-Attestation")!!, DeviceProofs.TYPE)
        assertTrue(proof.isSignedBy(key.publicKey))
        assertEquals("/v1/payment-requests/${Samples.REQUEST_ID}/approval", proof.payload.str("htu"))
        val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
        val approval = Jws.parse(body.str("approval_jws")!!, Challenge.TYPE)
        assertTrue(approval.isSignedBy(key.publicKey))
        assertEquals(key.keyId, approval.kid)
        assertEquals("acct_tok_1", approval.payload.str("source_account_ref"))
        assertEquals(B64.url(sha256(B64.decodeUrl(body.str("liveness_evidence")!!))), approval.payload.str("liveness_evidence_sha256"))
        // The GET carried its own device proof.
        val get = requests.single { it.path == "/v1/payment-requests/${Samples.REQUEST_ID}" }
        assertEquals("GET", Jws.parse(get.getHeader("X-FacePal-App-Attestation")!!, DeviceProofs.TYPE).payload.str("htm"))
    }

    @Test
    fun `IN-09 the approval's evidence tells FacePal which rollout version the phone holds`() {
        settingsJws = Samples.settings(Samples.settingsClaims(rolloutVersion = "7"))
        assertInstanceOf(FacePalResult.Approved::class.java, approve())
        val body = Json.parseToJsonElement(approvals().single().body.readUtf8()).jsonObject
        val evidence = Json.parseToJsonElement(String(B64.decodeUrl(body.str("liveness_evidence")!!))).jsonObject
        assertEquals("7", evidence["settings_version"].toString())
    }

    @Test
    fun `a push with only a request ID approves too`() {
        assertInstanceOf(FacePalResult.Approved::class.java, approve(ApprovalStart.RequestId(Samples.REQUEST_ID)))
    }

    @Test
    fun `a request that differs from its signed link is never shown or signed`() {
        payerRequest = Samples.payerRequest(amount = "870.00")
        assertEquals(FacePalResult.Declined("REQUEST_MISMATCH"), approve())
        assertNull(ui.shown)
        assertTrue(approvals().isEmpty())
    }

    @Test
    fun `a forged link stops before FacePal is even asked for the request`() {
        val forged = "https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=" +
            FacePalKeys.sign(LinkVerifier.TYPE, Samples.linkClaims(), key = SoftwareKey())
        assertEquals(FacePalResult.Declined("LINK_SIGNATURE_INVALID"), approve(ApprovalStart.Link(forged)))
        assertTrue(requests.none { it.path!!.startsWith("/v1/payment-requests") })
    }

    @Test
    fun `a request already answered or expired is declined`() {
        payerRequest = Samples.payerRequest(status = "AUTHORISED")
        assertEquals(FacePalResult.Declined("REQUEST_NOT_PENDING"), approve())
        payerRequest = Samples.payerRequest(expires = Samples.NOW)
        assertEquals(FacePalResult.Declined("REQUEST_EXPIRED"), approve(ApprovalStart.RequestId(Samples.REQUEST_ID)))
    }

    @Test
    fun `three failed face checks fall back to the bank, and nothing is signed`() {
        reader.script = MockFaceReader.Script.NO_MATCH
        assertEquals(FacePalResult.Fallback("FACE_CHECK_FAILED", Samples.REQUEST_ID), approve())
        assertEquals(listOf(FailureReason.NO_MATCH, FailureReason.NO_MATCH), ui.retries)
        assertTrue(approvals().isEmpty())
    }

    @Test
    fun `a pass below the bank's thresholds counts as a failure`() {
        // The mock's rppg is 0.91; the bank asks for more.
        settingsJws = FacePalKeys.sign(SdkSettings.TYPE, Samples.settingsClaims().replace("\"min_rppg\":\"0.60\"", "\"min_rppg\":\"0.95\""))
        ui.keepTrying = false
        assertEquals(FacePalResult.Cancelled, approve())
        assertEquals(listOf(FailureReason.NO_MATCH), ui.retries)
        assertTrue(approvals().isEmpty())
    }

    @Test
    fun `no camera, a virtual camera or a cancel never approve`() {
        reader.script = MockFaceReader.Script.VIRTUAL_CAMERA
        assertEquals(FacePalResult.Fallback("FACE_CHECK_UNAVAILABLE", Samples.REQUEST_ID), approve())
        reader.script = MockFaceReader.Script.CANCEL
        assertEquals(FacePalResult.Cancelled, approve())
        reader.script = MockFaceReader.Script.PASS
        ui.account = null
        assertEquals(FacePalResult.Cancelled, approve())
        ui.account = AccountLink("account_token", "acct_other", null, false)
        assertEquals(FacePalResult.Declined("ACCOUNT_UNKNOWN"), approve())
        assertTrue(approvals().isEmpty())
    }

    @Test
    fun `the kill switch, a missing enrolment, or a revoked device fall back or decline`() {
        settingsJws = Samples.settings(Samples.settingsClaims(enabled = false))
        assertEquals(FacePalResult.Fallback("SWITCHED_OFF", null), approve())
        settingsJws = Samples.settings(Samples.settingsClaims(enabled = false, fallback = "none", iat = Samples.NOW.epochSecond + 1))
        assertEquals(FacePalResult.Declined("FACEPAL_UNAVAILABLE"), approve())
        settingsJws = Samples.settings(Samples.settingsClaims(iat = Samples.NOW.epochSecond + 2))
        assertEquals(
            FacePalResult.Fallback("NOT_ENROLLED", Samples.REQUEST_ID),
            approver(key = null).approve(ApprovalStart.RequestId(Samples.REQUEST_ID), ui, host),
        )
        approvalAnswer = { MockResponse().setResponseCode(403).setBody("""{"code":"DEVICE_REVOKED"}""") }
        assertEquals(FacePalResult.Declined("DEVICE_REVOKED"), approve())
    }

    @Test
    fun `a lost answer is retried with the same idempotency key, then reported as pending`() {
        var calls = 0
        approvalAnswer = {
            calls++
            if (calls <
                3
            ) {
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            } else {
                MockResponse().setResponseCode(202).setBody("""{"id":"pay_1","status":"AUTHORISED"}""")
            }
        }
        assertInstanceOf(FacePalResult.Approved::class.java, approve())
        assertEquals(setOf("idem-approval-1"), approvals().map { it.getHeader("Idempotency-Key") }.toSet())
        assertEquals(3, approvals().size)
        // The same signed approval each time: a retry cannot become a second payment.
        assertEquals(1, approvals().map { it.body.clone().readUtf8() }.toSet().size)
        requests.clear()
        approvalAnswer = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(FacePalResult.Pending(Samples.REQUEST_ID), approve())
    }

    @Test
    fun `a server whose key is not pinned is refused`() {
        val other = HeldCertificate.Builder().build()
        val core = core(pins = listOf(pin(other), pin(HeldCertificate.Builder().build())))
        assertThrows<IOException> { core.api.jwks() }
        assertTrue(requests.isEmpty())
        // And the SDK does not approve over it.
        assertEquals(
            FacePalResult.Fallback("NO_SETTINGS", null),
            Approver(enrolled(core), reader, key, {
                "i"
            }, { clock }).approve(ApprovalStart.Link(Samples.link()), ui, host),
        )
    }

    @Test
    fun `a replayed older settings copy cannot switch FacePal back on`() {
        val core = enrolled()
        settingsJws = Samples.settings(Samples.settingsClaims(enabled = false, iat = Samples.NOW.epochSecond + 5))
        clock = Samples.NOW.plusSeconds(10)
        assertEquals(false, core.refreshSettings()!!.enabled)
        settingsJws = Samples.settings(Samples.settingsClaims(enabled = true, iat = Samples.NOW.epochSecond))
        assertEquals(false, core.refreshSettings()!!.enabled)
        assertInstanceOf(Availability.Unavailable::class.java, core.availability())
    }

    @Test
    fun `switching off forgets the device and accounts`() {
        val core = enrolled()
        core.forget()
        assertNull(core.deviceId)
        assertTrue(core.accounts.isEmpty())
        assertEquals(
            FacePalResult.Fallback("NOT_ENROLLED", Samples.REQUEST_ID),
            approver(core).approve(ApprovalStart.RequestId(Samples.REQUEST_ID), ui, host),
        )
    }
}
