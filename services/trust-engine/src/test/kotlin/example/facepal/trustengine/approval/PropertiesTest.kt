package example.facepal.trustengine.approval

import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import net.jqwik.api.constraints.Size
import net.jqwik.api.constraints.StringLength
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals

/** J.6: properties that must hold for every input, not only the examples in the other tests. */
class PropertiesTest {
    private val world = World()
    private val evidence = world.encode(world.evidenceRecord())
    private val valid = world.sign(world.challenge(evidence))

    @Property(tries = 2000)
    fun `the challenge parser accepts or refuses, never anything else`(@ForAll @Size(max = 5000) bytes: ByteArray) {
        try {
            Challenge.parse(bytes)
        } catch (e: FormatException) {
            // refused: fine
        }
    }

    @Property(tries = 2000)
    fun `the evidence parser accepts or refuses, never anything else`(@ForAll @StringLength(max = 3000) text: String) {
        try {
            LivenessEvidence.parse(text.toByteArray())
        } catch (e: FormatException) {
            // refused: fine
        }
    }

    @Property(tries = 3000)
    fun `any one-character change to a valid approval is refused`(
        @ForAll("positions") position: Int,
        @ForAll("base64url") replacement: Char,
    ) {
        val i = position % valid.length
        if (valid[i] == replacement) return
        val mutated = valid.substring(0, i) + replacement + valid.substring(i + 1)
        val verdict = world.verifier.verify("sbka", world.request, mutated, evidence)
        assertInstanceOf(Verdict.Refused::class.java, verdict, "position $i")
    }

    @Property(tries = 300)
    fun `a signed amount other than the stored one is always refused`(@ForAll("amounts") amount: String) {
        if (amount == world.request.amount) return
        val w = World()
        val (verdict, _) = w.approve { it["amount"] = amount }
        assertEquals(Verdict.Refused("FIELD_MISMATCH:amount"), verdict)
    }

    @Property(tries = 1000)
    fun `arbitrary text as an approval never verifies and never crashes`(@ForAll @StringLength(max = 600) text: String) {
        val verdict = world.verifier.verify("sbka", world.request, text, evidence)
        assertNotEquals(Verdict.Accepted::class, verdict::class)
    }

    @Provide
    fun positions(): Arbitrary<Int> = Arbitraries.integers().between(0, 100_000)

    @Provide
    fun base64url(): Arbitrary<Char> =
        Arbitraries.of(*"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.=+/ ".toCharArray().toTypedArray())

    @Provide
    fun amounts(): Arbitrary<String> = Arbitraries
        .longs()
        .between(0, 999_999_999_999L)
        .map { minor -> "${minor / 100}.${(minor % 100).toString().padStart(2, '0')}" }
}
