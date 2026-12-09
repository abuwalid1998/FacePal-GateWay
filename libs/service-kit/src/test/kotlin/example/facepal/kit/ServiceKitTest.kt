package example.facepal.kit

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@SpringBootApplication
class KitTestApp {
    @RestController
    class C {
        @PostMapping("/things")
        fun create() = mapOf("ok" to true)

        @GetMapping("/refuse")
        fun refuse(): Nothing = throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_ALLOWED", "no")
    }
}

@SpringBootTest(classes = [KitTestApp::class])
@AutoConfigureMockMvc
class ServiceKitTest(@Autowired val mvc: MockMvc) {
    @Test
    fun `a write without Idempotency-Key is refused with a problem`() {
        mvc.post("/things").andExpect {
            status { isBadRequest() }
            content { contentType("application/problem+json") }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REQUIRED") }
        }
    }

    @Test
    fun `a write with Idempotency-Key passes`() {
        mvc.post("/things") { header("Idempotency-Key", "k-1") }.andExpect { status { isOk() } }
    }

    @Test
    fun `api problems render as RFC 9457 with a FacePal code`() {
        mvc.get("/refuse").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("NOT_ALLOWED") }
            jsonPath("$.status") { value(403) }
        }
    }

    @Test
    fun `an unknown path or a wrong method is a client error, not an internal one`() {
        mvc.get("/no-such-thing").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        mvc.get("/things").andExpect {
            status { isMethodNotAllowed() }
            jsonPath("$.code") { value("METHOD_NOT_ALLOWED") }
        }
    }

    @Test
    fun `a traceparent is echoed, or created when absent`() {
        val tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        mvc.get("/refuse") { header("traceparent", tp) }.andExpect { header { string("traceparent", tp) } }
        mvc.get(
            "/refuse",
        ).andExpect { header { string("traceparent", org.hamcrest.Matchers.matchesPattern("00-[0-9a-f]{32}-[0-9a-f]{16}-01")) } }
    }
}
