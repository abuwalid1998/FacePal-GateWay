package example.facepal.paymentrequest.settings

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.StrictJws
import example.facepal.crypto.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class SdkSettingsTest {
    private fun tenants(yaml: String): Map<String, TenantSdk> {
        val dir = kotlin.io.path.createTempDirectory("tenants").toFile()
        File(dir, "bnka.yaml").writeText(yaml)
        return try {
            SdkSettings.load(dir.path)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the kill switch turns the bank off`() {
        val t = tenants("id: bnka\nsdk:\n  kill_switch: true\n")["bnka"]!!
        assertFalse(t.enabled)
    }

    @Test
    fun `a bank without an sdk block gets cautious defaults`() {
        val t = tenants("id: bnka\n")["bnka"]!!
        assertEquals(100, t.rolloutPercent)
        assertEquals("bank_confirmation", t.fallback)
        assertEquals("0.90", t.faceCheck["min_liveness"]!!.toPlainString())
    }

    @Test
    fun `settings outside their ranges are refused at start`() {
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  rollout_percent: 120\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  fallback: skip_face_check\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  min_version: latest\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nface_check:\n  min_match: 1.5\n") }
    }

    @Test
    fun `cohorts from the tenant file are signed into the settings`() {
        val t = tenants("id: bnka\nsdk:\n  rollout_percent: 0\n  cohorts: [staff]\n")
        assertEquals(listOf("staff"), t["bnka"]!!.cohorts)
        val clock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC)
        val jws = SdkSettings(t, TestKeys.signer("settings-test"), clock).forTenant("bnka")!!
        val claims = ObjectMapper().readTree(StrictJws.parse(jws, SdkSettings.TYPE).payload)
        assertEquals(0, claims["rollout_percent"].asInt())
        assertEquals(listOf("staff"), claims["cohorts"].map { it.asText() })
    }

    @Test
    fun `a bank without cohorts signs an empty list`() {
        assertEquals(emptyList<String>(), tenants("id: bnka\n")["bnka"]!!.cohorts)
    }

    @Test
    fun `cohorts that are not names, repeated or too many are refused at start`() {
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  cohorts: [Staff Members]\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  cohorts: [staff, staff]\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  cohorts: [c1a, c2a, c3a, c4a, c5a, c6a, c7a, c8a, c9a]\n") }
        assertThrows<IllegalArgumentException> { tenants("id: bnka\nsdk:\n  cohorts: staff\n") }
    }

    @Test
    fun `a new signature is made once the reuse period is over`() {
        var now = Instant.parse("2026-12-10T10:00:00Z")
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?) = this

            override fun instant() = now
        }
        val s = SdkSettings(tenants("id: bnka\n"), TestKeys.signer("settings-test"), clock)
        val first = s.forTenant("bnka")!!
        now = now.plus(Duration.ofMinutes(59))
        assertEquals(first, s.forTenant("bnka"))
        now = now.plus(Duration.ofMinutes(2))
        val second = s.forTenant("bnka")!!
        assertNotEquals(first, second)
        val claims = ObjectMapper().readTree(StrictJws.parse(second, SdkSettings.TYPE).payload)
        assertEquals(now.epochSecond, claims["iat"].asLong())
        assertNull(s.forTenant("nobody"))
    }

    @Test
    fun `IN-09 the dashboard sees the rollout the phone is signed, with thresholds as decimal strings`() {
        val t =
            tenants(
                "id: bnka\nsdk:\n  rollout_percent: 0\n  cohorts: [staff]\n  fallback: none\n  min_version: 1.4.0\nface_check:\n  min_match: 0.92\n",
            )
        val v = SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("bnka")!!
        assertEquals("1.4.0", v["min_version"])
        assertEquals(0, v["rollout_percent"])
        assertEquals(listOf("staff"), v["cohorts"])
        assertEquals(false, v["kill_switch"])
        assertEquals("none", v["fallback"])
        assertEquals(
            mapOf("min_match" to "0.92", "min_liveness" to "0.90", "min_rppg" to "0.60", "max_deepfake" to "0.10"),
            v["face_check"],
        )
        assertEquals(setOf("min_version", "rollout_percent", "cohorts", "kill_switch", "fallback", "face_check", "version"), v.keys)
    }

    @Test
    fun `IN-09 the contract spells the bank's fallback with a hyphen and shows the kill switch`() {
        val t = tenants("id: bnka\nsdk:\n  kill_switch: true\n")
        val v = SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("bnka")!!
        assertEquals("bank-confirmation", v["fallback"])
        assertEquals(true, v["kill_switch"])
        assertNull(SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("nosuchbank"))
    }

    private val at = Instant.parse("2026-12-20T09:00:00Z")

    @Test
    fun `IN-04 an approved dashboard change sets the share, cohorts and the bank's kill switch the phone is signed`() {
        val t = tenants("id: bnka\nsdk:\n  rollout_percent: 0\n  cohorts: [staff]\n")
        val change = Rollout(2, 10, listOf("staff", "branch_a"), false, at)
        val settings = SdkSettings(t, TestKeys.signer("settings-test"), Clock.fixed(at, ZoneOffset.UTC), rollouts = { change })
        val claims = ObjectMapper().readTree(StrictJws.parse(settings.forTenant("bnka")!!, SdkSettings.TYPE).payload)
        assertEquals(10, claims["rollout_percent"].asInt())
        assertEquals(listOf("staff", "branch_a"), claims["cohorts"].map { it.asText() })
        val v = settings.view("bnka")!!
        assertEquals(2, v["version"])
        assertEquals("2026-12-20T09:00:00Z", v["changed_at"])
        assertEquals(10, v["rollout_percent"])
    }

    @Test
    fun `IN-04 the tenant file alone gives version 0, and its kill switch wins over any dashboard change`() {
        val t = tenants("id: bnka\n")
        assertEquals(0, SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("bnka")!!["version"])
        assertFalse(SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("bnka")!!.containsKey("changed_at"))
        val stopped = tenants("id: bnka\nsdk:\n  kill_switch: true\n")
        val settings =
            SdkSettings(stopped, TestKeys.signer("settings-test"), Clock.systemUTC(), rollouts = {
                Rollout(1, 100, emptyList(), false, at)
            })
        assertEquals(true, settings.view("bnka")!!["kill_switch"])
        val claims = ObjectMapper().readTree(StrictJws.parse(settings.forTenant("bnka")!!, SdkSettings.TYPE).payload)
        assertFalse(claims["enabled"].asBoolean())
    }

    @Test
    fun `IN-04 a change is signed at once, not after the hour a signature is otherwise reused`() {
        val t = tenants("id: bnka\nsdk:\n  rollout_percent: 0\n")
        var current: Rollout? = null
        val settings = SdkSettings(t, TestKeys.signer("settings-test"), Clock.fixed(at, ZoneOffset.UTC), rollouts = { current })
        val first = settings.forTenant("bnka")!!
        assertEquals(first, settings.forTenant("bnka"))
        current = Rollout(1, 1, emptyList(), false, at)
        val second = settings.forTenant("bnka")!!
        assertNotEquals(first, second)
        assertEquals(1, ObjectMapper().readTree(StrictJws.parse(second, SdkSettings.TYPE).payload)["rollout_percent"].asInt())
    }

    @Test
    fun `IN-09 the phone is signed which change of the rollout it holds, 0 for the tenant file alone`() {
        val t = tenants("id: bnka\nsdk:\n  rollout_percent: 0\n")
        var current: Rollout? = null
        val settings = SdkSettings(t, TestKeys.signer("settings-test"), Clock.fixed(at, ZoneOffset.UTC), rollouts = { current })
        fun claims() = ObjectMapper().readTree(StrictJws.parse(settings.forTenant("bnka")!!, SdkSettings.TYPE).payload)
        assertEquals(0, claims()["rollout_version"].asInt())
        current = Rollout(3, 25, emptyList(), false, at)
        assertEquals(3, claims()["rollout_version"].asInt())
        // A rollback to the file's values is a new change: same settings, a new version for the phone to report.
        current = Rollout(4, 0, emptyList(), false, at)
        assertEquals(4, claims()["rollout_version"].asInt())
        assertEquals(0, claims()["rollout_percent"].asInt())
    }
}
