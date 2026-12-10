package example.facepal.pos

import java.net.URI

/**
 * The till checks the link it is about to present: https, a FacePal link host for this
 * environment, the path of the request it just created, and a compact JWS. It cannot check the
 * signature (the phone does, against FacePal's JWKS), but it will not present a link to anywhere
 * else even if the API answer were tampered with.
 */
class LinkCheck(private val hosts: Set<String>) {
    fun ok(link: String, requestId: String): Boolean {
        val u = runCatching { URI(link) }.getOrNull() ?: return false
        if (u.scheme != "https" || u.host !in hosts || u.port != -1 || u.rawUserInfo != null || u.rawFragment != null) return false
        if (u.rawPath != "/r/$requestId") return false
        val q = u.rawQuery ?: return false
        if (!q.startsWith("sig=") || q.contains('&')) return false
        return JWS.matches(q.removePrefix("sig="))
    }

    companion object {
        private val JWS = Regex("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$")
        val SANDBOX = setOf("pay.sandbox.facepal.example")
        val PRODUCTION = setOf("pay.facepal.example")
    }
}
