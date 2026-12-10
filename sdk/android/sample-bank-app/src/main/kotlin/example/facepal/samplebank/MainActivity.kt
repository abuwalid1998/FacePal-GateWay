package example.facepal.samplebank

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import example.facepal.sdk.EnrolRequest
import example.facepal.sdk.FacePal
import example.facepal.sdk.core.AccountLink
import example.facepal.sdk.core.ApprovalStart
import example.facepal.sdk.core.Limits
import example.facepal.sdk.core.Money
import example.facepal.sdk.core.SetupInput

/** The sample bank's home screen: set up FacePal, pay from a link, switch FacePal off. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var link: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as SampleBankApp
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { tag = "status" }
        root.addView(status)
        root.addView(button(R.string.sample_setup, "setup") { setUp() })
        link = EditText(this).apply {
            hint = getString(R.string.sample_link_hint)
            tag = "link"
        }
        root.addView(link)
        root.addView(button(R.string.sample_pay, "pay") { pay() })
        root.addView(button(R.string.sample_switch_off, "off") { switchOff() })
        setContentView(root)
        app.initError?.let { status.text = getString(R.string.sample_not_configured, it) }
    }

    override fun onResume() {
        super.onResume()
        val app = application as SampleBankApp
        if (app.initError == null) {
            Thread {
                val text = getString(if (FacePal.isEnrolled()) R.string.sample_enrolled else R.string.sample_not_enrolled)
                runOnUiThread { status.text = app.lastLinkResult?.let { "$text\n$it" } ?: text }
            }.start()
        }
    }

    private fun button(res: Int, tag: String, onClick: () -> Unit) = Button(this).apply {
        text = getString(res)
        this.tag = tag
        setOnClickListener { onClick() }
    }

    private fun setUp() {
        // The bank knows the customer: these come from its own session and core banking.
        val ils = { a: String -> Money(a, "ILS") }
        val input = SetupInput(
            customerRef = "sample-customer-1",
            idplusVerified = true,
            accounts = listOf(
                AccountLink("account_token", "acct_tok_sample_current", "Current account", default = true),
                AccountLink("account_token", "acct_tok_sample_savings", "Savings", default = false),
            ),
            bankCaps = Limits(ils("1000.00"), ils("5000.00")),
            appVersion = BuildConfig.VERSION_NAME,
        )
        FacePal.enrol(this, EnrolRequest(input, Limits(ils("200.00"), ils("1000.00")))) { status.text = it.toString() }
    }

    private fun pay() {
        val url = link.text.toString().trim()
        if (url.isEmpty()) return
        FacePal.approve(this, ApprovalStart.Link(url)) { status.text = it.toString() }
    }

    private fun switchOff() {
        Thread {
            FacePal.switchOff()
            runOnUiThread { status.text = getString(R.string.sample_not_enrolled) }
        }.start()
        status.visibility = View.VISIBLE
    }
}
