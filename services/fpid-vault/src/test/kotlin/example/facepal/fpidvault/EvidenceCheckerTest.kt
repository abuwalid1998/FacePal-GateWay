package example.facepal.fpidvault

import example.facepal.fpidvault.enrolment.HttpEvidenceChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient

/** The trust engine refuses any POST without an Idempotency-Key, so the client must always send one. */
class EvidenceCheckerTest {
    private fun checker(vararg keys: (String) -> Unit): HttpEvidenceChecker {
        val builder = RestClient.builder().baseUrl("http://trust-engine")
        val server = MockRestServiceServer.bindTo(builder).build()
        keys.forEach { seen ->
            server
                .expect(requestTo("http://trust-engine/internal/v1/evidence-checks"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", org.hamcrest.Matchers.notNullValue(String::class.java)))
                .andExpect { seen(it.headers.getFirst("Idempotency-Key")!!) }
                .andRespond(withSuccess("""{"result":"ACCEPTED"}""", MediaType.APPLICATION_JSON))
        }
        return HttpEvidenceChecker(builder.build())
    }

    @Test
    fun `every check carries an idempotency key that names the evidence and nothing else`() {
        val keys = mutableListOf<String>()
        val c = checker({ keys += it }, { keys += it }, { keys += it })
        assertTrue(c.check("sbkb", "evidence-a").accepted)
        c.check("sbkb", "evidence-a")
        c.check("sbkb", "evidence-b")
        assertEquals(keys[0], keys[1], "the same check repeated is the same request")
        assertTrue(keys[0] != keys[2], "different evidence is a different request")
        assertTrue(keys.none { it.contains("evidence") || it.contains("sbkb") }, "the key must not carry the evidence itself")
    }
}
