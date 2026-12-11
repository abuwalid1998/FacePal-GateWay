package example.facepal.dashboardbff.auth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import example.facepal.dashboardbff.DashboardProperties
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.Date

/** Who signed in, from a verified ID token. Roles are the realm roles; the policy decides what they mean. */
data class Identity(val userId: String, val displayName: String?, val roles: List<String>, val elevated: Boolean = false)

/**
 * OpenID Connect code flow with PKCE (S256) against the bank's Keycloak realm (ADR-0026). The ID
 * token is checked for signature (the realm's JWKS), issuer, audience, expiry, nonce and a second
 * factor in `amr`; a token without one is refused with MFA_REQUIRED, whatever the realm says.
 */
class OidcClient(private val p: DashboardProperties.Oidc, private val redirectUri: String, private val clock: Clock) {
    private val http = HttpClient.newBuilder().connectTimeout(p.timeout).build()

    private val processor by lazy {
        val keys = JWKSourceBuilder.create<SecurityContext>(URI.create(p.jwksUri).toURL()).retrying(true).build()
        DefaultJWTProcessor<SecurityContext>().apply {
            jwsKeySelector = JWSVerificationKeySelector(setOf(JWSAlgorithm.RS256, JWSAlgorithm.ES256, JWSAlgorithm.PS256), keys)
            jwtClaimsSetVerifier =
                object : DefaultJWTClaimsVerifier<SecurityContext>(
                    setOf(p.clientId),
                    JWTClaimsSet.Builder().issuer(p.issuer).build(),
                    setOf("sub", "exp", "iat", "nonce"),
                    null,
                ) {
                    override fun currentTime(): Date = Date.from(clock.instant())
                }
        }
    }

    fun authorizeUrl(state: String, nonce: String, verifier: String): String {
        val q =
            linkedMapOf(
                "response_type" to "code",
                "client_id" to p.clientId,
                "redirect_uri" to redirectUri,
                "scope" to "openid",
                "state" to state,
                "nonce" to nonce,
                "code_challenge" to challenge(verifier),
                "code_challenge_method" to "S256",
            )
        return p.authorizationEndpoint + "?" + q.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
    }

    /** Exchanges the code and returns the verified identity. */
    fun signIn(code: String, verifier: String, nonce: String): Identity {
        val form =
            mapOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to redirectUri,
                "client_id" to p.clientId,
                "client_secret" to File(p.clientSecretFile).readText().trim(),
                "code_verifier" to verifier,
            ).entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        val response =
            try {
                http.send(
                    HttpRequest
                        .newBuilder(URI.create(p.tokenEndpoint))
                        .timeout(p.timeout)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            } catch (e: java.io.IOException) {
                throw ApiProblem(HttpStatus.BAD_GATEWAY, "IDP_UNAVAILABLE", "the identity provider did not answer")
            }
        // The provider's error text is not passed on: it can echo the request.
        if (response.statusCode() != 200) throw ApiProblem(HttpStatus.UNAUTHORIZED, "SIGN_IN_FAILED", "the code was not accepted")
        val idToken =
            runCatching { JSONObjectUtils.parse(response.body())["id_token"] as? String }.getOrNull()
                ?: throw ApiProblem(HttpStatus.UNAUTHORIZED, "SIGN_IN_FAILED", "no ID token")
        return verify(idToken, nonce)
    }

    fun verify(idToken: String, nonce: String): Identity {
        val claims =
            try {
                processor.process(idToken, null)
            } catch (e: Exception) {
                when (e) {
                    is BadJOSEException, is JOSEException, is java.text.ParseException ->
                        throw ApiProblem(HttpStatus.UNAUTHORIZED, "ID_TOKEN_INVALID", "the ID token was not accepted")
                    else -> throw e
                }
            }
        if (!constantTimeEquals(claims.getStringClaim("nonce"), nonce)) {
            throw ApiProblem(HttpStatus.UNAUTHORIZED, "ID_TOKEN_INVALID", "nonce does not match")
        }
        val amr = runCatching { claims.getStringListClaim("amr") }.getOrNull().orEmpty()
        if (amr.none { it in p.mfaMethods }) throw ApiProblem(HttpStatus.FORBIDDEN, "MFA_REQUIRED", "sign in with a second factor")
        @Suppress("UNCHECKED_CAST")
        val realmRoles = ((claims.getJSONObjectClaim("realm_access") ?: emptyMap<String, Any>())["roles"] as? List<Any?>).orEmpty()
        val roles = realmRoles.filterIsInstance<String>().filter { ROLE.matches(it) }.distinct().sorted()
        val name = claims.getStringClaim("name") ?: claims.getStringClaim("preferred_username")
        // The write-off checker's "elevated" flag (BRD approval rules): a user attribute in the
        // realm, mapped to this claim; nothing else sets it.
        val elevated = claims.getClaim("dashboard_elevated") == true
        return Identity(claims.subject, name?.take(120), roles, elevated)
    }

    companion object {
        /** Dashboard roles are upper case: the eleven codes or a bank's clone such as OPS-NIGHT. */
        val ROLE = Regex("^[A-Z][A-Z0-9-]{1,39}$")
        private val random = SecureRandom()

        fun randomToken(bytes: Int = 32): String = ByteArray(bytes).also {
            random.nextBytes(it)
        }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

        fun challenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )

        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        fun constantTimeEquals(a: String?, b: String?): Boolean =
            a != null && b != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

        private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    }
}
