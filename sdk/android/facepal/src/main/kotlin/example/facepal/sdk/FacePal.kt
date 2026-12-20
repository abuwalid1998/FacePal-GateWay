package example.facepal.sdk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import example.facepal.facereader.FaceReader
import example.facepal.sdk.core.AccountLink
import example.facepal.sdk.core.ApprovalStart
import example.facepal.sdk.core.Approver
import example.facepal.sdk.core.Availability
import example.facepal.sdk.core.DeviceKey
import example.facepal.sdk.core.EnrolmentForwarder
import example.facepal.sdk.core.FacePalApi
import example.facepal.sdk.core.FacePalCore
import example.facepal.sdk.core.FacePalEnvironment
import example.facepal.sdk.core.FacePalResult
import example.facepal.sdk.core.Limits
import example.facepal.sdk.core.SetupInput
import example.facepal.sdk.core.SetupOutcome
import example.facepal.sdk.ui.ApprovalActivity
import example.facepal.sdk.ui.EXTRA_CALL
import example.facepal.sdk.ui.SetupActivity
import okhttp3.OkHttpClient
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** How the new device key is proven to the FPID vault (ADR-0020). */
sealed interface AttestationMode {
    /** Key attestation plus Play Integrity, decrypted by FacePal with the bank's response keys. */
    data class PlayIntegrity(val cloudProjectNumber: Long) : AttestationMode

    /** Sandbox environments and synthetic banks only; software keys are then allowed (emulators). */
    data object Sandbox : AttestationMode
}

/** What the bank's app gives FacePal.init. */
class FacePalConfig(
    val tenantId: String,
    val environment: FacePalEnvironment,
    /** The bank's own path to FacePal for enrolments (its back end and connector). */
    val enrolmentForwarder: EnrolmentForwarder,
    val attestation: AttestationMode,
    /** The on-phone face check; the mock until stage R. */
    val faceReader: FaceReader,
    /** `ar`, `en`, or null to follow the phone. */
    val language: String? = null,
    /** Where results of payments opened from a link (App Links) go. */
    val onLinkResult: (FacePalResult) -> Unit = {},
    /** For a test or local stack with its own certificate authority; published environments pin anyway. */
    val httpClient: OkHttpClient = OkHttpClient(),
) {
    init {
        require(Regex("^[a-z][a-z0-9]{1,39}$").matches(tenantId)) { "bad bank ID" }
        require(language == null || language in setOf("ar", "en")) { "FacePal speaks Arabic and English" }
        require(attestation != AttestationMode.Sandbox || environment.sandboxAttestation) {
            "sandbox attestation is for sandbox environments only"
        }
    }
}

/** What the bank's app passes to set FacePal up for a logged-in customer (customer journey Part A). */
data class EnrolRequest(val input: SetupInput, val suggestedLimits: Limits)

/**
 * FacePal for a bank's Android app (stage P). Call [init] once from `Application.onCreate`, then
 * [enrol] to set FacePal up and [approve] to pay. Results arrive on the main thread.
 */
object FacePal {
    /** The consent wording the customer reads (sdk/strings, facepal_setup_consent); recorded with the consent. */
    const val CONSENT_WORDING_VERSION = "facepal-consent-2026-12"

    @Volatile private var state: State? = null
    private val worker = Executors.newCachedThreadPool { r -> Thread(r, "facepal").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<Int, (Any) -> Unit>()
    private val ids = AtomicInteger()

    internal class State(val config: FacePalConfig, val core: FacePalCore, val keyAlias: String)

    /** The enrolled key; tests on the JVM (no Android Keystore there) replace it. */
    @Volatile internal var deviceKeys: (String) -> DeviceKey? = { AndroidKeystoreDeviceKey.load(it) }

    fun init(context: Context, config: FacePalConfig) = init(context, config, KeystoreCipher())

    internal fun init(context: Context, config: FacePalConfig, cipher: StoreCipher) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("facepal.${config.tenantId}", Context.MODE_PRIVATE)
        val core = FacePalCore(
            env = config.environment,
            tenantId = config.tenantId,
            api = FacePalApi(config.environment, config.httpClient),
            store = SecureStore(prefs, cipher),
            sdkVersion = BuildConfig.SDK_VERSION,
            deviceFacts = DeviceSignals.facts(),
            now = { Instant.now().epochSecond },
        )
        state = State(config, core, "facepal.device.${config.tenantId}")
        worker.execute { core.refreshSettings() }
    }

    internal val current: State get() = state ?: throw IllegalStateException("call FacePal.init first")

    /** True once this phone is enrolled for the bank and its key is still in the Keystore. */
    fun isEnrolled(): Boolean = current.core.deviceId != null && deviceKeys(current.keyAlias) != null

    /** Whether FacePal may run now; call off the main thread (it may read the Keystore-sealed store). */
    fun availability(): Availability = current.core.availability()

    /**
     * Names the cohort of the customer signed in to the bank's app, such as "staff" during the
     * pilot, or null when they sign out. A cohort the bank's settings list gets FacePal whatever
     * the rollout percentage (ADR-0058). Kept in memory only: set it after each sign-in.
     */
    fun setCohort(name: String?) {
        current.core.cohort = name
    }

    /** Fetches the bank's signed settings now (P.6); the SDK also does so at init. */
    fun refreshSettings(done: (Availability) -> Unit = {}) = worker.execute {
        current.core.refreshSettings()
        val a = current.core.availability()
        main.post { done(a) }
    }

    fun accounts(): List<AccountLink> = current.core.accounts

    /** Sets FacePal up: consent, limits, face scan, hardware key, enrolment through the bank. */
    fun enrol(activity: Activity, request: EnrolRequest, done: (SetupOutcome) -> Unit) {
        current
        val id = register(done)
        SetupActivity.requests[id] = request
        activity.startActivity(Intent(activity, SetupActivity::class.java).putExtra(EXTRA_CALL, id))
    }

    /** Approves a payment from a link (NFC, QR, push) or a request ID (push). */
    fun approve(activity: Activity, start: ApprovalStart, done: (FacePalResult) -> Unit) {
        current
        val id = register(done)
        ApprovalActivity.starts[id] = start
        activity.startActivity(Intent(activity, ApprovalActivity::class.java).putExtra(EXTRA_CALL, id))
    }

    /** Switch-off on this phone (customer journey D): the key and the face template are erased. The bank also revokes the device. */
    fun switchOff() {
        val s = current
        AndroidKeystoreDeviceKey.delete(s.keyAlias)
        s.config.faceReader.deleteTemplate()
        s.core.forget()
    }

    internal fun approver(): Approver {
        val s = current
        return Approver(s.core, s.config.faceReader, deviceKeys(s.keyAlias), { UUID.randomUUID().toString() }, { Instant.now() })
    }

    internal fun runInBackground(task: () -> Unit) = worker.execute(task)

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> register(done: (T) -> Unit): Int {
        val id = ids.incrementAndGet()
        pending[id] = { done(it as T) }
        return id
    }

    /** Delivers a result once, on the main thread. */
    internal fun deliver(id: Int, result: Any) {
        val callback = pending.remove(id) ?: return
        main.post { callback(result) }
    }

    /** The context the SDK's screens draw with: the bank's chosen language and its direction. */
    internal fun localised(base: Context): Context {
        val lang = state?.config?.language ?: return base
        val locale = Locale.forLanguageTag(lang)
        val c = Configuration(base.resources.configuration)
        c.setLocale(locale)
        c.setLayoutDirection(locale)
        return base.createConfigurationContext(c)
    }
}
