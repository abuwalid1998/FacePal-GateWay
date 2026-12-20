package example.facepal.sdk.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.math.BigDecimal

class SettingsTest {
    private val now = Samples.NOW.epochSecond

    private fun verify(jws: String, held: SdkSettings? = null) = SdkSettings.verify(jws, "sbka", FacePalKeys.source(), now, held)

    @Test
    fun `the contract example verifies once FacePal signs it`() {
        val dir = System.getProperty("facepal.contracts")!!
        val example = File(dir, "examples/sdk-settings.valid.json").readText()
            .replace("1765360800", "$now").replace("1765447200", "${now + 86400}")
        val s = verify(FacePalKeys.sign(SdkSettings.TYPE, example))
        assertEquals(BigDecimal("0.90"), s.thresholds.minMatch)
        assertEquals(SdkSettings.Fallback.BANK_CONFIRMATION, s.fallback)
        assertEquals(DevicePolicy.STRICT, s.devicePolicy)
        assertEquals(3, s.rolloutVersion)
    }

    @Test
    fun `IN-09 the rollout version is read from the settings, and settings from an older server carry none`() {
        assertEquals(4, verify(Samples.settings(Samples.settingsClaims(rolloutVersion = "4"))).rolloutVersion)
        assertEquals(0, verify(Samples.settings(Samples.settingsClaims(rolloutVersion = "0"))).rolloutVersion)
        assertEquals(null, verify(Samples.settings(Samples.settingsClaims())).rolloutVersion)
        val on = Availability.of(
            verify(Samples.settings(Samples.settingsClaims(rolloutVersion = "4"))),
            now,
            "1.0.0",
            "i",
            FacePalEnvironment.PRODUCTION_FLOORS,
        )
        assertEquals(4, (on as Availability.Available).settingsVersion)
    }

    @Test
    fun `IN-09 a rollout version that is not a whole number from 0 is refused`() {
        listOf("-1", "\"3\"", "1.5", "true")
            .forEach { assertThrows<SettingsRefused>(it) { verify(Samples.settings(Samples.settingsClaims(rolloutVersion = it))) } }
    }

