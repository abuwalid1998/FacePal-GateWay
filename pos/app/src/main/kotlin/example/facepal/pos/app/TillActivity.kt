package example.facepal.pos.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import example.facepal.pos.CustomerDisplay
import example.facepal.pos.Money
import example.facepal.pos.Order
import example.facepal.pos.Outcome
import example.facepal.pos.PayerAlias
import example.facepal.pos.QrMatrix
import example.facepal.pos.Sale
import example.facepal.pos.SaleEvent
import example.facepal.pos.SaleResult
import example.facepal.pos.Slip
import example.facepal.pos.Texts
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * The till (customer journey Part B): the cashier types the amount and presses the FacePal key;
 * the request is presented by NFC and QR, or sent to the customer's number; the result screen
 * says Approved, Declined or Use another method, never a spinner, and offers the slip.
 */
class TillActivity :
    Activity(),
    CustomerDisplay {
    private lateinit var app: PosApp
    private lateinit var locale: Locale
    private lateinit var amount: EditText
    private lateinit var order: EditText
    private lateinit var phone: EditText
    private lateinit var entry: LinearLayout
    private lateinit var qr: ImageView
    private lateinit var prompt: android.widget.TextView
    private lateinit var cancel: View
    private lateinit var resultTitle: android.widget.TextView
    private lateinit var resultHint: android.widget.TextView
    private lateinit var slip: android.widget.TextView
    private lateinit var print: View

    @Volatile private var sale: Sale? = null
    private var lastSlip: Slip? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as PosApp
        locale = resources.configuration.locales[0]
        val t = { key: String -> Texts[key, locale] }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        entry = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        amount = EditText(this).apply {
            hint = getString(R.string.pos_amount_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            tag = "amount"
        }
        order = EditText(this).apply {
            hint = getString(R.string.pos_order_hint)
            tag = "order"
        }
        phone = EditText(this).apply {
            hint = t("phone_prompt")
            inputType = InputType.TYPE_CLASS_PHONE
            tag = "phone"
        }
        entry.addView(amount)
        entry.addView(order)
        entry.addView(button(t("key"), "facepal") { start(null) })
        entry.addView(phone)
        entry.addView(
            button(getString(R.string.pos_prompt_inline, t("key"), t("phone_prompt")), "to_phone") {
                start(phone.text.toString())
            },
        )
        entry.addView(button(t("refund"), "refund") { startActivity(Intent(this, RefundActivity::class.java)) })
        root.addView(entry)

        prompt = label("prompt", 20f, bold = true)
        qr = ImageView(this).apply {
            tag = "qr"
            adjustViewBounds = true
            visibility = View.GONE
        }
        cancel = button(t("cancel"), "cancel") { sale?.cancel() }.apply { visibility = View.GONE }
        resultTitle = label("result", 28f, bold = true)
        resultHint = label("hint")
        slip = slipView("slip")
        print = button(t("slip"), "print") { printSlip() }.apply { visibility = View.GONE }
        listOf(prompt, qr, cancel, resultTitle, resultHint, print, slip).forEach { root.addView(it) }
        setContentView(ScrollView(this).apply { addView(root) })

        (app.terminal as? AndroidTerminal)?.screen = this
        app.initError?.let { resultTitle.text = getString(R.string.pos_not_configured, it) }
    }

    override fun onDestroy() {
        (app.terminal as? AndroidTerminal)?.let { if (it.screen === this) it.screen = null }
        sale?.cancel()
        super.onDestroy()
    }

    private fun start(phoneInput: String?) {
        val api = app.api ?: return
        if (sale != null) return
        val money = Money.fromKeypad(amount.text.toString(), BuildConfig.CURRENCY) ?: return amount.setError("")
        val alias =
            phoneInput?.let {
                PayerAlias.parse(it, BuildConfig.COUNTRY_CODE) ?: return phone.setError("")
            }
        val ref = order.text.toString().trim().takeIf { it.isNotEmpty() }?.take(35)
        val s = Sale(api, app.terminal, app.linkCheck)
        sale = s
        clearResult()
        entry.visibility = View.GONE
        cancel.visibility = View.VISIBLE
        Thread {
            val r =
                s.run(Order(money, ref, alias)) { e ->
                    if (e is SaleEvent.StillPending) runOnUiThread { prompt.text = Texts.title(Outcome.PENDING, locale) }
                }
            runOnUiThread { show(r) }
        }.start()
    }

    private fun show(r: SaleResult) {
        sale = null
        cancel.visibility = View.GONE
        entry.visibility = View.VISIBLE
        prompt.text = ""
        resultTitle.text = Texts.title(r.outcome, locale)
        resultTitle.setTextColor(
            when (r.outcome) {
                Outcome.APPROVED -> Color.rgb(0x1B, 0x7F, 0x3B)
                Outcome.PENDING -> Color.rgb(0xA0, 0x60, 0x00)
                else -> Color.rgb(0xB0, 0x1C, 0x1C)
            },
        )
        resultHint.text = Texts.hint(r.outcome, locale)
        val s = Slip.sale(r, app.shop, locale, ZoneId.systemDefault())
        lastSlip = s
        print.visibility = View.VISIBLE
        amount.text.clear()
        order.text.clear()
        phone.text.clear()
    }

    private fun printSlip() {
        val s = lastSlip ?: return
        val printer = app.terminal.printer
        if (printer != null) {
            Thread { printer.print(s) }.start()
        } else {
            slip.text = s.text
            slip.visibility = View.VISIBLE
        }
    }

    private fun clearResult() {
        resultTitle.text = ""
        resultHint.text = ""
        slip.visibility = View.GONE
        print.visibility = View.GONE
        lastSlip = null
    }

    override fun showRequest(amount: Money, qr: QrMatrix, expiresAt: Instant) {
        val bitmap = qr.toBitmap()
        runOnUiThread {
            prompt.text = getString(R.string.pos_prompt, Texts["tap_or_scan", locale], amount.display(locale))
            this.qr.setImageBitmap(bitmap)
            this.qr.visibility = View.VISIBLE
        }
    }

    override fun showSentToPhone(amount: Money, maskedAlias: String, expiresAt: Instant) = runOnUiThread {
        prompt.text = getString(R.string.pos_prompt, Texts["sent_to_phone", locale].format(maskedAlias), amount.display(locale))
    }

    override fun clear() = runOnUiThread {
        qr.setImageDrawable(null)
        qr.visibility = View.GONE
    }
}
