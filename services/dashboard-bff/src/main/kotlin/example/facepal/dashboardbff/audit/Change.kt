package example.facepal.dashboardbff.audit

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * What a change set (AD-05, ADR-0071): only the values that differ, before and after. Values are
 * settings, codes, amounts and IDs; free text and customer data are never passed here.
 */
data class Change(val before: Map<String, Any?>?, val after: Map<String, Any?>?) {
    /** `{"before":{...},"after":{...}}`; a very long one keeps its SHA-256, and its owner keeps the values. */
    fun json(): String? {
        val was = before.orEmpty()
        val now = after.orEmpty()
        val differ = (was.keys + now.keys).filter { was[it] != now[it] }
        if (differ.isEmpty()) return null
        fun part(m: Map<String, Any?>) = differ.filter { m[it] != null }.sorted().associateWithTo(linkedMapOf()) { m[it] }
        val parts = linkedMapOf<String, Any?>("before" to part(was), "after" to part(now)).filterValues { (it as Map<*, *>).isNotEmpty() }
        val text = JSONObjectUtils.toJSONString(parts)
        return if (text.length <= MAX) text else JSONObjectUtils.toJSONString(mapOf("changed" to differ.sorted(), "sha256" to sha256(text)))
    }

    companion object {
        /** Keeps a syslog message within the 8,192 bytes every RFC 5425 receiver should take, short of escaping. */
        const val MAX = 4000
    }
}

/**
 * The address the signed-in person's request came from. Only the edge reaches this service (its
 * network policy), and Envoy adds the peer it saw as the last entry of X-Forwarded-For; what a
 * client wrote before that is ignored.
 */
object ClientIp {
    private val ADDRESS = Regex("^[0-9A-Fa-f:.]{2,45}$")

    fun current(): String? {
        val r = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return null
        val seen = r.getHeaders("X-Forwarded-For").toList().lastOrNull()?.substringAfterLast(',')?.trim()
        return listOf(seen, r.remoteAddr).firstOrNull { it != null && ADDRESS.matches(it) }
    }
}
