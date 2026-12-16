package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/** AD-02 and AD-03 (ADR-0045): the bank's users and roles, and the changes a second administrator approves. */
@Suppress("UNCHECKED_CAST")
class AdministrationTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    private fun idOf(json: String) = Regex("\"id\":\"(act_[^\"]+)\"").find(json)!!.groupValues[1]

    private fun json(b: Browser, path: String): Map<String, Any?> =
        JSONObjectUtils.parse(b.get(path).andExpect { status { isOk() } }.andReturn().response.contentAsString)

    private fun items(m: Map<String, Any?>) = (m["items"] as List<Map<String, Any?>>)

    private fun user(username: String, name: String, directory: List<String> = emptyList(), granted: List<String> = emptyList()): String {
        val id = UUID.randomUUID().toString()
        keycloak.addUser(id, username, name, directory, granted.map { "dashboard-${it.lowercase()}" })
        return id
    }

    private fun propose(b: Browser, action: String, target: String, params: String = "{}") =
        b.post("/api/actions", """{"action":"$action","target":"$target","params":$params,"reason":"leaver"}""")

    @Test
    fun `AD-02 the users list each role with where it comes from, and only administrators may change them`() {
        val rana = user("rana.h", "Rana Haddad", directory = listOf("OPS"), granted = listOf("SUP"))
        val admin = user("admin.one", "Admin One", directory = listOf("ADM"))
        keycloak.directRoles[rana]!! += listOf("default-roles-bank-sbka", "offline_access")

        val reader = signIn(admin, "ADM")
        assertEquals(listOf(rana), items(json(reader, "/api/admin/users?q=rana")).map { it["id"] }, "the search is the sign-on's")
        val page = json(reader, "/api/admin/users")
        val r = items(page).single { it["id"] == rana }
        assertEquals("rana.h", r["username"])
        assertEquals("Rana Haddad", r["name"])
        assertEquals(true, r["enabled"])
        assertEquals(listOf(mapOf("role" to "OPS", "source" to "directory"), mapOf("role" to "SUP", "source" to "dashboard")), r["roles"])
        assertEquals(false, r["self"])
        assertEquals(true, items(page).single { it["id"] == admin }["self"])
        assertEquals(listOf("change_user_roles", "disable_user", "enable_user"), page["allowed_actions"])
        assertFalse(r.containsKey("email"), "nothing but what the page shows")

        // The auditor reads, changes nothing; the operations roles do not see the users.
        assertEquals(emptyList<String>(), json(signIn("u_aud_1", "AUD"), "/api/admin/users")["allowed_actions"])
        signIn("u_ops_1", "OPS").get("/api/admin/users").andExpect { status { isForbidden() } }
        signIn("u_cmp_1", "CMP").get("/api/admin/users").andExpect { status { isForbidden() } }
    }

    @Test
    fun `AD-02 disabling a user needs a second administrator, ends their sessions, and enabling brings them back`() {
        val target = user("omar.k", "Omar K", directory = listOf("OPS"))
        val adm1 = user("adm.1", "Adm One", directory = listOf("ADM"))
        val victim = signIn(target, "OPS")
        val maker = signIn(adm1, "ADM")

        val id = idOf(
            propose(maker, "disable_user", target).andExpect { jsonPath("$.status") { value("PENDING") } }
                .andReturn().response.contentAsString,
        )
        assertEquals(true, keycloak.profiles[target]!!["enabled"], "an unapproved change has no effect")
        victim.get("/api/me").andExpect { status { isOk() } }
        propose(maker, "disable_user", adm1).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("OWN_ROLES") }
        }
        propose(maker, "disable_user", target, """{"why":"x"}""").andExpect { jsonPath("$.code") { value("UNKNOWN_PARAMETER:why") } }
        propose(maker, "disable_user", "not-a-user").andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }

        signIn("u_adm_2", "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals(false, keycloak.profiles[target]!!["enabled"])
        assertTrue(keycloak.calls.any { it.method == "POST" && it.path == "/users/$target/logout" })
        victim.get("/api/me").andExpect { status { isUnauthorized() } }
        assertTrue(audit.recent("sbka", 10).any { it.event == "user.disabled" && it.obj == "$target:$id" })

        val back = idOf(propose(maker, "enable_user", target).andReturn().response.contentAsString)
        signIn("u_adm_2", "ADM").post("/api/actions/$back/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals(true, keycloak.profiles[target]!!["enabled"])
        assertTrue(audit.recent("sbka", 10).any { it.event == "user.enabled" && it.obj == "$target:$back" })
    }

    @Test
    fun `AD-03 a clone is checked by the policy before it is stored, and once approved it applies`() {
        val maker = signIn("u_adm_3", "ADM")
        propose(maker, "change_custom_role", "CSA-SENIOR", """{"base":"CSA","grants":{"transactions.view":"M","fraud_scores.view":"V"}}""")
            .andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("FORBIDDEN:fraud_scores.view") }
            }
        propose(maker, "change_custom_role", "OPS", """{"base":"OPS","grants":{}}""").andExpect {
            jsonPath("$.code") { value("NAME_TAKEN") }
        }
        propose(maker, "change_custom_role", "ops night", """{"base":"OPS","grants":{}}""").andExpect {
            jsonPath("$.code") { value("INVALID_TARGET") }
        }
        propose(maker, "change_custom_role", "OPS-NIGHT", """{"base":"OPS","grants":{"payment.inquiry":"X"}}""").andExpect {
            jsonPath("$.code") { value("UNKNOWN_LEVEL:payment.inquiry") }
        }

        val id = idOf(
            propose(maker, "change_custom_role", "OPS-NIGHT", """{"base":"OPS","grants":{"transactions.view":"V","payment.inquiry":"A"}}""")
                .andExpect { jsonPath("$.status") { value("PENDING") } }.andReturn().response.contentAsString,
        )
        assertNull(
            json(maker, "/api/admin/roles")["custom"].let { c ->
                (c as List<Map<String, Any?>>).firstOrNull {
                    it["name"] ==
                        "OPS-NIGHT"
                }
            },
        )
        signIn("u_adm_4", "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        assertTrue(audit.recent("sbka", 10).any { it.event == "role.defined" && it.obj == "OPS-NIGHT:OPS:$id" })

        val night = (json(maker, "/api/admin/roles")["custom"] as List<Map<String, Any?>>).single { it["name"] == "OPS-NIGHT" }
        assertEquals("OPS", night["base"])
        assertEquals(mapOf("transactions.view" to "V", "payment.inquiry" to "A"), night["grants"])
        assertEquals(false, night["in_sign_on"], "the realm has no dashboard-ops-night group yet")
        keycloak.groups["dashboard-ops-night"] = UUID.randomUUID().toString()
        assertEquals(
            true,
            (json(maker, "/api/admin/roles")["custom"] as List<Map<String, Any?>>).single {
                it["name"] == "OPS-NIGHT"
            }["in_sign_on"],
        )

        // A user holding the clone gets exactly what it grants.
        val modules = json(signIn("u_night_1", "OPS-NIGHT"), "/api/me")["modules"] as List<String>
        assertTrue("transactions" in modules && "exceptions" in modules)
        assertFalse("reports" in modules)

        // Removing it also waits for a second administrator.
        val gone = idOf(propose(maker, "change_custom_role", "OPS-NIGHT", """{"remove":true}""").andReturn().response.contentAsString)
        signIn("u_adm_4", "ADM").post("/api/actions/$gone/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals(emptyList<Any>(), json(maker, "/api/admin/roles")["custom"])
    }

    @Test
    fun `AD-03 the matrix shows every standard role, and what each family may never hold`() {
        val roles = json(signIn("u_aud_2", "AUD"), "/api/admin/roles")
        val standard = roles["standard"] as List<Map<String, Any?>>
        assertEquals(listOf("ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE"), standard.map { it["name"] })
        val csa = standard.single { it["name"] == "CSA" }
        assertEquals("M", (csa["grants"] as Map<String, Any?>)["transactions.view"])
        assertTrue("fraud_scores.view" in (csa["forbidden"] as List<String>))
        assertTrue(
            "payment.inquiry" in (
                standard.single {
                    it["name"] == "AUD"
                }["forbidden"] as List<String>
                ),
            "a read-only family never acts",
        )
        assertTrue("transactions.view" in (roles["permissions"] as List<String>))
        assertEquals(emptyList<String>(), roles["allowed_actions"])
        signIn("u_fra_1", "FRA").get("/api/admin/roles").andExpect { status { isForbidden() } }
    }
}
