package example.facepal.dashboardbff.admin

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.DashboardProperties
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant

/** Keycloak did not answer, or answered with a server error: worth trying again later. */
class KeycloakUnavailable(message: String) : RuntimeException(message)

/**
 * What the BFF may do in the bank's realm (ADR-0031): read a user's groups, add or remove a
 * membership of a `dashboard-<role>` group, and end the user's Keycloak sessions. Nothing else:
 * the client's service account holds only view-users, manage-users and query-groups.
 */
interface KeycloakAdmin {
    /** The names of the groups [userId] belongs to; null when there is no such user. */
    fun groups(userId: String): List<String>?

    /** The group's ID, or null when the realm has no group of that name. */
    fun groupId(name: String): String?

    fun join(userId: String, groupId: String)

    fun leave(userId: String, groupId: String)

    /** Ends the user's Keycloak sessions, so their next sign-in carries the new roles. */
    fun logout(userId: String)
}

/**
 * The Keycloak admin REST API with OAuth 2.0 client credentials (client `dashboard-bff-admin`,
 * secret rendered by the Vault agent). The token is kept until 30 seconds before it expires.
 */
class HttpKeycloakAdmin(private val p: DashboardProperties.KeycloakAdmin, private val clock: Clock) : KeycloakAdmin {
    private val http = HttpClient.newBuilder().connectTimeout(p.timeout).build()
    private val realmUrl = p.url.trimEnd('/') + "/admin/realms/" + p.realm

    @Volatile private var token: Pair<String, Instant>? = null

    override fun groups(userId: String): List<String>? {
        val r = call("GET", "/users/${path(userId)}/groups?briefRepresentation=true&max=200")
        if (r.statusCode() == 404) return null
        expect(r, 200)
        return JSONArrayUtils.parse(r.body()).mapNotNull { (it as? Map<*, *>)?.get("name") as? String }
    }

    override fun groupId(name: String): String? {
        val q = URLEncoder.encode(name, Charsets.UTF_8)
        val r = call("GET", "/groups?search=$q&exact=true&briefRepresentation=true")
        expect(r, 200)
        // `search` also matches subgroups; only a top-level group of exactly this name counts.
        return JSONArrayUtils.parse(r.body()).mapNotNull { it as? Map<*, *> }.firstOrNull { it["name"] == name }?.get("id") as? String
    }

    override fun join(userId: String, groupId: String) = expect(call("PUT", "/users/${path(userId)}/groups/${path(groupId)}"), 204)

    override fun leave(userId: String, groupId: String) {
        val r = call("DELETE", "/users/${path(userId)}/groups/${path(groupId)}")
        if (r.statusCode() != 404) expect(r, 204) // already out of the group: nothing to do
    }

    override fun logout(userId: String) = expect(call("POST", "/users/${path(userId)}/logout"), 204)

    private fun call(method: String, rel: String): HttpResponse<String> {
        val bearer = bearer()
        val request =
            HttpRequest.newBuilder(URI.create(realmUrl + rel))
                .timeout(p.timeout)
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build()
        val r =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: java.io.IOException) {
                throw KeycloakUnavailable("Keycloak did not answer")
            }
        if (r.statusCode() == 401) token = null
        return r
    }

    private fun expect(r: HttpResponse<String>, status: Int) {
        if (r.statusCode() != status) throw KeycloakUnavailable("Keycloak answered ${r.statusCode()}")
    }

    private fun bearer(): String {
        val now = clock.instant()
        token?.let { (t, until) -> if (now.isBefore(until)) return t }
        val form =
            mapOf(
                "grant_type" to "client_credentials",
                "client_id" to p.clientId,
                "client_secret" to File(p.clientSecretFile).readText().trim(),
            ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
        val r =
            try {
                http.send(
                    HttpRequest.newBuilder(URI.create(p.tokenUrl)).timeout(p.timeout)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            } catch (e: java.io.IOException) {
                throw KeycloakUnavailable("Keycloak token endpoint did not answer")
            }
        if (r.statusCode() != 200) throw KeycloakUnavailable("Keycloak token endpoint answered ${r.statusCode()}")
        val json = JSONObjectUtils.parse(r.body())
        val t = json["access_token"] as? String ?: throw KeycloakUnavailable("no access token")
        val lifetime = (json["expires_in"] as? Number)?.toLong() ?: 60L
        token = t to now.plusSeconds((lifetime - 30).coerceAtLeast(1))
        return t
    }

    private fun path(segment: String): String {
        require(SEGMENT.matches(segment)) { "not an ID" }
        return segment
    }

    companion object {
        private val SEGMENT = Regex("^[A-Za-z0-9-]{1,64}$")
    }
}
