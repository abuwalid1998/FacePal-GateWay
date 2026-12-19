package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The sandbox bank's Keycloak realm (platform/security/keycloak) against ADR-0026 and AD-04. */
@Suppress("UNCHECKED_CAST")
class RealmTest {
    private val root = File(System.getProperty("dashboard.contractsDir") ?: "../../contracts").parentFile
    private val realm = JSONObjectUtils.parse(File(root, "platform/security/keycloak/realm-bank-sbka.json").readText())
    private val policyRoles =
        (
            (JSONObjectUtils.parse(File(root, "services/dashboard-bff/policy/data.json").readText())["facepal"] as Map<String, Any?>)
                ["dashboard_tables"] as Map<String, Any?>
            )["roles"] as List<String>

    private fun list(v: Any?) = v as List<Map<String, Any?>>

    @Test
    fun `the realm roles are exactly the policy's eleven roles`() {
        val roles = list((realm["roles"] as Map<String, Any?>)["realm"]).map { it["name"] }
        assertEquals(policyRoles.toSet(), roles.toSet())
        val mapped = list(realm["identityProviderMappers"]).map { (it["config"] as Map<String, Any?>)["role"] }
        assertEquals(policyRoles.toSet(), mapped.toSet())
    }

    @Test
    fun `AD-04 sessions - 15 minutes idle, 8 hours at most, one per user`() {
        assertEquals(900L, (realm["ssoSessionIdleTimeout"] as Number).toLong())
        assertEquals(28800L, (realm["ssoSessionMaxLifespan"] as Number).toLong())
        val limits = list(realm["authenticatorConfig"]).filter { it["alias"].toString().startsWith("one-session") }
        assertEquals(2, limits.size)
        limits.forEach { assertEquals("1", (it["config"] as Map<String, Any?>)["userRealmLimit"]) }
    }

    @Test
    fun `every way in ends with a one-time code`() {
        val flows = list(realm["authenticationFlows"]).associateBy { it["alias"] }
        listOf("sandbox-password-and-otp", "bank-second-factor").forEach { alias ->
            val otp = list(flows.getValue(alias)["authenticationExecutions"]).single { it["authenticator"] == "auth-otp-form" }
            assertEquals("REQUIRED", otp["requirement"], alias)
        }
        val idp = list(realm["identityProviders"]).single()
        assertEquals("bank-second-factor", idp["postBrokerLoginFlowAlias"])
    }

    @Test
    fun `the dashboard client is confidential, code flow only, PKCE S256, amr and roles in the ID token`() {
        val client = list(realm["clients"]).single { it["clientId"] == "dashboard-bff" }
        assertFalse(client["publicClient"] as Boolean)
        assertFalse(client["implicitFlowEnabled"] as Boolean)
        assertFalse(client["directAccessGrantsEnabled"] as Boolean)
        assertEquals("S256", (client["attributes"] as Map<String, Any?>)["pkce.code.challenge.method"])
        val mappers = list(client["protocolMappers"]).map { it["protocolMapper"] }
        assertTrue("oidc-amr-mapper" in mappers && "oidc-usermodel-realm-role-mapper" in mappers)
    }

    @Test
    fun `AD-02 each role has its dashboard group, changed only by the admin client's narrow service account`() {
        val groups = list(realm["groups"]).associateBy { it["name"] }
        assertEquals(policyRoles.map { "dashboard-" + it.lowercase() }.toSet(), groups.keys)
        policyRoles.forEach { assertEquals(listOf(it), groups.getValue("dashboard-" + it.lowercase())["realmRoles"]) }

        val admin = list(realm["clients"]).single { it["clientId"] == "dashboard-bff-admin" }
        assertTrue(admin["serviceAccountsEnabled"] as Boolean)
        listOf("publicClient", "standardFlowEnabled", "implicitFlowEnabled", "directAccessGrantsEnabled").forEach {
            assertFalse(admin[it] as Boolean, it)
        }
        val account = list(realm["users"]).single { it["serviceAccountClientId"] == "dashboard-bff-admin" }
        assertEquals(
            mapOf("realm-management" to listOf("view-users", "manage-users", "query-groups")),
            account["clientRoles"],
        )
        assertFalse("realmRoles" in account)
    }

    @Test
    fun `ASVS 2_1_1 2_1_2 2_1_9 2_1_10 passwords are 14 to 128 characters, with no history and no composition rules`() {
        val rules = realm["passwordPolicy"].toString().split(" and ").map { it.trim() }.toSet()
        assertEquals(setOf("length(14)", "maxLength(128)", "notUsername"), rules)
        assertEquals(true, realm["bruteForceProtected"])
    }

    @Test
    fun `no credentials or secrets in the realm file`() {
        val text = File(root, "platform/security/keycloak/realm-bank-sbka.json").readText()
        assertFalse("\"credentials\"" in text)
        Regex("\"clientSecret\"\\s*:\\s*\"([^\"]*)\"").findAll(text).forEach {
            assertTrue(it.groupValues[1].startsWith("\${vault."), it.value)
        }
        assertFalse(Regex("\"secret\"\\s*:").containsMatchIn(text))
    }
}
