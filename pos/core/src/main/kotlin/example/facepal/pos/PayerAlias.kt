package example.facepal.pos

/**
 * The customer's mobile number for a request to phone (customer journey Part B). Kept only for the
 * request: never printed on a slip, never logged, and shown to the cashier masked.
 */
class PayerAlias private constructor(val e164: String) {
    /** `+970 ••• ••• 123`: enough for the customer to recognise, too little to copy. */
    val masked: String get() = e164.take(4) + " ••• ••• " + e164.takeLast(3)

    override fun equals(other: Any?) = other is PayerAlias && other.e164 == e164

    override fun hashCode() = e164.hashCode()

    override fun toString() = masked

    companion object {
        /**
         * Accepts `+970599123456`, `00970599123456` and the local `0599123456` (with the terminal's
         * [countryCode]). Spaces and dashes are ignored. Null when it is not a mobile number.
         */
        fun parse(input: String, countryCode: String = "970"): PayerAlias? {
            require(Regex("^[1-9][0-9]{0,2}$").matches(countryCode))
            val s = input.filterNot { it == ' ' || it == '-' }
            val digits =
                when {
                    s.startsWith("+") -> s.drop(1)
                    s.startsWith("00") -> s.drop(2)
                    s.startsWith("0") && s.length == 10 -> countryCode + s.drop(1)
                    else -> return null
                }
            if (!Regex("^[1-9][0-9]{7,14}$").matches(digits)) return null
            return PayerAlias("+$digits")
        }
    }
}
