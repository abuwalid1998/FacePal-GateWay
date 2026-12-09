package example.facepal.trustengine.approval

import com.code_intelligence.jazzer.api.FuzzedDataProvider
import com.code_intelligence.jazzer.junit.FuzzTest
import example.facepal.crypto.JwsFormatException
import example.facepal.crypto.StrictJws
import org.junit.jupiter.api.Assertions.assertFalse
import java.util.Base64

/**
 * J.6: coverage-guided fuzzing with Jazzer. Every build replays the saved inputs under
 * src/test/resources/.../FuzzTestInputs; `JAZZER_FUZZ=1` explores new ones (CI runs it nightly).
 * The only allowed outcomes are an answer or the parser's own refusal.
 */
class FuzzTest {
    private val world = World()
    private val evidence = world.encode(world.evidenceRecord())

    @FuzzTest(maxDuration = "60s")
    fun challengeParser(data: FuzzedDataProvider) {
        try {
            Challenge.parse(data.consumeRemainingAsBytes())
        } catch (e: FormatException) {
            // refused
        }
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Three base64url parts built from fuzz data, so the fuzzer reaches the header and JSON logic. */
    private fun structuredJws(data: FuzzedDataProvider): String {
        val header = data.consumeString(300).toByteArray()
        val payload = data.consumeString(3000).toByteArray()
        val signature = data.consumeBytes(if (data.consumeBoolean()) 64 else data.consumeInt(0, 100))
        return b64(header) + "." + b64(payload) + "." + b64(signature)
    }

    @FuzzTest(maxDuration = "60s")
    fun jwsParser(data: FuzzedDataProvider) {
        val text = if (data.consumeBoolean()) structuredJws(data) else data.consumeRemainingAsAsciiString()
        try {
            StrictJws.parse(text, ApprovalVerifier.TYPE)
        } catch (e: JwsFormatException) {
            // refused
        }
    }

    @FuzzTest(maxDuration = "60s")
    fun verifier(data: FuzzedDataProvider) {
        val jws = structuredJws(data)
        val ev = if (data.consumeBoolean()) world.encode(world.evidenceRecord()) else b64(data.consumeRemainingAsBytes())
        val verdict = world.verifier.verify("sbka", world.request, jws, ev)
        assertFalse(verdict is Verdict.Accepted, "fuzz input was accepted")
    }
}
