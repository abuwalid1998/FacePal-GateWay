package example.facepal.data

import example.facepal.kit.ApiProblem
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.LocalTime

@SpringBootTest(classes = [OutboxTest.Config::class], properties = ["spring.flyway.locations=classpath:db/test-migration"])
class ServiceCalendarsTest(@Autowired val calendars: ServiceCalendars, @Autowired val jdbc: JdbcClient) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun db(r: DynamicPropertyRegistry) = LocalPostgres.register(r, "calendars_test")
    }

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM idempotency_keys").update()
        jdbc.sql("DELETE FROM bank_calendars").update()
    }

    private fun body(at: String, start: String = "08:00") =
        """{"approved_at":"$at","time_zone":"Asia/Hebron","business_days":["SUN","MON"],"holidays":["2026-12-27"],""" +
            """"work_start":"$start","work_end":"16:00"}"""

    private fun refused(code: String, call: () -> Unit) = assertThatThrownBy { call() }
        .isInstanceOfSatisfying(ApiProblem::class.java) { assertThat(it.code).isEqualTo(code) }

    @Test
    fun `BR-13 the approved calendar is kept per bank, and a late older one changes nothing`() {
        assertThat(calendars.of("sbka")).isNull()
        assertThat(calendars.put("sbka", body("2026-12-22T09:00:00Z"), "u_a", "u_b", "k1").status).isEqualTo(200)
        assertThat(calendars.of("sbka")!!.start).isEqualTo(LocalTime.of(8, 0))
        assertThat(calendars.of("sbkb")).isNull()

        calendars.put("sbka", body("2026-12-22T10:00:00Z", start = "09:00"), "u_a", "u_b", "k2")
        val late = calendars.put("sbka", body("2026-12-22T09:30:00Z", start = "07:00"), "u_a", "u_b", "k3")
        assertThat(late.body).contains("\"work_start\":\"09:00\"")
        assertThat(calendars.of("sbka")!!.start).isEqualTo(LocalTime.of(9, 0))
    }

    @Test
    fun `BR-09 a calendar needs a key, an actor and another person as checker`() {
        val ok = body("2026-12-22T09:00:00Z")
        refused("IDEMPOTENCY_KEY_REQUIRED") { calendars.put("sbka", ok, "u_a", "u_b", null) }
        refused("ACTOR_REQUIRED") { calendars.put("sbka", ok, null, "u_b", "k1") }
        refused("CHECKER_REQUIRED") { calendars.put("sbka", ok, "u_a", null, "k1") }
        refused("SAME_PERSON") { calendars.put("sbka", ok, "u_a", "u_a", "k1") }
    }

    @Test
    fun `BR-13 a body outside the contract is refused`() {
        val ok = body("2026-12-22T09:00:00Z")
        listOf(
            "{}",
            "not json",
            ok.replace("\"holidays\"", "\"closed\""),
            ok.replace("Asia/Hebron", "Mars/Olympus"),
            ok.replace("2026-12-22T09:00:00Z", "yesterday"),
            ok.replace("16:00", "07:00"),
        ).forEach { raw -> refused("INVALID_REQUEST") { calendars.put("sbka", raw, "u_a", "u_b", "k1") } }
        assertThat(calendars.of("sbka")).isNull()
    }
}
