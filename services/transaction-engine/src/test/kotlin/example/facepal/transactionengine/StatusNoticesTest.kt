package example.facepal.transactionengine

import example.facepal.transactionengine.integrations.StatusNotices
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * The status feed for banks (stage Y, techstack "Status for banks"): notices FacePal operations
 * commit to platform/status/notices.yaml appear as a `facepal` row on each bank's Integrations
 * page. Codes only: a notice has no free text, so nothing written there reaches a bank unchecked.
 */
class StatusNoticesTest {
    @TempDir lateinit var dir: Path

    private fun file(text: String): Path = Files.writeString(dir.resolve("notices.yaml"), text)

    private val now = Instant.parse("2027-01-15T22:30:00Z")

    @Test
    fun `IN-01 an active notice for every bank shows as a facepal row with its state and start`() {
        val notices =
            StatusNotices(
                file(
                    """
                    notices:
                      - id: ntc-001
                        state: MAINTENANCE
                        since: 2027-01-15T22:00:00Z
                        until: 2027-01-16T00:00:00Z
                        banks: [all]
                    """.trimIndent(),
                ),
            )
        val row = notices.rows("sbka", now).single()
        assertThat(row["service"]).isEqualTo("facepal")
        assertThat(row["state"]).isEqualTo("MAINTENANCE")
        assertThat(row["since"]).isEqualTo("2027-01-15T22:00:00Z")
        assertThat(row["checked_at"]).isEqualTo(now.toString())
        assertThat(row["error_rate"]).isEqualTo("0.0000")
        assertThat(row["answers"]).isEqualTo(0)
    }

    @Test
    fun `IN-01 a notice shows only to the banks it names, and only inside its window`() {
        val notices =
            StatusNotices(
                file(
                    """
                    notices:
                      - { id: ntc-002, state: DEGRADED, since: 2027-01-15T22:00:00Z, banks: [sbkb] }
                      - { id: ntc-003, state: DOWN, since: 2027-01-16T08:00:00Z, banks: [all] }
                      - { id: ntc-004, state: DOWN, since: 2027-01-14T08:00:00Z, until: 2027-01-14T09:00:00Z, banks: [all] }
                    """.trimIndent(),
                ),
            )
        assertThat(notices.rows("sbka", now)).isEmpty()
        assertThat(notices.rows("sbkb", now).single()["state"]).isEqualTo("DEGRADED")
    }

    @Test
    fun `IN-01 of two active notices the worst state shows`() {
        val notices =
            StatusNotices(
                file(
                    """
                    notices:
                      - { id: ntc-005, state: MAINTENANCE, since: 2027-01-15T22:00:00Z, banks: [all] }
                      - { id: ntc-006, state: DOWN, since: 2027-01-15T22:10:00Z, banks: [all] }
                    """.trimIndent(),
                ),
            )
        val row = notices.rows("sbka", now).single()
        assertThat(row["state"]).isEqualTo("DOWN")
        assertThat(row["since"]).isEqualTo("2027-01-15T22:10:00Z")
    }

    @Test
    fun `IN-01 no file, an empty file or no notices means no row`() {
        assertThat(StatusNotices(null).rows("sbka", now)).isEmpty()
        assertThat(StatusNotices(file("")).rows("sbka", now)).isEmpty()
        assertThat(StatusNotices(file("notices: []")).rows("sbka", now)).isEmpty()
    }

    @Test
    fun `IN-01 a notice with an unknown state, a missing start, an end before its start or free text is refused`() {
        val bad =
            listOf(
                "notices:\n  - { id: n1, state: BROKEN, since: 2027-01-15T22:00:00Z, banks: [all] }",
                "notices:\n  - { id: n2, state: DOWN, banks: [all] }",
                "notices:\n  - { id: n3, state: DOWN, since: 2027-01-15T22:00:00Z, until: 2027-01-15T21:00:00Z, banks: [all] }",
                "notices:\n  - { id: n4, state: DOWN, since: 2027-01-15T22:00:00Z, banks: [all], text: we are down }",
                "notices:\n  - { id: n5, state: DOWN, since: 2027-01-15T22:00:00Z, banks: [] }",
            )
        for (b in bad) assertThatThrownBy { StatusNotices(file(b)).rows("sbka", now) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
