package example.facepal.common

import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Prefixed ULID identifiers (ADR-0005). */
object Ids {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()

    /** A 26-character Crockford base32 ULID: 48-bit time, 80-bit randomness. */
    fun ulid(now: Instant = Instant.now()): String {
        val sb = StringBuilder(26)
        var time = now.toEpochMilli()
        val timeChars = CharArray(10)
        for (i in 9 downTo 0) {
            timeChars[i] = ALPHABET[(time and 31).toInt()]
            time = time shr 5
        }
        sb.append(timeChars)
        val bytes = ByteArray(10).also { random.nextBytes(it) }
        var bits = 0
        var buffer = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        return sb.toString()
    }

    fun new(prefix: String, now: Instant = Instant.now()): String = "${prefix}_${ulid(now)}"

    /** Swaps the prefix of an ID that shares its ULID, e.g. rq_X to pay_X. */
    fun withPrefix(id: String, prefix: String): String = prefix + "_" + id.substringAfter('_')

    private val E2E_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)

    /**
     * iBURAQ end-to-end ID: FPL + UTC timestamp + 16 random base32 characters (80 bits), 33 of
     * the 35 characters ISO 20022 allows. ADR-0016: two characters collided within a second.
     */
    fun endToEndId(now: Instant = Instant.now()): String =
        "FPL" + E2E_TIME.format(now) + (1..16).map { ALPHABET[random.nextInt(32)] }.joinToString("")

    /** 128-bit random value, base64url without padding. */
    fun nonce(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return java.util.Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)
    }
}
