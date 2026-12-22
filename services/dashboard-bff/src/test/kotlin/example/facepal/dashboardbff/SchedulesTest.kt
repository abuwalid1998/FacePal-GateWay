package example.facepal.dashboardbff

import example.facepal.dashboardbff.reports.ScheduleRequest
import example.facepal.dashboardbff.reports.Schedules
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Scheduled reports (RP-F2, ADR-0074): on the bank's clock, with the owner's roles of the moment, to roles and by SFTP. */
class SchedulesTest : BffTest() {
    @Autowired lateinit var schedules: Schedules

    @Autowired lateinit var jdbc: JdbcClient

    private val started = TestClock.now
    private val hebron = ZoneId.of("Asia/Hebron")

    private val rp04 =
        """{"columns":["date","station","payments","p50_ms","p95_ms","over_10s"],
            "rows":[["2026-11-30","bank","5","900","2100","0"]]}"""

    @BeforeEach
    fun clean() {
        jdbc.sql("UPDATE report_schedules SET status = 'DELETED'").update()
        sftp.folder.listFiles().orEmpty().forEach(File::delete)
    }

    @AfterEach
    fun back() {
        TestClock.now = started
        sftp.down = false
    }

    private fun owner(role: String = "OPS"): Browser {
        val id = UUID.randomUUID().toString()
        keycloak.addUser(id, "u-${id.take(8)}", "Lina Khoury", emptyList(), listOf("dashboard-${role.lowercase()}"))
        return signIn(id, role)
    }

    private fun daily(more: String = "", time: String = "07:30") =
        """{"report_id":"RP-04","frequency":"daily","time":"$time","period":"previous_day","format":"pdf","language":"en"$more}"""

    private fun Browser.schedule(json: String): String =
        post("/api/reports/schedules", json).andExpect { status { isCreated() } }.andReturn().response.contentAsString

    private fun next(json: String) = Instant.parse(Regex("\"next_at\":\"([^\"]+)\"").find(json)!!.groupValues[1])

    /** The clock has moved past the session's end, so the user signs in again. */
    private fun Browser.only(): String = signIn(userId, "OPS").get("/api/reports/schedules").andReturn().response.contentAsString

    @Test
    fun `RP-F2 due times follow the bank's clock through the change of the hour`() {
        val r = ScheduleRequest("RP-04", "daily", "07:30", "previous_day", "pdf", "en")
        val winter = r.next(Instant.parse("2026-12-01T05:29:59Z"), hebron)
        assertEquals(Instant.parse("2026-12-01T05:30:00Z"), winter)
        assertEquals(Instant.parse("2026-12-02T05:30:00Z"), r.next(winter, hebron), "strictly after")
        assertEquals("07:30", r.next(Instant.parse("2027-07-01T12:00:00Z"), hebron).atZone(hebron).toLocalTime().toString())
        val weekly = r.copy(frequency = "weekly", weekday = 7)
        assertEquals("SUNDAY", weekly.next(winter, hebron).atZone(hebron).dayOfWeek.name)
        val monthly = r.copy(frequency = "monthly", monthDay = 1, period = "previous_month")
        assertEquals("2027-01-01", monthly.next(winter, hebron).atZone(hebron).toLocalDate().toString())
        assertEquals(LocalDate.of(2027, 2, 1) to LocalDate.of(2027, 2, 28), monthly.days(LocalDate.of(2027, 3, 1)))
        assertEquals(LocalDate.of(2027, 2, 22) to LocalDate.of(2027, 2, 28), r.copy(period = "last_7_days").days(LocalDate.of(2027, 3, 1)))
    }

