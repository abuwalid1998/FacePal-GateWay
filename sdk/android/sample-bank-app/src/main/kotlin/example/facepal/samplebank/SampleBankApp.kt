package example.facepal.samplebank

import android.app.Application
import android.content.Context
import example.facepal.facereader.mock.MockFaceReader
import example.facepal.sdk.AttestationMode
import example.facepal.sdk.FacePal
import example.facepal.sdk.FacePalConfig
import example.facepal.sdk.core.FacePalEnvironment
import example.facepal.sdk.core.FacePalResult

/**
 * The bank's app starts FacePal once. A sample build talks to the sandbox (or the stack given at
 * build time), proves keys with sandbox attestation and uses the mock FaceReader.
 */
class SampleBankApp : Application() {
    /** Why FacePal could not start, shown on the main screen; null when it started. */
    var initError: String? = null
        private set

    /** Payments opened from links land here; the main screen shows the last one. */
    @Volatile var lastLinkResult: FacePalResult? = null

    lateinit var reader: MockFaceReader
        private set

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("sample.mock-reader", Context.MODE_PRIVATE)
        reader = MockFaceReader(
            templateStore = object : MockFaceReader.TemplateFlag {
                override var present: Boolean
                    get() = prefs.getBoolean("template", false)
                    set(v) {
                        prefs.edit().putBoolean("template", v).apply()
                    }
            },
        )
        initError = try {
            FacePal.init(this, config(environment()))
            null
        } catch (e: IllegalStateException) {
            // The published sandbox refuses to start until this build has certificate pins.
            e.message
        }
    }

    fun config(env: FacePalEnvironment, backend: BankBackend = BankBackend(BuildConfig.BANK_BACKEND)) = FacePalConfig(
        tenantId = BuildConfig.FACEPAL_TENANT,
        environment = env,
        enrolmentForwarder = backend,
        attestation = AttestationMode.Sandbox,
        faceReader = reader,
        onLinkResult = { lastLinkResult = it },
    )

    private fun environment(): FacePalEnvironment = if (BuildConfig.FACEPAL_API.isEmpty()) {
        FacePalEnvironment.sandbox()
    } else {
        FacePalEnvironment.custom(BuildConfig.FACEPAL_API, BuildConfig.FACEPAL_LINK_HOST)
    }
}
