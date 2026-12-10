package example.facepal.paymentrequest

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.jwk.JWKSet
import example.facepal.crypto.StrictJws
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File

/** The service as deployed: the link key lives in a PKCS#11 token (SoftHSM, created by the test task). */
@SpringBootTest(
    properties = ["management.server.port=", "management.tracing.enabled=false", "payment-request.signing.allow-key-creation=true"],
)
@AutoConfigureMockMvc
class Pkcs11WiringTest(@Autowired val mvc: MockMvc) {
    companion object {
        private val dir = System.getenv("FACEPAL_TEST_SOFTHSM_DIR")?.let(::File)

        @JvmStatic
        @BeforeAll
        fun token() = assumeTrue(dir != null && File(dir, "pin").exists(), "SoftHSM not installed")

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "payment_request_pkcs11_test")
            r.add("payment-request.merchants-file") {
                File(System.getProperty("facepal.root") ?: "../..", "sim/seed/data/merchants.yaml").path
            }
            r.add("payment-request.tenants-dir") { File(System.getProperty("facepal.root") ?: "../..", "tenants").path }
            if (dir != null && File(dir, "pin").exists()) {
                r.add("payment-request.signing.library") { File(dir, "library").readText() }
                r.add("payment-request.signing.pin-file") { File(dir, "pin").path }
                r.add("payment-request.signing.slot") { File(dir, "slot").readText() }
            }
        }
    }

    @Test
    fun `links are signed by the token's key and verify with the published JWKS`() {
        val created =
            mvc
                .post("/v1/payment-requests") {
                    header("X-FacePal-Tenant", "sbka")
                    header("Idempotency-Key", "hsm-1")
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"merchant_id":"mer_001","terminal_id":"term_001_02","amount":"12.00","currency":"ILS"}"""
                }.andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        val jwks = mvc.get("/.well-known/jwks.json").andReturn().response.contentAsString
        val key = JWKSet.parse(jwks).keys.single().toECKey()
        assertEquals("link-key-1", key.keyID)
        val link = StrictJws.parse(ObjectMapper().readTree(created)["link"]["jws"].asText(), "facepal-link+jws")
        assertTrue(link.isSignedBy(key.toECPublicKey()))
    }
}
