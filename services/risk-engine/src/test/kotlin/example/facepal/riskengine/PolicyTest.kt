package example.facepal.riskengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import example.facepal.riskengine.policy.Bands
import example.facepal.riskengine.policy.PolicyError
import example.facepal.riskengine.policy.RiskPolicy
import example.facepal.riskengine.policy.TenantPolicies
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal

class PolicyTest {
    private val yaml = ObjectMapper(YAMLFactory())

    private fun parse(text: String) = TenantPolicies.parse("t", yaml.readTree(text), null)

    @Test
    fun `the sandbox banks load, and Bank B is stricter`() {
        val all = TenantPolicies.load(Fixtures.tenantsDir)
        val a = all.getValue("sbka")
        val b = all.getValue("sbkb")
        assertEquals(Bands(), a.bands)
        assertEquals(Bands(35, 65, 85), b.bands)
        assertEquals(10, b.holdMinutes)
        assertEquals(BigDecimal("3000.00"), b.limits.getValue("ILS").maxPayment)
        assertEquals(RiskPolicy.DEFAULT_LIMITS.getValue("USD"), b.limits.getValue("USD"))
        assertEquals(0, BigDecimal("0.90").compareTo(a.minMatch))
        assertEquals(Bands(), all.getValue("sbkc").bands) // no risk block: FacePal's defaults
    }

    @Test
    fun `bands map scores`() {
        val b = Bands()
        assertEquals(
            listOf("LOW", "LOW", "MEDIUM", "MEDIUM", "HIGH", "HIGH", "CRITICAL", "CRITICAL"),
            listOf(0, 39, 40, 69, 70, 89, 90, 100).map(b::of),
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "bands: { medium_from: 45 }",
            "bands: { high_from: 75 }",
            "bands: { critical_from: 95 }",
            "bands: { medium_from: 29 }",
            "bands: { medium_from: 40, high_from: 55, critical_from: 80 }\nhold_minutes: 30",
            "hold_minutes: 4",
            "block_hours: 12",
            "rules: { velocity_max_10m: 5 }",
            "rules: { velocity_points: 10 }",
            "rules: { failed_checks_from: 4 }",
            "limits: { ILS: { max_payment: \"6000.00\" } }",
            "limits: { ILS: { max_payment: 4000 } }",
            "limits: { ILS: { max_daily: \"0.00\" } }",
            "limits: { GBP: { max_payment: \"100.00\" } }",
            "bands: { medium_from: 40, high_from: 40 }",
        ],
    )
    fun `a bank cannot loosen FacePal's rules`(text: String) {
        assertThrows<PolicyError> { parse(text) }
    }

    @Test
    fun `stricter settings are accepted and change the rules version`() {
        val p = parse("bands: { medium_from: 30, high_from: 55, critical_from: 80 }\nhold_minutes: 5\nrules: { velocity_points: 40 }")
        assertEquals(Bands(30, 55, 80), p.bands)
        assertEquals(40, p.velocityPoints)
        assertNotEquals(parse("hold_minutes: 15").version, p.version)
        assert(p.version.startsWith("rules/1+t."))
    }
}
