package example.facepal.dashboardbff

import example.facepal.dashboardbff.actions.Actions
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.util.UUID

/** AD-02 and ADR-0031: role changes go to Keycloak only once a second administrator approves. */
class UserRolesTest : BffTest() {
    @Autowired lateinit var actions: Actions

    @Autowired lateinit var audit: AuditLog

    private fun idOf(json: String) = Regex("\"id\":\"(act_[^\"]+)\"").find(json)!!.groupValues[1]

    private fun change(target: String, grant: List<String> = emptyList(), revoke: List<String> = emptyList()): String {
        val g = grant.joinToString(",") { "\"$it\"" }
        val r = revoke.joinToString(",") { "\"$it\"" }
        return """{"action":"change_user_roles","target":"$target","params":{"grant":[$g],"revoke":[$r]},"reason":"moved to operations"}"""
    }

    private fun newUser(vararg groups: String): String {
        val id = UUID.randomUUID().toString()
        keycloak.members[id] = groups.map { keycloak.groups.getValue(it) }.toMutableSet()
        return id
    }

    @Test
    fun `AD-02 an unapproved role change has no effect, and an approved one changes the groups and ends the sessions`() {
        val user = newUser("dashboard-vwr")
        // The user is signed in with the old roles.
        val victim = signIn(user, "VWR")
        val made =
            signIn("u_adm_1", "ADM").post("/api/actions", change(user, grant = listOf("OPS"), revoke = listOf("VWR"))).andExpect {
                status { isCreated() }
                jsonPath("$.status") { value("PENDING") }
                jsonPath("$.checkers[0]") { value("ADM") }
            }.andReturn().response.contentAsString
        val id = idOf(made)
        assertTrue(keycloak.calls.isEmpty(), "nothing reaches Keycloak before approval")
        assertEquals(setOf("dashboard-vwr"), keycloak.groupsOf(user))
        victim.get("/api/me").andExpect { status { isOk() } }

        // Not the maker, and not anyone without the administrator role.
        signIn("u_adm_1", "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.code") { value("MAKER_CANNOT_APPROVE") } }
        signIn("u_sup_9", "SUP").post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        assertTrue(keycloak.calls.isEmpty())

        signIn("u_adm_2", "ADM").post("/api/actions/$id/approve").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("DONE") }
        }
        assertEquals(setOf("dashboard-ops"), keycloak.groupsOf(user))
        assertTrue(keycloak.calls.any { it.method == "POST" && it.path == "/users/$user/logout" }, "Keycloak sessions end")
        victim.get("/api/me").andExpect { status { isUnauthorized() } }

        val entries = audit.recent("sbka", 10)
        val change = entries.first { it.event == "user.roles" }
        assertEquals("$user:VWR>OPS", change.obj)
        assertTrue(entries.any { it.event == "session.ended" && it.obj == "$user:$id" })
        assertTrue(entries.any { it.event == "action.executed" && it.obj == "change_user_roles:$id" && it.outcome == "DONE" })
    }

    @Test
    fun `AD-02 a proposal is checked before it is stored`() {
        val adm = signIn("u_adm_3", "ADM")
        val user = newUser()
        adm.post("/api/actions", change("not-a-uuid", grant = listOf("OPS"))).andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }
        adm.post("/api/actions", change(user)).andExpect { jsonPath("$.code") { value("MISSING_PARAMETER:grant") } }
        adm.post("/api/actions", change(user, grant = listOf("GOD"))).andExpect { jsonPath("$.code") { value("UNKNOWN_ROLE:GOD") } }
        adm.post("/api/actions", change(user, grant = listOf("OPS"), revoke = listOf("OPS"))).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:revoke") }
        }
        adm.post(
            "/api/actions",
            """{"action":"change_user_roles","target":"$user","params":{"grant":["OPS"],"password":"x"},"reason":"r"}""",
        ).andExpect { jsonPath("$.code") { value("UNKNOWN_PARAMETER:password") } }
        // Nobody changes their own roles, even with a second administrator to approve.
        val selfId = UUID.randomUUID().toString()
        signIn(selfId, "ADM").post("/api/actions", change(selfId, grant = listOf("AUD"))).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("SELF_ROLE_CHANGE") }
        }
        // Only administrators propose.
        signIn("u_ops_7", "OPS").post("/api/actions", change(user, grant = listOf("SUP"))).andExpect { status { isForbidden() } }
        assertTrue(keycloak.calls.isEmpty())
    }

    @Test
    fun `AD-02 a second administrator never approves a change to their own roles`() {
        val checker = UUID.randomUUID().toString()
        keycloak.members[checker] = mutableSetOf(keycloak.groups.getValue("dashboard-adm"))
        val id = idOf(
            signIn("u_adm_6", "ADM").post("/api/actions", change(checker, grant = listOf("AUD"))).andReturn().response.contentAsString,
        )
        signIn(checker, "ADM").post("/api/actions/$id/approve").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("OWN_ROLES") }
        }
        assertTrue(keycloak.calls.isEmpty())
        signIn("u_adm_7", "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
    }

    @Test
    fun `AD-02 Keycloak down is retried with the same change, a missing user or group fails`() {
        val user = newUser()
        val id = idOf(
            signIn("u_adm_4", "ADM").post("/api/actions", change(user, grant = listOf("CMP"))).andReturn().response.contentAsString,
        )
        keycloak.down = true
        signIn("u_adm_5", "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("EXECUTING") } }
        keycloak.down = false
        TestClock.advance(Duration.ofMinutes(1))
        actions.resumeStuck()
        assertEquals(setOf("dashboard-cmp"), keycloak.groupsOf(user))
        signIn("u_adm_5", "ADM").get("/api/actions/$id").andExpect { jsonPath("$.status") { value("DONE") } }

        val ghost = UUID.randomUUID().toString()
        val gid = idOf(
            signIn("u_adm_4", "ADM").post("/api/actions", change(ghost, grant = listOf("CMP"))).andReturn().response.contentAsString,
        )
        signIn("u_adm_5", "ADM").post("/api/actions/$gid/approve").andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.result_code") { value("USER_NOT_FOUND") }
        }

        keycloak.groups.remove("dashboard-eng")
        val eid = idOf(
            signIn("u_adm_4", "ADM").post("/api/actions", change(user, grant = listOf("ENG"))).andReturn().response.contentAsString,
        )
        signIn("u_adm_5", "ADM").post("/api/actions/$eid/approve").andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.result_code") { value("ROLE_GROUP_MISSING:ENG") }
        }
        assertEquals(setOf("dashboard-cmp"), keycloak.groupsOf(user), "a failed change leaves the groups as they were")
    }
}
