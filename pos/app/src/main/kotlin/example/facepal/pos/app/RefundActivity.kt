package example.facepal.pos.app

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import example.facepal.pos.Money
import example.facepal.pos.RefundDesk
import example.facepal.pos.RefundOutcome
import example.facepal.pos.Slip
import example.facepal.pos.Texts
import java.time.ZoneId

/** A refund from the till: the payment ID from the sale slip, the amount, and an optional reason. */
class RefundActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as PosApp
        val locale = resources.configuration.locales[0]
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        val payment = EditText(this).apply {
            hint = getString(R.string.pos_payment_hint)
            tag = "payment"
        }
        val amount = EditText(this).apply {
            hint = getString(R.string.pos_amount_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            tag = "amount"
        }
        val reason = EditText(this).apply {
            hint = getString(R.string.pos_reason_hint)
            tag = "reason"
        }
        val result = label("result", 22f, bold = true)
        val slip = slipView("slip")
        // One desk per confirmed refund: its Idempotency-Key covers every retry of that refund.
        var desk: RefundDesk? = null
        val go =
            button(Texts["refund", locale], "go") {
                val api = app.api ?: return@button
                val money = Money.fromKeypad(amount.text.toString(), BuildConfig.CURRENCY) ?: return@button amount.setError("")
                val d = desk ?: RefundDesk(api).also { desk = it }
                Thread {
                    val out = d.refund(payment.text.toString().trim(), money, reason.text.toString().trim().ifEmpty { null })
                    runOnUiThread {
                        when (out) {
                            is RefundOutcome.Sent -> {
                                result.text = Texts["${out.refund.status}_refund", locale]
                                slip.text = Slip.refund(out.refund, app.shop, d.now(), locale, ZoneId.systemDefault()).text
                                slip.visibility = View.VISIBLE
                                app.terminal.printer?.let { p ->
                                    Thread { p.print(Slip.refund(out.refund, app.shop, d.now(), locale, ZoneId.systemDefault())) }.start()
                                }
                                desk = null
                            }
                            is RefundOutcome.Refused -> result.text = getString(R.string.pos_refund_refused, out.code)
                        }
                    }
                }.start()
            }
        listOf(
            payment,
            amount,
            reason,
            go,
            result,
            slip,
            button(getString(R.string.pos_back), "back") {
                finish()
            },
        ).forEach { root.addView(it) }
        setContentView(ScrollView(this).apply { addView(root) })
    }
}
