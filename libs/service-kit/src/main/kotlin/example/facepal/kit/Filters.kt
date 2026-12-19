package example.facepal.kit

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpStatus
import org.springframework.web.filter.OncePerRequestFilter
import java.security.SecureRandom

/** Request limits every service shares (stage W, W.4): `facepal.http.*`. */
@ConfigurationProperties("facepal.http")
data class HttpLimits(
    /** The largest body read (ASVS 12.1.1); a reconciliation part is 1 MiB, everything else far smaller. */
    val maxBodyBytes: Long = 2L * 1024 * 1024,
    /** Path prefixes that stream a file to disk under their own limit and are left to it. */
    val streamedPaths: List<String> = emptyList(),
)

/** A body ran over [HttpLimits.maxBodyBytes] while it was read. */
class PayloadTooLarge : java.io.IOException("the request body is over the limit")

/**
 * The outermost guard of every service (stage W findings W4-01 and W4-02): every answer says
 * X-Content-Type-Options: nosniff (ASVS 14.4.4); a body whose Content-Length is over the limit is
 * refused with 413 before anything reads it, and a body without a length stops at the limit
 * (ASVS 12.1.1).
 */
class HardeningFilter(private val mapper: ObjectMapper, private val limits: HttpLimits) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        response.setHeader("X-Content-Type-Options", "nosniff")
        if (limits.streamedPaths.any { request.requestURI.startsWith(it) }) {
            chain.doFilter(request, response)
            return
        }
        if (request.contentLengthLong > limits.maxBodyBytes) {
            val body = ProblemHandler.problem(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "the request body is over the limit").body
            response.status = HttpStatus.PAYLOAD_TOO_LARGE.value()
            response.contentType = "application/problem+json"
            response.setHeader("Connection", "close") // the rest of the body is never read
            mapper.writeValue(response.outputStream, body)
            return
        }
        chain.doFilter(LimitedRequest(request, limits.maxBodyBytes), response)
    }

    private class LimitedRequest(request: HttpServletRequest, private val limit: Long) : HttpServletRequestWrapper(request) {
        private val stream by lazy { LimitedStream(request.inputStream, limit) }

        override fun getInputStream(): ServletInputStream = stream

        override fun getReader() = java.io.BufferedReader(java.io.InputStreamReader(stream, characterEncoding ?: "UTF-8"))
    }

    private class LimitedStream(private val inner: ServletInputStream, private val limit: Long) : ServletInputStream() {
        private var read = 0L

        private fun count(n: Int): Int {
            if (n > 0) read += n
            if (read > limit) throw PayloadTooLarge()
            return n
        }

        override fun read(): Int = inner.read().also { if (it >= 0) count(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = count(inner.read(b, off, len))

        override fun isFinished() = inner.isFinished

        override fun isReady() = inner.isReady

        override fun setReadListener(listener: ReadListener) = inner.setReadListener(listener)
    }
}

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
