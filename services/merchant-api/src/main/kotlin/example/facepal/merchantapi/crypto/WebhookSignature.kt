package example.facepal.merchantapi.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * `FacePal-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + raw body)>`
 * (merchant-v1, design 4.11). The timestamp is inside the MAC, so an old delivery cannot be
 * replayed with a new time; receivers refuse signatures older than [TOLERANCE].
 * Red zone (services/merchant-api/crypto): security lead.
 */
object WebhookSignature {
    const val HEADER = "FacePal-Signature"
    val TOLERANCE: Duration = Duration.ofMinutes(5)
    private val FORMAT = Regex("^t=([0-9]{1,12}),v1=([0-9a-f]{64})$")

    /** A new webhook secret: 256 random bits, shown to the merchant once. */
    fun newSecret(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        return "whsec_" + hex(bytes)
    }

    fun sign(secret: String, at: Instant, body: ByteArray): String {
        val t = at.epochSecond
        return "t=$t,v1=${hex(mac(secret, t, body))}"
    }

    /**
     * True if [header] is a v1 signature of [body] under [secret], made no more than [TOLERANCE]
     * before [now] (and no more than [TOLERANCE] after it, for clock skew). Constant-time compare.
     */
    fun verify(secret: String, header: String?, body: ByteArray, now: Instant): Boolean {
        val m = FORMAT.matchEntire(header ?: return false) ?: return false
        val t = m.groupValues[1].toLong()
        if (Duration.ofSeconds(Math.abs(now.epochSecond - t)) > TOLERANCE) return false
        return MessageDigest.isEqual(mac(secret, t, body), unhex(m.groupValues[2]))
    }

    private fun mac(secret: String, t: Long, body: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update("$t.".toByteArray(Charsets.UTF_8))
        return mac.doFinal(body)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
