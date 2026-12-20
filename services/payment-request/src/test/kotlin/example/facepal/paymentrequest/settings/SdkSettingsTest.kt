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
        assertEquals(setOf("min_version", "rollout_percent", "cohorts", "kill_switch", "fallback", "face_check"), v.keys)
    }

    @Test
    fun `IN-09 the contract spells the bank's fallback with a hyphen and shows the kill switch`() {
        val t = tenants("id: bnka\nsdk:\n  kill_switch: true\n")
        val v = SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("bnka")!!
        assertEquals("bank-confirmation", v["fallback"])
        assertEquals(true, v["kill_switch"])
        assertNull(SdkSettings(t, TestKeys.signer("settings-test"), Clock.systemUTC()).view("nosuchbank"))
    }
}
