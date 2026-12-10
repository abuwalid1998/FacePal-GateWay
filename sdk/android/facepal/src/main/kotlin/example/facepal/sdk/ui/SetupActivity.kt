package example.facepal.sdk.ui

import android.os.Bundle
import example.facepal.sdk.AttestationMode
import example.facepal.sdk.DeviceSignals
import example.facepal.sdk.EnrolRequest
import example.facepal.sdk.FacePal
import example.facepal.sdk.HardwareKeyMaker
import example.facepal.sdk.PlayIntegrityAttestor
import example.facepal.sdk.R
import example.facepal.sdk.SandboxAttestor
import example.facepal.sdk.core.Availability
import example.facepal.sdk.core.Consent
import example.facepal.sdk.core.DevicePolicy
import example.facepal.sdk.core.Limits
import example.facepal.sdk.core.Messages
import example.facepal.sdk.core.Money
import example.facepal.sdk.core.Setup
import example.facepal.sdk.core.SetupOutcome
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The setup screens (customer journey Part A): consent in the customer's language, limits within
 * the bank's caps, then the face scan, the hardware key and the enrolment through the bank.
 */
internal class SetupActivity : FacePalActivity() {
    private var call = 0
    private lateinit var request: EnrolRequest
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        call = intent.getIntExtra(EXTRA_CALL, 0)
        request = requests.remove(call) ?: run {
            finish()
            return
        }
        consent()
    }

    private fun consent() = Screen(this).apply {
        title(R.string.facepal_setup_title)
        body(R.string.facepal_setup_consent)
        button(R.string.facepal_setup_agree, "agree") { limits(Consent(Instant.now(), FacePal.CONSENT_WORDING_VERSION)) }
        button(R.string.facepal_cancel, "cancel") { finishWith(SetupOutcome.Cancelled) }
    }.show()

    private fun limits(consent: Consent) {
        val s = Screen(this)
        val currency = request.suggestedLimits.perPayment.currency
        s.title(R.string.facepal_setup_limits_title)
        s.text("${getString(R.string.facepal_setup_per_payment)} ($currency)")
        val perPayment = s.decimalField(request.suggestedLimits.perPayment.amount, "per_payment")
        s.text("${getString(R.string.facepal_setup_per_day)} ($currency)")
        val perDay = s.decimalField(request.suggestedLimits.perDay.amount, "per_day")
        val error = s.text("", tag = "error")
        s.button(R.string.facepal_setup_continue, "continue") {
            val limits = parse(perPayment.text.toString(), perDay.text.toString(), currency)
            if (limits == null || !limits.within(request.input.bankCaps)) {
                error.text = getString(R.string.facepal_setup_limits)
            } else {
                run(consent, limits)
            }
        }
        s.show()
    }

    private fun run(consent: Consent, limits: Limits) {
        Screen(this).apply { working() }.show()
        val state = FacePal.current
        val config = state.config
        val host = ActivityCaptureHost(this)
        FacePal.runInBackground {
            val outcome = try {
                val policy = when (val a = state.core.availability()) {
                    is Availability.Available -> a.devicePolicy
                    // Setup is allowed before the settings arrive, under the strictest policy.
                    is Availability.Unavailable -> if (a.reason ==
                        Availability.Reason.SWITCHED_OFF
                    ) {
                        null
                    } else {
                        DevicePolicy.STRICT.atLeast(state.core.env.floors.devicePolicy)
                    }
                }
                if (policy == null) {
                    SetupOutcome.Stopped("FACEPAL_UNAVAILABLE")
                } else {
                    val sandbox = config.attestation == AttestationMode.Sandbox
                    val attestor = when (val m = config.attestation) {
                        is AttestationMode.PlayIntegrity -> PlayIntegrityAttestor(this, m.cloudProjectNumber)
                        AttestationMode.Sandbox -> SandboxAttestor
                    }
                    val effective = if (sandbox) policy.copy(requireAttestation = false) else policy
                    Setup(
                        config.faceReader,
                        HardwareKeyMaker(state.keyAlias, attestor, allowSoftware = sandbox),
                        config.enrolmentForwarder,
                        effective,
                        state.core.sdkVersion,
                    ) {
                        UUID.randomUUID().toString()
                    }.run(request.input, consent, limits, DeviceSignals.check(this, !sandbox), host)
                }
            } catch (e: Exception) {
                SetupOutcome.Stopped("SDK_ERROR")
            }
            if (outcome is SetupOutcome.Ready) {
                state.core.deviceId = outcome.receipt.deviceId
                state.core.fpid = outcome.receipt.fpid
                state.core.accounts = request.input.accounts
            }
            runOnUiThread { result(outcome) }
        }
    }

    private fun result(outcome: SetupOutcome) {
        if (outcome == SetupOutcome.Cancelled) return finishWith(outcome)
        val s = Screen(this)
        when (outcome) {
            is SetupOutcome.Ready -> s.text(getString(R.string.facepal_setup_ready), 20f, bold = true, tag = "outcome")
            is SetupOutcome.Stopped -> s.text(message(Messages.forCode(outcome.code)), tag = "outcome")
            SetupOutcome.Cancelled -> Unit
        }
        s.button(R.string.facepal_setup_continue, "close") { finishWith(outcome) }
        s.show()
    }

    private fun finishWith(outcome: SetupOutcome) {
        if (!finished) {
            finished = true
            FacePal.deliver(call, outcome)
        }
        finish()
    }

    override fun onDestroy() {
        if (!finished && isFinishing && call != 0) FacePal.deliver(call, SetupOutcome.Cancelled)
        super.onDestroy()
    }

    companion object {
        internal val requests = ConcurrentHashMap<Int, EnrolRequest>()

        /** "200" and "200.5" become "200.00" and "200.50"; more than two places or anything else is refused. */
        internal fun parse(perPayment: String, perDay: String, currency: String): Limits? = try {
            fun money(s: String) = Money(BigDecimal(s.trim()).setScale(2).toPlainString(), currency)
            Limits(money(perPayment), money(perDay))
        } catch (e: Exception) {
            null
        }
    }
}
