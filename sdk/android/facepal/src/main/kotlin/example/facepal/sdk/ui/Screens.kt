package example.facepal.sdk.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import example.facepal.facereader.CaptureHost
import example.facepal.sdk.FacePal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val EXTRA_CALL = "example.facepal.sdk.CALL"

/**
 * A question the worker thread asks the screen and waits for. If the screen goes away, the
 * answer is [onGone], so the worker never hangs and never takes silence as consent.
 */
internal class Ask<T>(private val onGone: T) {
    private val latch = CountDownLatch(1)

    @Volatile private var value: T = onGone

    fun answer(v: T) {
        if (latch.count == 0L) return
        value = v
        latch.countDown()
    }

    fun cancel() = answer(onGone)

    fun await(): T {
        // A customer who walks away is answered for after ten minutes; the request has expired by then.
        if (!latch.await(10, TimeUnit.MINUTES)) return onGone
        return value
    }
}

/** Plain views built in code: no layout files to keep in step across languages. Start/end follow RTL. */
internal class Screen(private val activity: Activity) {
    private val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(24)
        setPadding(pad, pad, pad, pad)
        layoutDirection = View.LAYOUT_DIRECTION_LOCALE
    }

    fun title(res: Int, vararg args: Any) = text(activity.getString(res, *args), 24f, bold = true)

    fun body(res: Int, vararg args: Any) = text(activity.getString(res, *args), 16f)

    fun text(s: String, size: Float = 16f, bold: Boolean = false, tag: String? = null): TextView = TextView(activity).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setPadding(0, dp(8), 0, dp(8))
        this.tag = tag
        root.addView(this)
    }

    fun button(res: Int, tag: String, onClick: () -> Unit): Button = Button(activity).apply {
        text = activity.getString(res)
        this.tag = tag
        setOnClickListener { onClick() }
        root.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    fun decimalField(value: String, tag: String): EditText = EditText(activity).apply {
        setText(value)
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        this.tag = tag
        root.addView(this)
    }

    fun add(view: View) = root.addView(view)

    fun working() {
        ProgressBar(activity).also {
            root.addView(
                it,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity =
                        Gravity.CENTER
                },
            )
        }
    }

    fun show() = activity.setContentView(ScrollView(activity).apply { addView(root) })

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
}

/** The screen the face check may draw on. */
internal class ActivityCaptureHost(val activity: Activity) : CaptureHost {
    override val language: String = activity.resources.configuration.locales[0].language.takeIf { it == "ar" } ?: "en"
}

/** Base for the SDK's screens: the bank's language and layout direction. */
internal abstract class FacePalActivity : Activity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(FacePal.localised(newBase))

    /**
     * MASVS-PLATFORM-3 (finding W4-14): the payment and setup screens cannot be captured or
     * recorded, and ignore touches while another app's window covers them, so an overlay
     * cannot hide what the customer is approving.
     */
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.filterTouchesWhenObscured = true
    }

    /** A message key (core Messages) to a string resource; unknown keys fall back to the generic message. */
    protected fun message(key: String): String = getString(STRING_IDS[key] ?: example.facepal.sdk.R.string.facepal_error_generic)
}
