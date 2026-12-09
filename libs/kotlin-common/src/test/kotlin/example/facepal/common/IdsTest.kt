package example.facepal.common

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

class IdsTest {
    @Test
    fun `ids are prefixed ulids and share suffixes`() {
        val rq = Ids.new("rq")
        assertThat(rq).matches("rq_[0-9A-HJKMNP-TV-Z]{26}")
        assertThat(Ids.withPrefix(rq, "pay")).isEqualTo("pay_" + rq.removePrefix("rq_"))
    }

    @Test
    fun `ulids sort by time`() {
        val a = Ids.ulid(Instant.parse("2026-12-09T08:00:00Z"))
        val b = Ids.ulid(Instant.parse("2026-12-09T08:00:01Z"))
        assertThat(a < b).isTrue()
    }

    @Test
    fun `end to end ids carry the time and do not collide within a second`() {
        val at = Instant.parse("2026-12-09T08:14:01Z")
        val e2e = Ids.endToEndId(at)
        assertThat(e2e).startsWith("FPL20261209081401").hasSize(33).matches("^FPL[0-9]{14}[0-9A-HJKMNP-TV-Z]{16}$")
        assertThat((1..100_000).map { Ids.endToEndId(at) }.toSet()).hasSize(100_000)
    }

    @Test
    fun `nonces are 128 bits and unique`() {
        val n = (1..1000).map { Ids.nonce() }.toSet()
        assertThat(n).hasSize(1000)
        assertThat(n.first()).hasSize(22)
    }
}
