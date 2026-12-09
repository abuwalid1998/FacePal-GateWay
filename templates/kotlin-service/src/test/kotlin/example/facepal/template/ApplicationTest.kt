package example.facepal.template

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post

@SpringBootTest
@AutoConfigureMockMvc
class ApplicationTest(@Autowired val mvc: MockMvc) {
    @Test
    fun `says hello`() {
        mvc.get("/v1/hello").andExpect {
            status { isOk() }
            jsonPath("$.service") { value("kotlin-service") }
        }
    }

    @Test
    fun `health and readiness probes are up`() {
        mvc.get("/actuator/health/readiness").andExpect { status { isOk() } }
        mvc.get("/actuator/health/liveness").andExpect { status { isOk() } }
    }

    @Test
    fun `echo is idempotent`() {
        repeat(2) {
            mvc
                .post("/v1/echo") {
                    header("Idempotency-Key", "same-key")
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"message":"hi"}"""
                }.andExpect { jsonPath("$.sequence") { value(1) } }
        }
    }
}
