package example.facepal.sdk.core

import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** Money is a decimal string plus an ISO 4217 code (CLAUDE.md). Never a float, not even for display. */
data class Money(val amount: String, val currency: String) {
    init {
        require(AMOUNT.matches(amount)) { "amount must be a decimal string with two places" }
        require(CURRENCY.matches(currency)) { "currency must be an ISO 4217 code" }
    }

    val value: BigDecimal get() = BigDecimal(amount)

    /** For screens only: `87.50 ₪` style per [locale]; Arabic screens get Arabic-Indic digits. */
    fun display(locale: Locale): String {
        val f = NumberFormat.getCurrencyInstance(locale)
        f.currency = Currency.getInstance(currency)
        f.minimumFractionDigits = 2
        f.maximumFractionDigits = 2
        return f.format(value)
    }

    companion object {
        val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
        val CURRENCY = Regex("^[A-Z]{3}$")
    }
}
