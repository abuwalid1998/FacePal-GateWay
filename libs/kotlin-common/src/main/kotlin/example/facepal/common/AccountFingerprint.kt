package example.facepal.common

import java.security.MessageDigest

/**
 * How a debited account appears on a fraud watchlist (FD-07, ADR-0079): a digest of the bank's
 * own account reference, bound to the bank. The dashboard makes one from what the analyst types
 * and the payment request service one from the reference the phone signed, so the two match and
 * the risk engine never sees a reference. It hides a reference from a reader of the list; it is
 * not a secret, as whoever holds a reference can make its fingerprint.
 */
object AccountFingerprint {
    private val SHAPE = Regex("^acf_[0-9a-f]{40}$")
    private val REFERENCE = Regex("^[A-Za-z0-9_.:-]{1,64}$")

    /** An IBAN or a card number: never an account reference, so never fingerprinted. */
    private val NOT_A_REFERENCE = Regex("^([A-Za-z]{2}[0-9]{2}[A-Za-z0-9]{11,30}|[0-9]{12,19})$")

    fun of(tenantId: String, accountRef: String): String {
        val input = "facepal-account-watch-v1\u0000$tenantId\u0000$accountRef".toByteArray()
        return "acf_" + MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }.take(40)
    }

    fun isOne(value: String): Boolean = SHAPE.matches(value)

    fun isReference(value: String): Boolean = REFERENCE.matches(value) && !NOT_A_REFERENCE.matches(value)
}