    @Test
    fun `settings for another bank, expired, from the future or older than the held copy are refused`() {
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(tenant = "sbkb"))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(exp = now))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(iat = now + 3600))) }
        val held = verify(Samples.settings(Samples.settingsClaims(iat = now - 10)))
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(iat = now - 3600, enabled = true)), held) }
        assertEquals(now, verify(Samples.settings(), held).issuedAt)
    }

    @Test
    fun `settings not signed by FacePal or badly formed are refused`() {
        assertThrows<SettingsRefused> { verify(FacePalKeys.sign(SdkSettings.TYPE, Samples.settingsClaims(), key = SoftwareKey())) }
        assertThrows<SettingsRefused> { verify(FacePalKeys.sign(LinkVerifier.TYPE, Samples.settingsClaims())) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(minMatch = "1.5"))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(minMatch = "high"))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(rollout = 101))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(min = "1.0"))) }
        assertThrows<SettingsRefused> { verify(Samples.settings(Samples.settingsClaims(fallback = "pin"))) }
    }

    @Test
    fun `remote thresholds and device policy can tighten the built-in floors, never loosen them`() {
        val loose = verify(
            Samples.settings(
                Samples.settingsClaims(
                    minMatch = "0.10",
                    policy = """{"block_rooted":false,"require_attestation":false,"block_emulators":false}""",
                ),
            ),
        )
        val a = Availability.of(loose, now, "1.0.0", "install-1", FacePalEnvironment.PRODUCTION_FLOORS) as Availability.Available
        assertEquals(BigDecimal("0.85"), a.thresholds.minMatch)
        assertEquals(BigDecimal("0.90"), a.thresholds.minLiveness)
        assertEquals(BigDecimal("0.10"), a.thresholds.maxDeepfake)
        assertEquals(DevicePolicy.STRICT, a.devicePolicy)
        val sandbox = Availability.of(loose, now, "1.0.0", "install-1", FacePalEnvironment.SANDBOX_FLOORS) as Availability.Available
        assertEquals(DevicePolicy.NONE, sandbox.devicePolicy)
    }

    @Test
    fun `thresholds compare scores as decimals, at the boundary too`() {
        val t = Thresholds.BUILT_IN
        assertTrue(t.passes(0.85, 0.85, 0.5, 0.2))
        assertEquals(false, t.passes(0.8499999, 0.99, 0.9, 0.0))
        assertEquals(false, t.passes(0.99, 0.99, 0.9, 0.21))
    }

    @Test
    fun `the kill switch, an old SDK, the rollout and missing settings each fall back`() {
        fun of(claims: String, version: String = "1.0.0", install: String = "i") =
            Availability.of(verify(Samples.settings(claims)), now, version, install, FacePalEnvironment.PRODUCTION_FLOORS)
        assertEquals(Availability.Reason.SWITCHED_OFF, (of(Samples.settingsClaims(enabled = false)) as Availability.Unavailable).reason)
        assertEquals(
            Availability.Reason.SDK_TOO_OLD,
            (of(Samples.settingsClaims(min = "1.2.0"), "1.1.9") as Availability.Unavailable).reason,
        )
        assertInstanceOf(Availability.Available::class.java, of(Samples.settingsClaims(min = "1.2.0"), "1.10.0"))
        assertEquals(Availability.Reason.NOT_IN_ROLLOUT, (of(Samples.settingsClaims(rollout = 0)) as Availability.Unavailable).reason)
        val none = Availability.of(null, now, "1.0.0", "i", FacePalEnvironment.PRODUCTION_FLOORS) as Availability.Unavailable
        assertEquals(Availability.Reason.NO_SETTINGS, none.reason)
        val held = verify(Samples.settings(Samples.settingsClaims(exp = now + 10)))
        val later = Availability.of(held, now + 10, "1.0.0", "i", FacePalEnvironment.PRODUCTION_FLOORS) as Availability.Unavailable
        assertEquals(Availability.Reason.SETTINGS_EXPIRED, later.reason)
        assertEquals(
            SdkSettings.Fallback.NONE,
            (of(Samples.settingsClaims(enabled = false, fallback = "none")) as Availability.Unavailable).fallback,
        )
    }

    @Test
    fun `rollout buckets are stable and spread`() {
        val buckets = (1..2000).map { Availability.bucket("sbka", "install-$it") }
        assertEquals(buckets, (1..2000).map { Availability.bucket("sbka", "install-$it") })
        val under20 = buckets.count { it < 20 }
        assertTrue(under20 in 320..480, "about 20% in a 20% rollout, got $under20")
        assertTrue(buckets.all { it in 0..99 })
    }

    @Test
    fun `rollout buckets match the vectors the iOS SDK shares`() {
        val file = File(System.getProperty("facepal.contracts")!!, "examples/sdk-rollout.vectors.json")
        val v = kotlinx.serialization.json.Json.parseToJsonElement(file.readText())
        val list = (v as kotlinx.serialization.json.JsonObject)["vectors"] as kotlinx.serialization.json.JsonArray
        list.forEach {
            val o = it as kotlinx.serialization.json.JsonObject
            assertEquals(o.long("bucket")!!.toInt(), Availability.bucket(o.str("tenant_id")!!, o.str("install_id")!!))
        }
        assertEquals(2, list.size)
    }

    @Test
    fun `cohorts are read from the settings and settings without them name none`() {
        assertEquals(setOf("staff"), verify(Samples.settings(Samples.settingsClaims(cohorts = """["staff"]"""))).cohorts)
        assertEquals(emptySet<String>(), verify(Samples.settings(Samples.settingsClaims())).cohorts)
    }

    @Test
    fun `cohorts that are not a list of names are refused`() {
        listOf(
            """"staff"""",
            """["Staff Members"]""",
            """[1]""",
            """["staff","staff"]""",
            (1..9).joinToString(",", "[", "]") {
                "\"c${it}a\""
            },
        )
            .forEach { assertThrows<SettingsRefused>(it) { verify(Samples.settings(Samples.settingsClaims(cohorts = it))) } }
    }

    @Test
    fun `a cohort the app names lets the installation in at rollout zero, the kill switch still wins`() {
        fun of(claims: String, cohort: String?) =
            Availability.of(verify(Samples.settings(claims)), now, "1.0.0", "install-1", FacePalEnvironment.PRODUCTION_FLOORS, cohort)
        val staffOnly = Samples.settingsClaims(rollout = 0, cohorts = """["staff"]""")
        assertInstanceOf(Availability.Available::class.java, of(staffOnly, "staff"))
        assertEquals(Availability.Reason.NOT_IN_ROLLOUT, (of(staffOnly, null) as Availability.Unavailable).reason)
        assertEquals(Availability.Reason.NOT_IN_ROLLOUT, (of(staffOnly, "friends") as Availability.Unavailable).reason)
        val off = Samples.settingsClaims(rollout = 0, cohorts = """["staff"]""", enabled = false)
        assertEquals(Availability.Reason.SWITCHED_OFF, (of(off, "staff") as Availability.Unavailable).reason)
    }

    @Test
    fun `cohort availability matches the cases the iOS SDK shares`() {
        val file = File(System.getProperty("facepal.contracts")!!, "examples/sdk-rollout.vectors.json")
        val v = kotlinx.serialization.json.Json.parseToJsonElement(file.readText()) as kotlinx.serialization.json.JsonObject
        val cases = v["cohort_cases"] as kotlinx.serialization.json.JsonArray
        cases.forEach {
            val o = it as kotlinx.serialization.json.JsonObject
            val claims = Samples.settingsClaims(
                tenant = o.str("tenant_id")!!,
                enabled = o.bool("enabled")!!,
                rollout = o.long("rollout_percent")!!.toInt(),
                cohorts = o["cohorts"].toString(),
            )
            val s = SdkSettings.verify(Samples.settings(claims), o.str("tenant_id")!!, FacePalKeys.source(), now, null)
            val a = Availability.of(s, now, "1.0.0", o.str("install_id")!!, FacePalEnvironment.PRODUCTION_FLOORS, o.str("host_cohort"))
            assertEquals(o.bool("available"), a is Availability.Available, o.toString())
        }
        assertEquals(8, cases.size)
    }

    @Test
    fun `the app may name only a cohort that looks like one`() {
        assertEquals("staff", Cohort.check("staff"))
        assertEquals(null, Cohort.check(null))
        assertThrows<IllegalArgumentException> { Cohort.check("Staff") }
    }

    @Test
    fun `published environments refuse to start without at least two pins`() {
        // This module's pins.properties is empty until release: both published environments fail closed.
        assertThrows<IllegalStateException> { FacePalEnvironment.production() }
        assertThrows<IllegalStateException> { FacePalEnvironment.sandbox() }
        assertThrows<IllegalArgumentException> { FacePalEnvironment.custom("http://api.test", "pay.test") }
        assertThrows<IllegalArgumentException> { FacePalEnvironment.custom("https://api.test", "pay.test", listOf("sha1/abc")) }
    }
}
