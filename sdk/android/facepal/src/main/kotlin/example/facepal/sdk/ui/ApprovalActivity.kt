package example.facepal.sdk.ui

import android.os.Bundle
import android.widget.RadioButton
import android.widget.RadioGroup
import example.facepal.facereader.FailureReason
import example.facepal.sdk.FacePal
import example.facepal.sdk.R
import example.facepal.sdk.core.AccountLink
import example.facepal.sdk.core.ApprovalStart
import example.facepal.sdk.core.ApprovalUi
import example.facepal.sdk.core.FacePalResult
import example.facepal.sdk.core.PaymentSummary
import java.util.concurrent.ConcurrentHashMap

/**
 * The payment screens (customer journey Part B): what is being paid, from which account, then the
 * face check, then the outcome. The approval runs on a worker thread; this screen only answers
 * its questions. Back or leaving the screen answers "cancel", never "yes".
 */
internal class ApprovalActivity :
    FacePalActivity(),
    ApprovalUi {
    private var call = 0

    @Volatile private var ask: Ask<*>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        call = intent.getIntExtra(EXTRA_CALL, 0)
        val start = starts.remove(call)
        if (start == null) {
            // Recreated after the process died: the worker is gone, and so is the callback.
            finish()
            return
        }
        Screen(this).apply { working() }.show()
        val host = ActivityCaptureHost(this)
        FacePal.runInBackground {
            val result = try {
                FacePal.approver().approve(start, this, host)
            } catch (e: Exception) {
                // Never an approval by accident: anything unexpected is a decline the app can explain.
                FacePalResult.Declined("SDK_ERROR")
            }
            runOnUiThread { done(result) }
        }
    }

    override fun confirm(summary: PaymentSummary, accounts: List<AccountLink>): AccountLink? {
        val a = Ask<AccountLink?>(null)
        ask = a
        runOnUiThread {
            val s = Screen(this)
            s.title(R.string.facepal_confirm_title)
            s.text(getString(R.string.facepal_confirm_merchant, summary.merchantName), 18f, bold = true, tag = "merchant")
            summary.merchantCity?.let { s.text(it) }
            s.text(summary.money.display(resources.configuration.locales[0]), 32f, bold = true, tag = "amount")
            s.body(R.string.facepal_confirm_from_account)
            val group = RadioGroup(this)
            accounts.forEachIndexed { i, acc ->
                group.addView(
                    RadioButton(this).apply {
                        id = i + 1
                        text = acc.label ?: acc.type
                        isChecked = acc.default || (accounts.none { it.default } && i == 0)
                    },
                )
            }
            s.add(group)
            s.button(R.string.facepal_confirm_button, "pay") {
                a.answer(
                    accounts.getOrNull(group.checkedRadioButtonId - 1) ?: accounts.first(),
                )
            }
            s.button(R.string.facepal_cancel, "cancel") { a.cancel() }
            s.show()
        }
        return a.await().also { runOnUiThread { Screen(this).apply { working() }.show() } }
    }

    override fun retry(reason: FailureReason, attemptsLeft: Int): Boolean {
        val a = Ask(false)
        ask = a
        runOnUiThread {
            val s = Screen(this)
            s.body(
                when (reason) {
                    FailureReason.NO_MATCH -> R.string.facepal_retry_no_match
                    FailureReason.NOT_LIVE -> R.string.facepal_retry_not_live
                    FailureReason.POOR_LIGHT -> R.string.facepal_retry_light
                    FailureReason.FACE_NOT_CENTRED -> R.string.facepal_retry_centre
                    FailureReason.TIMED_OUT -> R.string.facepal_retry_timeout
                },
            )
            s.button(R.string.facepal_try_again, "retry") { a.answer(true) }
            s.button(R.string.facepal_cancel, "cancel") { a.cancel() }
            s.show()
        }
        return a.await().also { runOnUiThread { Screen(this).apply { working() }.show() } }
    }

    private fun done(result: FacePalResult) {
        FacePal.deliver(call, result)
        val s = Screen(this)
        when (result) {
            is FacePalResult.Approved -> s.title(R.string.facepal_approved_title)
            is FacePalResult.Pending -> s.body(R.string.facepal_pending_body)
            is FacePalResult.Declined -> s.text(message(example.facepal.sdk.core.Messages.forCode(result.code)), tag = "outcome")
            is FacePalResult.Fallback -> s.text(message(example.facepal.sdk.core.Messages.forFallback(result.reason)), tag = "outcome")
            FacePalResult.Cancelled -> {
                finish()
                return
            }
        }
        s.button(R.string.facepal_setup_continue, "close") { finish() }
        s.show()
    }

    @Deprecated("Back answers cancel")
    override fun onBackPressed() {
        ask?.cancel()
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        ask?.cancel()
        super.onDestroy()
    }

    companion object {
        internal val starts = ConcurrentHashMap<Int, ApprovalStart>()
    }
}
