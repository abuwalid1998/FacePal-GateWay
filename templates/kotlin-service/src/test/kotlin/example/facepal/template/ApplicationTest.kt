package example.facepal.template

import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post

@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
class ApplicationTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun db(r: DynamicPropertyRegistry) = LocalPostgres.register(r, "kotlin_service_test")
    }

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
    fun `migrations ran and the outbox exists`() {
        assertEquals(0L, jdbc.sql("SELECT count(*) FROM outbox").query(Long::class.java).single())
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
