package example.facepal.paymentrequest.keys

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class PublishedKeysTest {
    private fun key(kid: String): ECKey = ECKeyGenerator(Curve.P_256).keyID(kid).generate()

    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant() = now
    }

    @Test
    fun `a key that appears later is published after a reload, and only its public half`() {
        val link = key("link-key-1")
        val instruction = key("instruction-key-1")
        var inHsm: ECKey? = null
        var reloads = 0
        val clock = MutableClock(Instant.parse("2026-12-09T10:00:00Z"))
        val keys =
            PublishedKeys(listOf(link.toPublicJWK()), listOf("instruction-key-1"), { a ->
                inHsm?.takeIf { a == it.keyID }
            }, { reloads++ }, clock)

        assertEquals(listOf("link-key-1"), keys.all().map { it.keyID })
        val afterFirst = reloads
        inHsm = instruction
        assertEquals(listOf("link-key-1"), keys.all().map { it.keyID }, "not looked for again within the retry interval")
        assertEquals(afterFirst, reloads)

        clock.now = clock.now.plus(Duration.ofSeconds(5))
        val published = keys.all()
        assertEquals(listOf("link-key-1", "instruction-key-1"), published.map { it.keyID })
        assertFalse(published.any { it.isPrivate })

        clock.now = clock.now.plus(Duration.ofMinutes(5))
        keys.all()
        assertEquals(afterFirst + 1, reloads, "nothing missing, no more reloads")
    }

    @Test
    fun `a broken lookup leaves the link keys published`() {
        val link = key("link-key-1")
        val keys =
            PublishedKeys(listOf(link), listOf("instruction-key-1"), {
                error("HSM busy")
            }, { error("HSM busy") }, Clock.systemUTC(), Duration.ZERO)
        assertEquals(listOf("link-key-1"), keys.all().map { it.keyID })
    }
}
