package example.facepal.trustengine.approval

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** ADR-0062: the SDK names the rollout change of the signed settings it applied. */
class SettingsVersionTest {
    private val world = World()

    private fun parse(change: (MutableMap<String, Any?>) -> Unit): LivenessEvidence {
        val record = world.evidenceRecord().also(change)
        return LivenessEvidence.parse(ObjectMapper().writeValueAsBytes(record))
    }

    @Test
    fun `IN-09 the evidence names the rollout version the phone holds, and an older SDK sends none`() {
        assertEquals(7, parse { it["settings_version"] = 7 }.settingsVersion)
        assertEquals(0, parse { it["settings_version"] = 0 }.settingsVersion)
        assertNull(parse {}.settingsVersion)
    }

    @Test
    fun `IN-09 a settings version that is not a whole number from 0 is refused`() {
        for (bad in listOf<Any>(-1, "7", 1.5, 3_000_000_000L, true)) {
            assertThrows<FormatException>("$bad") { parse { it["settings_version"] = bad } }
        }
    }
}
