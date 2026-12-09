package example.facepal.common

import java.math.BigDecimal

/**
 * Money as FacePal moves it: a decimal amount with exactly two fraction digits and an
 * ISO 4217 currency code. Never a float (CLAUDE.md, ADR-0005).
 */
data class Money private constructor(val amount: BigDecimal, val currency: String) : Comparable<Money> {
    /** The wire form: "120.00". */
    val amountString: String get() = amount.toPlainString()

    override fun compareTo(other: Money): Int {
        require(currency == other.currency) { "cannot compare $currency with ${other.currency}" }
        return amount.compareTo(other.amount)
    }

    operator fun plus(other: Money): Money {
        require(currency == other.currency) { "cannot add $currency to ${other.currency}" }
        return Money(amount.add(other.amount), currency)
    }

    operator fun minus(other: Money): Money {
        require(currency == other.currency) { "cannot subtract ${other.currency} from $currency" }
        return Money(amount.subtract(other.amount), currency)
    }

    override fun toString(): String = "$amountString $currency"

    companion object {
        private val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
        private val CURRENCY = Regex("^[A-Z]{3}$")

        /** Parses the wire form; throws [IllegalArgumentException] on anything else. */
        fun of(amount: String, currency: String): Money {
            require(AMOUNT.matches(amount)) { "amount must be a decimal string with two fraction digits" }
            require(CURRENCY.matches(currency)) { "currency must be an ISO 4217 code" }
            return Money(BigDecimal(amount).setScale(2), currency)
        }

        fun zero(currency: String): Money = of("0.00", currency)

        fun isValidAmount(amount: String): Boolean = AMOUNT.matches(amount)
    }
}