    @Test
    fun `RP-F2 a due schedule runs once, reaches its roles in the dashboard and the bank by SFTP`() {
        val user = owner()
        val made = user.schedule(daily(""","recipients":["SUP"],"sftp":true"""))
        val due = next(made)
        gateway.answer("/reports/RP-04", 200, rp04)
        assertFalse(schedules.runNext(), "nothing before the time")
        TestClock.now = due.plusSeconds(30)
        assertTrue(schedules.runNext())
        assertFalse(schedules.runNext(), "once")
        val day = due.atZone(hebron).toLocalDate().minusDays(1)
        assertEquals("from=$day&to=$day&time_zone=Asia%2FHebron", gateway.calls.single().query!!.replace("Asia/Hebron", "Asia%2FHebron"))
        val after = user.only()
        assertTrue(after.contains("\"last_outcome\":\"OK\""), after)
        assertEquals(due.atZone(hebron).plusDays(1).toInstant(), next(after))
        val run = Regex("rpr_[0-9a-f]{24}").find(after)!!.value

        assertTrue(schedules.sendNext())
        assertFalse(schedules.sendNext())
        val files = sftp.folder.listFiles()!!.sortedBy { it.name }
        assertEquals(2, files.size, "the file and its hash, and no temporary file")
        val (pdf, hash) = files
        assertTrue(pdf.name.startsWith("RP-04_") && pdf.name.endsWith("_en.pdf"), pdf.name)
        val sum = MessageDigest.getInstance("SHA-256").digest(pdf.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("$sum  ${pdf.name}\n", hash.readText())
        assertEquals(
            sum,
            signIn(user.userId, "OPS").get("/api/reports/runs/$run/file?format=pdf").andReturn().response.getHeader("X-Content-SHA256"),
        )

        val sup = signIn("u_sup_sched", "SUP")
        sup.get("/api/reports/runs/$run").andExpect {
            status { isOk() }
            jsonPath("$.watermark") { value(org.hamcrest.Matchers.startsWith("Requested by Lina Khoury")) }
        }
        sup.get("/api/reports/runs").andExpect { jsonPath("$.items[0].id") { value(run) } }
        assertTrue(sup.get("/api/notifications").andReturn().response.contentAsString.contains("report.scheduled"))
        signIn("u_fra_sched", "FRA").get("/api/reports/runs/$run").andExpect { status { isNotFound() } }
        val events = jdbc.sql(
            "SELECT event FROM audit_log WHERE object LIKE :o ORDER BY position",
        ).param("o", "%$run").query(String::class.java).list()
        assertTrue(events.containsAll(listOf("report.run", "report.sent")), "$events")
    }

    @Test
    fun `RP-F2 a schedule has no more access than its owner has at that moment`() {
        val user = owner()
        TestClock.now = next(user.schedule(daily())).plusSeconds(1)
        keycloak.members.getValue(user.userId).clear()
        assertTrue(schedules.runNext())
        assertTrue(gateway.calls.isEmpty(), "the report was never asked for")
        assertTrue(user.only().contains("\"status\":\"STOPPED\",\"stop_reason\":\"NOT_PERMITTED\""), user.only())
        TestClock.now = TestClock.now.plus(Duration.ofDays(2))
        assertFalse(schedules.runNext(), "stopped for good")

        val leaver = owner()
        TestClock.now = next(leaver.schedule(daily())).plusSeconds(1)
        keycloak.profiles.getValue(leaver.userId)["enabled"] = false
        assertTrue(schedules.runNext())
        assertEquals(
            "OWNER_DISABLED",
            jdbc.sql(
                "SELECT stop_reason FROM report_schedules WHERE owner_id = :u",
            ).param("u", leaver.userId).query(String::class.java).single(),
        )
        assertTrue(
            jdbc.sql(
                "SELECT code FROM notifications WHERE user_id = :u",
            ).param("u", user.userId).query(String::class.java).list().contains("report.schedule_stopped"),
        )
    }

    @Test
    fun `RP-F2 what does not answer is asked again, then this run is given up and the next stands`() {
        val user = owner()
        val due = next(user.schedule(daily()))
        TestClock.now = due.plusSeconds(1)
        keycloak.down = true
        assertTrue(schedules.runNext())
        assertFalse(schedules.runNext(), "not at once")
        assertTrue(user.only().contains("KEYCLOAK_UNAVAILABLE"))
        keycloak.down = false
        gateway.answer("/reports/RP-04", 503, """{"code":"REPORTS_NOT_BUILT"}""")
        TestClock.now = TestClock.now.plusSeconds(61)
        assertTrue(schedules.runNext())
        gateway.answer("/reports/RP-04", 200, rp04)
        TestClock.now = TestClock.now.plusSeconds(121)
        assertTrue(schedules.runNext())
        assertTrue(user.only().contains("\"last_outcome\":\"OK\""))
        assertTrue(Duration.between(due, TestClock.now) < Duration.ofMinutes(10), "RP-F2: within 10 minutes, with two failures on the way")

        TestClock.now = next(user.only()).plus(Schedules.GIVE_UP)
        keycloak.down = true
        assertTrue(schedules.runNext())
        assertTrue(user.only().contains("\"last_outcome\":\"KEYCLOAK_UNAVAILABLE\""))
        assertTrue(next(user.only()).isAfter(TestClock.now))
        assertTrue(
            jdbc.sql(
                "SELECT code FROM notifications WHERE user_id = :u",
            ).param("u", user.userId).query(String::class.java).list().contains("report.schedule_failed"),
        )
    }

    @Test
    fun `RP-F2 a file goes only to the server with the bank's host key, and is kept until it gets there`() {
        val user = owner()
        TestClock.now = next(user.schedule(daily(""","sftp":true"""))).plusSeconds(1)
        gateway.answer("/reports/RP-04", 200, rp04)
        assertTrue(schedules.runNext())
        sftp.impostor { assertTrue(schedules.sendNext()) }
        assertEquals(0, sftp.folder.list()!!.size)
        sftp.down = true
        TestClock.now = TestClock.now.plusSeconds(61)
        assertTrue(schedules.sendNext())
        assertEquals(0, sftp.folder.list()!!.size)
        sftp.down = false
        TestClock.now = TestClock.now.plusSeconds(121)
        assertTrue(schedules.sendNext())
        assertEquals(2, sftp.folder.list()!!.size)
        assertEquals(
            "SENT",
            jdbc.sql("SELECT status FROM report_deliveries WHERE owner_id = :u").param("u", user.userId).query(String::class.java).single(),
        )
    }

    @Test
    fun `BR-11 a scheduled file above the bank's limit is not sent by itself, and its owner is told`() {
        val user = owner()
        TestClock.now = next(user.schedule(daily(""","sftp":true"""))).plusSeconds(1)
        val rows = List(10_001) { """["2026-11-30","bank","5","900","2100","0"]""" }.joinToString(",")
        gateway.answer("/reports/RP-04", 200, """{"columns":["date","station","payments","p50_ms","p95_ms","over_10s"],"rows":[$rows]}""")
        assertTrue(schedules.runNext())
        assertFalse(schedules.sendNext(), "nothing is waiting to be sent")
        assertTrue(
            jdbc.sql(
                "SELECT code FROM notifications WHERE user_id = :u",
            ).param("u", user.userId).query(String::class.java).list().contains("report.needs_approval"),
        )
        assertTrue(user.only().contains("\"last_outcome\":\"OK\""), "the report itself is there to read")
    }

    @Test
    fun `TX-08 a role that may not export sets up no file for the bank's server`() {
        owner("ENG").post("/api/reports/schedules", daily(""","sftp":true""")).andExpect { status { isForbidden() } }
    }

    @Test
    fun `RP-F2 a schedule names a real time, a report its owner may run and roles that may read it`() {
        val user = owner()
        fun code(json: String) = Regex(
            "\"code\":\"([^\"]+)\"",
        ).find(user.post("/api/reports/schedules", json).andReturn().response.contentAsString)?.groupValues?.get(1)
        assertEquals("INVALID_REQUEST", code(daily(time = "24:00")))
        assertEquals("INVALID_REQUEST", code(daily().replace("daily", "weekly")))
        assertEquals("INVALID_REQUEST", code(daily(""","weekday":1""")))
        assertEquals("INVALID_REQUEST", code(daily().replace("daily", "monthly").replace("}", ""","month_day":31}""")))
        assertEquals("INVALID_REQUEST", code(daily().replace("previous_day", "all")))
        assertEquals("RECIPIENT_NOT_PERMITTED:CSA", code(daily(""","recipients":["CSA"]""")))
        assertEquals("NOT_FOUND", code(daily(""","custom_id":"rpc_000000000000000000000000"""")))
        assertEquals("NOT_PERMITTED", code(daily().replace("RP-04", "RP-32")))
        user.get("/api/reports/schedules/options?report_id=RP-04").andExpect {
            jsonPath("$.time_zone") { value("Asia/Hebron") }
            jsonPath("$.sftp") { value(true) }
            jsonPath("$.recipients.length()") { value(9) }
        }
        val id = Regex("rps_[0-9a-f]{24}").find(user.schedule(daily()))!!.value
        owner().post("/api/reports/schedules/$id/delete").andExpect { status { isNotFound() } }
        user.post("/api/reports/schedules/$id/delete").andExpect { status { isNoContent() } }
        TestClock.now = TestClock.now.plus(Duration.ofDays(2))
        assertFalse(schedules.runNext())
    }
}
