package example.facepal.samplebank

import android.app.Activity
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import example.facepal.sdk.FacePal
import example.facepal.sdk.core.FacePalEnvironment
import example.facepal.sdk.core.FacePalKeys
import example.facepal.sdk.core.Samples
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

/**
 * The sample bank app on a phone (device farm, stage P done-when): set FacePal up and pay. FacePal
 * and the bank's back end are a fake on the phone itself, so the test needs no network; the key
 * is made in the phone's Keystore and the face check is the mock.
 */
@RunWith(AndroidJUnit4::class)
class EnrolAndPayTest {
    private val ca = HeldCertificate.Builder().certificateAuthority(0).build()
    private val server = MockWebServer()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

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
                    "/local/v1/enrolments" -> MockResponse().setResponseCode(201).setBody(
                        """{"fpid":"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H","device":{"id":"${Samples.DEVICE_ID}"},"status":"READY"}""",
                    )
                    "/v1/payment-requests/${Samples.REQUEST_ID}" -> MockResponse().setBody(
                        Samples.payerRequest(expires = Instant.now().plusSeconds(120)),
                    )
                    "/v1/payment-requests/${Samples.REQUEST_ID}/approval" -> MockResponse().setResponseCode(
                        202,
                    ).setBody("""{"id":"pay_1","status":"AUTHORISED"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        val app = instrumentation.targetContext.applicationContext as SampleBankApp
        val env = FacePalEnvironment.custom(server.url("/").toString(), Samples.LINK_HOST)
        FacePal.init(
            app,
            app.config(env, BankBackend(server.url("/").toString(), http)).let { c ->
                example.facepal.sdk.FacePalConfig(
                    c.tenantId,
                    c.environment,
                    c.enrolmentForwarder,
                    c.attestation,
                    c.faceReader,
                    httpClient = http,
                )
            },
        )
        FacePal.refreshSettings()
    }

    @After
    fun stop() {
        FacePal.switchOff()
        server.shutdown()
    }

    private fun resumed(): Activity? {
        var a: Activity? = null
        instrumentation.runOnMainSync {
            a = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        }
        return a
    }

    private fun waitFor(tag: String): View {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            var v: View? = null
            instrumentation.runOnMainSync { v = resumed()?.window?.decorView?.findViewWithTag(tag) }
            v?.let { return it }
            Thread.sleep(100)
        }
        error("no view tagged $tag")
    }

    private fun click(tag: String) {
        val v = waitFor(tag)
        instrumentation.runOnMainSync { v.performClick() }
    }

    private fun statusText(): String {
        var s = ""
        instrumentation.runOnMainSync {
            s = (resumed()?.window?.decorView?.findViewWithTag<TextView>("status"))?.text?.toString().orEmpty()
        }
        return s
    }

    @Test
    fun enrolsThenPaysWithALook() {
        ActivityScenario.launch(MainActivity::class.java).use {
            click("setup")
            click("agree") // consent
            click("continue")
            click("close")
            val deadline = System.currentTimeMillis() + 10_000
            while (!statusText().startsWith("Ready") && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue(statusText(), statusText().startsWith("Ready"))

            val link = Samples.link(Samples.linkClaims(iat = Instant.now().epochSecond, exp = Instant.now().epochSecond + 120))
            instrumentation.runOnMainSync { (resumed()!!.window.decorView.findViewWithTag<TextView>("link")).text = link }
            click("pay")
            waitFor("merchant") // the SDK's confirm screen is up
            click("pay") // "Look to pay"
            click("close")
            val payDeadline = System.currentTimeMillis() + 10_000
            while (!statusText().startsWith("Approved") && System.currentTimeMillis() < payDeadline) Thread.sleep(100)
            assertTrue(statusText(), statusText().startsWith("Approved"))
        }
    }
}
