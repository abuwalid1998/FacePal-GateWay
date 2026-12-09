package example.facepal.common

import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.constraints.LongRange
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class MoneyTest {
    @Test
    fun `parses the wire form`() {
        val m = Money.of("87.50", "ILS")
        assertThat(m.amountString).isEqualTo("87.50")
        assertThat(m.currency).isEqualTo("ILS")
    }

    @Test
    fun `rejects floats, missing decimals, negatives and bad currencies`() {
        listOf("87.5", "87", "-1.00", "1e3", "087.50", "1.000", " 1.00", "NaN").forEach {
            assertThatThrownBy { Money.of(it, "ILS") }.isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { Money.of("1.00", "ils") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `refuses to mix currencies`() {
        assertThatThrownBy { Money.of("1.00", "ILS") + Money.of("1.00", "USD") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Property
    fun `round-trips any amount in minor units`(@ForAll @LongRange(min = 0, max = 99_999_999_999L) minor: Long) {
        val s = "${minor / 100}.${(minor % 100).toString().padStart(2, '0')}"
        assertThat(Money.of(s, "ILS").amountString).isEqualTo(s)
    }
}
