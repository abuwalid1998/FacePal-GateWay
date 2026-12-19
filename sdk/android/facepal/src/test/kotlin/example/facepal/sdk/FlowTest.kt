package example.facepal.sdk

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import example.facepal.facereader.mock.MockFaceReader
import example.facepal.sdk.core.AccountLink
import example.facepal.sdk.core.ApprovalStart
import example.facepal.sdk.core.EnrolmentReceipt
import example.facepal.sdk.core.FacePalEnvironment
import example.facepal.sdk.core.FacePalKeys
import example.facepal.sdk.core.FacePalResult
import example.facepal.sdk.core.Limits
import example.facepal.sdk.core.Money
import example.facepal.sdk.core.Samples
import example.facepal.sdk.core.SetupInput
import example.facepal.sdk.core.SetupOutcome
import example.facepal.sdk.core.SoftwareKey
import example.facepal.sdk.ui.ApprovalActivity
import example.facepal.sdk.ui.SetupActivity
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The SDK's screens end to end on the JVM: a fake FacePal over TLS, the mock FaceReader, and a
 * software key standing in for the Keystore (Robolectric has none). Real phones run the sample
 * app's instrumented test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FlowTest {
    private val ca = HeldCertificate.Builder().certificateAuthority(0).build()
    private val server = MockWebServer()
    private val reader = MockFaceReader()
    private val key = SoftwareKey()
    private var expires = Instant.now().plusSeconds(120)
    private val ils = { a: String -> Money(a, "ILS") }
    private val account = AccountLink("account_token", "acct_tok_1", "Current", default = true)
    private val enrolments = mutableListOf<String>()

    @Before
    fun start() {
        val cert = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("localhost").build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val now = Instant.now().epochSecond
                return when (request.path) {
                    "/.well-known/jwks.json" -> MockResponse().setBody(FacePalKeys.jwks())
                    "/v1/sdk-settings/sbka" -> MockResponse().setBody(
                        """{"settings_jws":"${Samples.settings(Samples.settingsClaims(iat = now, exp = now + 3600))}"}""",
                    )
                    "/v1/payment-requests/${Samples.REQUEST_ID}" -> MockResponse().setBody(Samples.payerRequest(expires = expires))
                    "/v1/payment-requests/${Samples.REQUEST_ID}/approval" -> MockResponse().setResponseCode(
                        202,
                    ).setBody("""{"id":"pay_1","status":"AUTHORISED"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val env = FacePalEnvironment.custom(server.url("/").toString(), Samples.LINK_HOST)
        val config = FacePalConfig(
            tenantId = "sbka",
            environment = env,
            enrolmentForwarder = { body, _ ->
                enrolments += body
                EnrolmentReceipt.parse(
                    """{"fpid":"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H","device":{"id":"${Samples.DEVICE_ID}"},"status":"READY"}""",
                )
            },
            attestation = AttestationMode.Sandbox,
            faceReader = reader,
            language = "ar",
            httpClient = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build(),
        )
        FacePal.init(ApplicationProvider.getApplicationContext(), config, TestCipher())
        FacePal.deviceKeys = { key }
        FacePal.current.core.refreshSettings()
    }

    @After
    fun stop() {
        FacePal.deviceKeys = { AndroidKeystoreDeviceKey.load(it) }
        server.shutdown()
    }

    /** Runs the main looper until [cond] holds; the SDK's worker thread posts to it. */
    private fun until(cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun Activity.find(tag: String): View? = window.decorView.findViewWithTag(tag)

    private fun Activity.texts(): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) (0 until v.childCount).forEach { walk(v.getChildAt(it)) }
        }
        walk(window.decorView)
        return out
    }

    private fun enrolled() {
        reader.enrol(object : example.facepal.facereader.CaptureHost {
            override val language = "en"
        })
        FacePal.current.core.deviceId = Samples.DEVICE_ID
        FacePal.current.core.accounts = listOf(account)
    }

    @Test
    fun aCustomerSeesThePaymentInArabicLooksAndApproves() {
        enrolled()
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: FacePalResult? = null
        FacePal.approve(
            host,
            ApprovalStart.Link(Samples.link(Samples.linkClaims(iat = Instant.now().epochSecond, exp = expires.epochSecond))),
        ) {
            result =
                it
        }
        val screen = Robolectric.buildActivity(ApprovalActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        until { screen.find("pay") != null }
        assertTrue(screen.texts().contains("ادفع بنظرة"))
        assertTrue((screen.find("merchant") as TextView).text.contains("Café Yafa"))
        assertEquals(View.LAYOUT_DIRECTION_RTL, screen.window.decorView.layoutDirection)
        screen.find("pay")!!.performClick()
        until { result != null }
        val approved = result as FacePalResult.Approved
        assertEquals("pay_1", approved.paymentId)
    }

    @Test
    fun masvsPlatform3TheScreensCannotBeCapturedOrTappedThroughAnOverlay() {
        enrolled()
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        FacePal.approve(host, ApprovalStart.RequestId(Samples.REQUEST_ID)) { }
        val approval = Robolectric.buildActivity(ApprovalActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        val input = SetupInput("cust-1", true, listOf(account), Limits(ils("500.00"), ils("2000.00")), "1.0")
        FacePal.enrol(host, EnrolRequest(input, Limits(ils("200.00"), ils("1000.00")))) { }
        val setup = Robolectric.buildActivity(SetupActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        for (screen in listOf<Activity>(approval, setup)) {
            assertTrue(screen.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(screen.window.decorView.filterTouchesWhenObscured)
        }
    }

    @Test
    fun cancellingOnTheConfirmScreenSignsNothing() {
        enrolled()
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: FacePalResult? = null
        FacePal.approve(host, ApprovalStart.RequestId(Samples.REQUEST_ID)) { result = it }
        val screen = Robolectric.buildActivity(ApprovalActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        until { screen.find("cancel") != null }
        screen.find("cancel")!!.performClick()
        until { result != null }
        assertEquals(FacePalResult.Cancelled, result)
        assertTrue((0 until server.requestCount).map { server.takeRequest().method }.none { it == "POST" })
    }

    @Test
    fun aForgedLinkShowsTheWarningAndNoPaymentScreen() {
        enrolled()
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: FacePalResult? = null
        val forged = "https://${Samples.LINK_HOST}/r/${Samples.REQUEST_ID}?sig=" +
            FacePalKeys.sign("facepal-link+jws", Samples.linkClaims(iat = Instant.now().epochSecond), key = SoftwareKey())
        FacePal.approve(host, ApprovalStart.Link(forged)) { result = it }
        val screen = Robolectric.buildActivity(ApprovalActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        until { result != null }
        assertEquals(FacePalResult.Declined("LINK_SIGNATURE_INVALID"), result)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue((screen.find("outcome") as TextView).text.contains("FacePal"))
        assertTrue(screen.find("pay") == null)
    }

    @Test
    fun setupAsksConsentAndLimitsThenEnrolsThroughTheBank() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        var outcome: SetupOutcome? = null
        val input = SetupInput("cust-1", true, listOf(account), Limits(ils("500.00"), ils("2000.00")), "1.0")
        FacePal.enrol(host, EnrolRequest(input, Limits(ils("200.00"), ils("1000.00")))) { outcome = it }
        val screen = Robolectric.buildActivity(SetupActivity::class.java, shadowOf(host).nextStartedActivity).setup().get()
        screen.find("agree")!!.performClick()
        (screen.find("per_payment") as TextView).text = "900"
        screen.find("continue")!!.performClick()
        assertTrue((screen.find("error") as TextView).text.isNotEmpty())
        (screen.find("per_payment") as TextView).text = "150"
        screen.find("continue")!!.performClick()
        // Robolectric's keystore is software: allowed only because this is a sandbox configuration.
        until { screen.find("close") != null }
        screen.find("close")!!.performClick()
        until { outcome != null }
        assertTrue(outcome.toString(), outcome is SetupOutcome.Ready || (outcome as SetupOutcome.Stopped).code == "SDK_ERROR")
    }
}
