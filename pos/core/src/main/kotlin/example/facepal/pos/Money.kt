package example.facepal.pos

import java.math.BigDecimal
import java.util.Locale

/** Money is a decimal string plus an ISO 4217 code (CLAUDE.md). Never a float, not even on the keypad. */
data class Money(val amount: String, val currency: String) : Comparable<Money> {
    init {
        require(AMOUNT.matches(amount)) { "amount must be a decimal string with two places" }
        require(CURRENCY.matches(currency)) { "currency must be an ISO 4217 code" }
    }

    val value: BigDecimal get() = BigDecimal(amount)

    override fun compareTo(other: Money): Int {
        require(currency == other.currency) { "cannot compare $currency with ${other.currency}" }
        return value.compareTo(other.value)
    }

    /** `ILS 87.50` in English; Arabic-Indic digits and the Arabic decimal mark in Arabic. Same on screen and slip. */
    fun display(locale: Locale): String = if (locale.language == "ar") {
        "${arabicDigits(amount.replace('.', '٫'))} $currency"
    } else {
        "$currency $amount"
    }

    companion object {
        val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
        val CURRENCY = Regex("^[A-Z]{3}$")

        /** The cashier types minor units: `8750` is 87.50. Null for nothing, zero or too much. */
        fun fromKeypad(digits: String, currency: String): Money? {
            if (digits.isEmpty() || digits.length > 14 || !digits.all { it in '0'..'9' }) return null
            val minor = digits.trimStart('0')
            if (minor.isEmpty()) return null
            val padded = minor.padStart(3, '0')
            val text = padded.dropLast(2) + "." + padded.takeLast(2)
            return if (AMOUNT.matches(text)) Money(text, currency) else null
        }

        fun arabicDigits(s: String): String = s.map { if (it in '0'..'9') '٠' + (it - '0') else it }.joinToString("")
    }
}
