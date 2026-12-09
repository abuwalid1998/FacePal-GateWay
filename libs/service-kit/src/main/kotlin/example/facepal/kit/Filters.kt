package example.facepal.kit

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.web.filter.OncePerRequestFilter
import java.security.SecureRandom

/** Every POST, PUT and PATCH must carry an Idempotency-Key (CLAUDE.md, BRD conventions). */
class IdempotencyKeyFilter(private val mapper: ObjectMapper, private val exemptPrefixes: List<String> = listOf("/actuator")) :
    OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        request.method !in setOf("POST", "PUT", "PATCH") || exemptPrefixes.any { request.requestURI.startsWith(it) }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val key = request.getHeader(HEADER)
        if (key.isNullOrBlank() || key.length > 255) {
            val body = ProblemHandler.problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required").body
            response.status = 400
            response.contentType = "application/problem+json"
            mapper.writeValue(response.outputStream, body)
            return
        }
        chain.doFilter(request, response)
    }

    companion object {
        const val HEADER = "Idempotency-Key"
    }
}

/**
 * Carries the W3C trace context: reads `traceparent`, creates one when absent, puts the trace ID
 * in the logging context and echoes the header. The OpenTelemetry agent replaces the generated
 * IDs with real spans when it is attached (stage H).
 */
class TraceContextFilter : OncePerRequestFilter() {
    private val random = SecureRandom()

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val incoming = request.getHeader("traceparent")
        val traceparent = if (incoming != null && VALID.matches(incoming)) incoming else newTraceparent()
        val traceId = traceparent.split('-')[1]
        MDC.put("trace_id", traceId)
        TraceHolder.set(traceparent)
        response.setHeader("traceparent", traceparent)
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove("trace_id")
            TraceHolder.clear()
        }
    }

    private fun hex(bytes: Int): String {
        val b = ByteArray(bytes).also { random.nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun newTraceparent() = "00-${hex(16)}-${hex(8)}-01"

    companion object {
        private val VALID = Regex("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")
    }
}

/** The current request's traceparent, for outgoing calls and events. */
object TraceHolder {
    private val current = ThreadLocal<String?>()

    fun set(v: String) = current.set(v)

    fun get(): String? = current.get()

    fun clear() = current.remove()
}
