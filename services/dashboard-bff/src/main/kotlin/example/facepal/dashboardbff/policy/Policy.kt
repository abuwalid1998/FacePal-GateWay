package example.facepal.dashboardbff.policy

import com.nimbusds.jose.util.JSONObjectUtils
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The user as the policy sees them; [customRoles] are the bank's clones (AD-03). */
data class PolicyUser(
    val id: String,
    val roles: List<String>,
    val elevated: Boolean = false,
    val customRoles: Map<String, Map<String, Any?>> = emptyMap(),
)

/** One answer from services/dashboard-bff/policy. Anything but an explicit allow is a refusal. */
data class Decision(val allow: Boolean, val reason: String?, val fields: Map<String, Any?> = emptyMap()) {
    val masked: Boolean get() = fields["masked"] != false
    val fraudScores: Boolean get() = fields["fraud_scores"] == true
    val needsChecker: Boolean get() = fields["needs_checker"] == true
    val movesMoney: Boolean get() = fields["moves_money"] == true
    val role: String? get() = fields["role"] as? String
    val expiresMinutes: Long get() = (fields["expires_minutes"] as? Number)?.toLong() ?: 0L

    @Suppress("UNCHECKED_CAST")
    val checkers: List<String> get() = (fields["checkers"] as? List<Any?>).orEmpty().filterIsInstance<String>()

    @Suppress("UNCHECKED_CAST")
    val modules: List<String> get() = (fields["modules"] as? List<Any?>).orEmpty().filterIsInstance<String>()

    @Suppress("UNCHECKED_CAST")
    val problems: List<String> get() = (fields["problems"] as? List<Any?>).orEmpty().filterIsInstance<String>()

    companion object {
        fun deny(reason: String) = Decision(false, reason)
    }
}

interface Policy {
    fun decide(user: PolicyUser, request: Map<String, Any?>): Decision

    fun view(user: PolicyUser, permission: String) = decide(user, mapOf("kind" to "view", "permission" to permission))

    fun act(user: PolicyUser, action: String, targetUser: String? = null) =
        decide(user, mapOf("kind" to "act", "action" to action, "target_user" to targetUser))

    fun approve(user: PolicyUser, action: String, maker: String, targetUser: String? = null) =
        decide(user, mapOf("kind" to "approve", "action" to action, "maker" to maker, "target_user" to targetUser))

    fun menu(user: PolicyUser) = decide(user, mapOf("kind" to "menu"))
}

/**
 * The OPA sidecar (ADR-0026): `POST /v1/data/facepal/dashboard/decision`. Fails closed: when OPA
 * does not answer, answers late, or answers anything but a decision object, the request is
 * refused with POLICY_UNAVAILABLE.
 */
class OpaPolicy(url: String, private val timeout: Duration) : Policy {
    private val endpoint = URI.create(url.trimEnd('/') + "/v1/data/facepal/dashboard/decision")
    private val http = HttpClient.newBuilder().connectTimeout(timeout).build()
    private val log = LoggerFactory.getLogger(OpaPolicy::class.java)

    override fun decide(user: PolicyUser, request: Map<String, Any?>): Decision {
        val input =
            mapOf(
                "input" to
                    mapOf(
                        "user" to mapOf("id" to user.id, "roles" to user.roles, "elevated" to user.elevated),
                        "custom_roles" to user.customRoles,
                        "request" to request.filterValues { it != null },
                    ),
            )
        return try {
            val response =
                http.send(
                    HttpRequest
                        .newBuilder(endpoint)
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(input)))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            if (response.statusCode() != 200) return unavailable("status ${response.statusCode()}")
            @Suppress("UNCHECKED_CAST")
            val result = JSONObjectUtils.parse(response.body())["result"] as? Map<String, Any?> ?: return unavailable("no result")
            when (result["allow"]) {
                true -> Decision(true, null, result)
                false -> Decision(false, result["reason"] as? String ?: "NOT_PERMITTED", result)
                else -> unavailable("no allow field")
            }
        } catch (e: Exception) {
            unavailable(e.javaClass.simpleName)
        }
    }

    private fun unavailable(why: String): Decision {
        log.warn("policy refused by default: OPA {}", why)
        return Decision.deny("POLICY_UNAVAILABLE")
    }
}
