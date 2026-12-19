package example.facepal.dashboardbff.web

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.DashboardProperties
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * NF-12 (ADR-0032): the same headers on every answer, pages and API alike. They come from
 * `security-headers.json`, which the dashboard's browser tests also serve, so a page that breaks
 * the Content Security Policy (an inline script or style, a third-party origin) fails there.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class SecurityHeaders : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        HEADERS.forEach { (k, v) -> response.setHeader(k, v) }
        // ASVS 8.2.1 (stage W finding W4-05): API answers carry customer and payment data and are
        // never kept by the browser, whatever the controller set. Pages and assets set their own.
        if (request.requestURI.startsWith("/api/")) response.setHeader("Cache-Control", "no-store")
        chain.doFilter(request, response)
    }

    companion object {
        val HEADERS: Map<String, String> =
            JSONObjectUtils.parse(
                SecurityHeaders::class.java.getResourceAsStream("/security-headers.json")!!.use { it.readAllBytes().decodeToString() },
            ).mapValues { it.value as String }
    }
}

/**
 * The built dashboard (web/dashboard/dist, `/app/static` in the image), from the same origin as
 * the API so the cookies stay `__Host-` and SameSite=Strict. `/assets/` files carry a content
 * hash in their names and are cached for a year; every other page path answers index.html,
 * never cached, and the browser's router takes it from there.
 */
@Configuration
class StaticSiteConfig(private val props: DashboardProperties) : WebMvcConfigurer {
    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        if (props.staticDir.isBlank()) return
        registry.addResourceHandler("/assets/**")
            .addResourceLocations("file:" + File(props.staticDir, "assets").absolutePath + "/")
            .setCacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable())
    }
}

@RestController
class StaticSite(private val props: DashboardProperties) {
    @GetMapping("/", "/{page:$PAGE}", "/{page:$PAGE}/**")
    fun page(request: HttpServletRequest): ResponseEntity<ByteArray> {
        val first = request.requestURI.trim('/').substringBefore('/')
        val index = props.staticDir.takeIf { it.isNotBlank() }?.let { File(it, "index.html") }
        if (first in NOT_PAGES || index == null || !index.isFile) return ResponseEntity.status(HttpStatus.NOT_FOUND).build()
        return ResponseEntity.ok()
            .contentType(MediaType.TEXT_HTML)
            .cacheControl(CacheControl.noCache())
            .body(index.readBytes())
    }

    companion object {
        /** The BFF's own paths: an unknown one is a 404, never the page. */
        private val NOT_PAGES = setOf("api", "auth", "assets", "actuator")

        /** A first path segment that is a page, not one of [NOT_PAGES] (those go to their own handlers). */
        const val PAGE = "(?!(?:api|auth|assets|actuator)$)[a-z][a-z-]*"
    }
}
