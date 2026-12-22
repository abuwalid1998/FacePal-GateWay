package example.facepal.transactionengine.integrations

import example.facepal.common.Secrets
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime

/**
 * What a bank may set for each connection (BRD "Integration settings and status", IN-04, ADR-0077).
 * [applied] settings change what FacePal does from the next check; the others are the bank's
 * record of where a key or file is, who owns it and when it expires, and the page says so.
 */
data class Field(
    val name: String,
    val type: String,
    val required: Boolean = false,
    val applied: Boolean = false,
    val default: String? = null,
    val min: Int? = null,
    val max: Int? = null,
    val options: List<String>? = null,
) {
    fun view(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "type" to type,
        "required" to required,
        "applied" to applied,
        "default" to default,
        "min" to min,
        "max" to max,
        "options" to options,
    ).filterValues { it != null }

    /** Null when [value] is good, else why it is not. */
    fun problem(value: String): String? = when {
        value.isBlank() || value.length > 200 -> "must be 1 to 200 characters"
        Secrets.looksLikeOne(value) -> "looks like a secret; give the reference to it instead"
        else ->
            when (type) {
                "text" -> "must be a name of letters, digits, spaces and . _ / -".takeUnless { TEXT.matches(value) }
                "reference" -> "must be a reference such as vault:kv/bank/connector or hsm:slot-1/key".takeUnless {
                    REFERENCE.matches(value)
                }
                "bic" -> "must be a BIC of 8 or 11 characters".takeUnless { BIC.matches(value) }
                "date" -> "must be a date, YYYY-MM-DD".takeIf { runCatching { LocalDate.parse(value) }.isFailure }
                "time" -> "must be a time, HH:MM".takeUnless { TIME.matches(value) && runCatching { LocalTime.parse(value) }.isSuccess }
                "amount" -> "must be a positive amount with two decimals".takeUnless {
                    AMOUNT.matches(value) &&
                        BigDecimal(value).signum() > 0
                }
                "choice" -> "must be one of ${options.orEmpty().joinToString()}".takeUnless { value in options.orEmpty() }
                "networks" -> "must be up to 20 IP ranges, as in 192.0.2.0/24".takeUnless { networks(value) }
                "number" -> "must be a whole number from $min to $max".takeUnless { NUMBER.matches(value) && value.toInt() in min!!..max!! }
                else -> "unknown type"
            }
    }

    private companion object {
        val TEXT = Regex("""^[\p{L}0-9][\p{L}\p{M}0-9 ._/-]{0,79}$""")
        val REFERENCE = Regex("""^(vault|hsm|bank):[A-Za-z0-9][A-Za-z0-9._/-]{0,150}$""")
        val BIC = Regex("^[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?$")
        val TIME = Regex("^[0-9]{2}:[0-9]{2}$")
        val AMOUNT = Regex("""^[0-9]{1,12}\.[0-9]{2}$""")
        val NUMBER = Regex("^[0-9]{1,6}$")

        fun networks(value: String): Boolean {
            val all = value.split(",").map { it.trim() }
            return all.size <= 20 &&
                all.all { n ->
                    val m = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})/(\d{1,2})$""").find(n)
                    m != null && m.groupValues.subList(1, 5).all { it.toInt() <= 255 } && m.groupValues[5].toInt() in 8..32
                }
        }
    }
}

object IntegrationFields {
    /** A key or certificate held elsewhere: where it is, who renews it and when it ends (IN-06, IN-07). */
    private fun held(name: String) =
        listOf(Field("${name}_reference", "reference"), Field("${name}_owner", "text"), Field("${name}_expires_on", "date"))

    val HELD = listOf("client_credentials", "certificate", "webhook_secret")

    val services: Map<String, List<Field>> =
        linkedMapOf(
            "iburaq" to
                listOf(
                    Field("participant_id", "text", required = true),
                    Field("bank_bic", "bic", required = true),
                    Field("connector_reference", "reference"),
                    Field("answer_expected_seconds", "number", applied = true, default = "10", min = 5, max = 60),
                    Field("slow_after_seconds", "number", applied = true, default = "10", min = 1, max = 60),
                    Field("unknown_limit", "number", applied = true, default = "3", min = 1, max = 100),
                ),
            "reconciliation" to
                listOf(
                    Field("file_reference", "reference", required = true),
                    Field("file_expected_by", "time"),
                    Field("parser_version", "text"),
                ),
            "liquidity" to
                listOf(
                    Field("threshold_amount", "amount", required = true),
                    Field("threshold_currency", "choice", required = true, options = listOf("ILS", "USD", "JOD", "EUR")),
                    Field("contact_team", "text"),
                ),
            "idplus" to
                listOf(
                    Field("endpoint_reference", "reference", required = true),
                    Field("client_id", "text"),
                    Field("assurance_level", "choice", options = listOf("low", "substantial", "high")),
                ),
            "follow_up_unit" to listOf(Field("filing_method", "text", required = true), Field("responsible_team", "text")),
            "gateway" to
                listOf(Field("environment", "choice", required = true, options = listOf("sandbox", "pre-production", "production"))) +
                HELD.flatMap(::held) + Field("ip_allowlist", "networks"),
        )

    /** Whether FacePal can open a connection to try it now: only what runs through the bank's connector. */
    fun testable(service: String): Boolean = service == "iburaq" || service == "gateway"

    /** Field name to what is wrong with it; empty when [settings] may be stored for [service]. */
    fun problems(service: String, settings: Map<String, String>): Map<String, String> {
        val fields = services.getValue(service).associateBy { it.name }
        val found = linkedMapOf<String, String>()
        (settings.keys - fields.keys).forEach { found[it.take(40)] = "is not a setting of this service" }
        fields.values.forEach { f ->
            val v = settings[f.name]
            if (v == null) {
                if (f.required) found[f.name] = "is required"
            } else {
                f.problem(v)?.let { found[f.name] = it }
            }
        }
        // A key nobody owns, or whose end nobody wrote down, is the one that expires unnoticed (IN-07).
        HELD.map { h -> listOf("${h}_reference", "${h}_owner", "${h}_expires_on") }
            .filter { trio -> trio.any { it in settings } && trio.all { it in fields } }
            .forEach { trio -> trio.filter { it !in settings }.forEach { found[it] = "is needed with the other two" } }
        return found
    }
}
