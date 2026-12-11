package example.facepal.dashboardbff.reads

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/**
 * LM-01: the live monitor's stream. The policy decides first (journey.view), then gateway-v1
 * `streamEvents` is opened and relayed frame by frame, each event rebuilt from an allow-list:
 * no trace context, terminal, request or end-to-end IDs reach the browser. The gateway ends
 * each stream after a while; the browser's EventSource reconnects with Last-Event-ID, and the
 * session and the policy are checked again.
 */
@Component
class Events(private val policy: Policy, private val customRoles: CustomRoles, private val gateway: GatewayClient) {
    fun open(s: Session, lastEventId: String?): InputStream {
        val d = policy.view(customRoles.user(s), "journey.view")
        if (!d.allow) {
            val status = if (d.reason == "POLICY_UNAVAILABLE") HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.FORBIDDEN
            throw ApiProblem(status, d.reason ?: "NOT_PERMITTED", "Not permitted")
        }
        val r = gateway.stream(lastEventId?.takeIf { EVENT_ID.matches(it) })
        return r.body
            ?: throw ApiProblem(HttpStatus.BAD_GATEWAY, "GATEWAY_UNAVAILABLE", UNAVAILABLE)
    }

    fun relay(upstream: InputStream, out: OutputStream) {
        upstream.bufferedReader().use { reader ->
            var id: String? = null
            var event: String? = null
            val data = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: break
                when {
                    line.isEmpty() -> {
                        frame(id, event, data.toString())?.let {
                            out.write(it.toByteArray())
                            out.flush()
                        }
                        id = null
                        event = null
                        data.setLength(0)
                    }
                    line.startsWith(":") -> {
                        out.write(": keep-alive\n\n".toByteArray())
                        out.flush()
                    }
                    line.startsWith("retry:") -> retry(line)?.let { out.write(it.toByteArray()) }
                    line.startsWith("id:") -> id = line.removePrefix("id:").trim()
                    line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                }
            }
        }
    }

    private fun retry(line: String): String? = line.removePrefix("retry:").trim().toIntOrNull()?.let { "retry: $it\n\n" }

    private fun frame(id: String?, event: String?, data: String): String? {
        if (event == "reset") return "event: reset\ndata: {}\n\n"
        if (id == null || event == null || !EVENT_ID.matches(id) || !TYPE.matches(event)) return null
        val json = runCatching { JSONObjectUtils.parse(data) }.getOrNull() ?: return null
        val kept = LinkedHashMap<String, Any?>()
        kept["id"] = id
        kept["type"] = event
        for (k in FIELDS) json[k]?.let { if (it is String && it.length <= 64) kept[k] = it }
        kept["occurred_at"] =
            when (val at = json["occurred_at"]) {
                is Number -> Instant.ofEpochMilli(at.toLong()).toString()
                is String -> runCatching { Instant.parse(at).toString() }.getOrNull()
                else -> null
            } ?: return null
        // Unnamed frames: the browser's EventSource hears every type through one "message" listener.
        return "id: $id\ndata: ${JSONObjectUtils.toJSONString(kept)}\n\n"
    }

    companion object {
        private const val UNAVAILABLE = "the live stream is unavailable; it reconnects on its own"
        private val EVENT_ID = Regex("^[A-Za-z0-9_.:-]{1,80}$")
        private val TYPE = Regex("^[a-z0-9_.]{1,64}$")

        /** What the live view shows (BRD LM-01, LM-02, AN-09): no customer, device or trace data. */
        private val FIELDS = listOf("payment_id", "station", "status", "amount", "currency", "merchant_id", "reason_code")
    }
}
