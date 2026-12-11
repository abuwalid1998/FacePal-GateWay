package example.facepal.reconciliation

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/**
 * The connector's way in (ADR-0035): payment-v1 reconciliation files, announced, sent in parts
 * and completed. Parts are 256 bytes here so a small file has several.
 */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "reconciliation.cell=cell-01",
        "reconciliation.part-size=256",
        "reconciliation.max-file-bytes=4096",
    ],
)
@AutoConfigureMockMvc
@Import(UploadsTest.Fakes::class)
class UploadsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val engine: FakeEngine,
    @Autowired val runner: Runner,
    @Autowired val jdbc: JdbcClient,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "reconciliation_uploads_test")
            registry.add("reconciliation.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
        }

        fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun fakeEngine() = FakeEngine()
    }

    private var n = 0

    /** A day's files for Sandbox Bank B: [count] credited payments in both. */
    private fun files(day: String, count: Int): Pair<ByteArray, ByteArray> {
        val ib = StringBuilder(Parsers.IBURAQ_HEADER).append('\n')
        val bk = StringBuilder(Parsers.BANK_HEADER).append('\n')
        repeat(count) {
            val e = "FPL" + day.replace("-", "") + "%016d".format(++n)
            val settled = Instant.parse("${day}T09:00:00Z")
            engine.records[e] = FakeEngine.Rec("payment", "pay_" + e.takeLast(8), e, "12.00", "ILS", "CREDITED", settled)
            ib.append("$e,TX$e,SBKBPS22,SBKAPS22,12.00,ILS,ACSC,,${day}T09:00:01Z\n")
            bk.append("$e,12.00,ILS,BOOKED,${day}T09:00:01Z\n")
        }
        return ib.toString().toByteArray() to bk.toString().toByteArray()
    }

    private fun create(
        body: Map<String, Any>,
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
        caller: String = "mtls",
    ): ResultActionsDsl = mvc.post("/v1/reconciliation-files") {
        header("X-FacePal-Tenant", tenant)
        header("X-FacePal-Caller", caller)
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(body)
    }

    private fun json(r: ResultActionsDsl): Map<String, Any?> = mapper.readValue(r.andReturn().response.contentAsString)

    private fun announce(day: String, source: String, file: ByteArray, sha: String = hex(sha(file))): Map<String, Any?> {
        val r = create(mapOf("business_date" to day, "source" to source, "size" to file.size, "sha256" to sha))
        return json(r.andExpect { status { isCreated() } })
    }

    private fun part(id: Any?, number: Int, bytes: ByteArray, digest: ByteArray = sha(bytes), tenant: String = "sbkb"): ResultActionsDsl =
        mvc.put("/v1/reconciliation-files/$id/parts/$number") {
            header("X-FacePal-Tenant", tenant)
            header("X-FacePal-Caller", "mtls")
            header("Idempotency-Key", "rcp-$id-$number-${UUID.randomUUID()}")
            header("Content-Digest", "sha-256=:" + Base64.getEncoder().encodeToString(digest) + ":")
            contentType = MediaType.APPLICATION_OCTET_STREAM
            content = bytes
        }

    private fun complete(id: Any?, tenant: String = "sbkb"): ResultActionsDsl = mvc.post("/v1/reconciliation-files/$id/completion") {
        header("X-FacePal-Tenant", tenant)
        header("X-FacePal-Caller", "mtls")
        header("Idempotency-Key", "rcc-$id")
    }

    private fun sendParts(id: Any?, parts: Iterable<IndexedValue<ByteArray>>) {
        for ((i, c) in parts) part(id, i + 1, c).andExpect { status { isNoContent() } }
    }

    private fun chunks(file: ByteArray): List<ByteArray> = file.toList().chunked(256).map { it.toByteArray() }

    private fun send(day: String, source: String, file: ByteArray): Map<String, Any?> {
        val up = announce(day, source, file)
        sendParts(up["file_id"], chunks(file).withIndex().reversed())
        return json(complete(up["file_id"]).andExpect { status { isOk() } })
    }

    private fun problem(r: ResultActionsDsl, status: Int, code: String) {
        r.andExpect {
            status { isEqualTo(status) }
            jsonPath("$.code") { value(code) }
        }
    }

    @Test
    fun `both files arrive in parts, out of order, and the day is reconciled`() {
        val (ib, bk) = files("2026-11-02", 6)
        val up = announce("2026-11-02", "iburaq", ib)
        assertEquals(256, up["part_size"])
        assertEquals((ib.size + 255) / 256, up["parts"])
        assertEquals("UPLOADING", up["status"])
        assertTrue((up["file_id"] as String).matches(Regex("^rcf_[0-9A-HJKMNP-TV-Z]{26}$")))

        val loaded = send("2026-11-02", "bank", bk)
        assertEquals("LOADED", loaded["status"])
        assertEquals(6, loaded["rows"])
        assertEquals(6, loaded["kept"])
        assertTrue(runner.findByDate("sbkb", LocalDate.parse("2026-11-02")) == null, "a run waits for both files")

        val parts = chunks(ib)
        sendParts(up["file_id"], parts.withIndex().shuffled())
        part(up["file_id"], 1, parts[0]).andExpect { status { isNoContent() } } // the same bytes again
        val done = json(complete(up["file_id"]).andExpect { status { isOk() } })
        assertEquals("LOADED", done["status"])
        assertEquals(up["file_id"], done["file_id"])
        assertEquals(6, done["kept"])
        complete(up["file_id"]).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("LOADED") }
        }
        assertEquals(
            0,
            jdbc.sql(
                "SELECT count(*) FROM recon_upload_parts WHERE upload_id = :id",
            ).param("id", up["file_id"]).query(Int::class.java).single(),
            "parts are deleted once loaded",
        )

        val deadline = System.currentTimeMillis() + 60_000
        while (runner.findByDate("sbkb", LocalDate.parse("2026-11-02"))?.status.let { it == null || it == "RUNNING" }) {
            check(System.currentTimeMillis() < deadline) { "the run did not finish" }
            Thread.sleep(50)
        }
        assertEquals("MATCHED", runner.findByDate("sbkb", LocalDate.parse("2026-11-02"))!!.status)
    }

    @Test
    fun `a repeat announcement gives the same file, another body under the same key is refused`() {
        val (ib, _) = files("2026-11-03", 2)
        val body = mapOf("business_date" to "2026-11-03", "source" to "iburaq", "size" to ib.size, "sha256" to hex(sha(ib)))
        val first = json(create(body, key = "rcf-k1").andExpect { status { isCreated() } })
        create(body, key = "rcf-k1").andExpect {
            status { isOk() }
            jsonPath("$.file_id") { value(first["file_id"]) }
        }
        problem(create(body + ("size" to ib.size + 1), key = "rcf-k1"), 409, "IDEMPOTENCY_KEY_REUSED")
    }

    @Test
    fun `refusals, each before anything is kept`() {
        val (ib, _) = files("2026-11-04", 4)
        val good = mapOf("business_date" to "2026-11-04", "source" to "iburaq", "size" to ib.size, "sha256" to hex(sha(ib)))
        problem(create(good, caller = "oauth"), 403, "CALLER_NOT_ALLOWED")
        problem(create(good + ("source" to "ledger")), 400, "INVALID_REQUEST")
        problem(create(good + ("business_date" to "11/04/2026")), 400, "INVALID_REQUEST")
        problem(create(good + ("sha256" to "ABC")), 400, "INVALID_REQUEST")
        problem(create(good + ("size" to 4097)), 413, "FILE_TOO_LARGE")
        problem(create(good + ("face_image" to "x")), 400, "INVALID_REQUEST")
        problem(create(good, tenant = "sbkc"), 404, "TENANT_NOT_FOUND")

        val up = announce("2026-11-04", "iburaq", ib)
        val id = up["file_id"]
        val parts = chunks(ib)
        problem(part(id, 1, parts[0].copyOf(100)), 400, "PART_SIZE_WRONG")
        problem(part(id, 1, parts[0], digest = sha(parts[1])), 400, "DIGEST_MISMATCH")
        problem(part(id, parts.size + 1, parts[0]), 404, "PART_NOT_FOUND")
        problem(part(id, 1, parts[0], tenant = "sbka"), 404, "FILE_NOT_FOUND")
        part(id, 1, parts[0]).andExpect { status { isNoContent() } }
        val other = parts[0].copyOf().also { it[it.size - 1] = 'x'.code.toByte() }
        problem(part(id, 1, other), 409, "PART_CONFLICT")
        problem(complete(id), 409, "PARTS_MISSING")
        problem(complete(id, tenant = "sbka"), 404, "FILE_NOT_FOUND")

        // Announced with one digest, sent another file of the same size: nothing is loaded.
        val wrong = announce("2026-11-04", "bank", ib, sha = hex(sha("another".toByteArray())))
        sendParts(wrong["file_id"], chunks(ib).withIndex())
        problem(complete(wrong["file_id"]), 422, "FILE_DIGEST_MISMATCH")

        // A bad line refuses the whole file, by line number.
        val bad = (String(ib) + "FPLBAD,TX1,SBKBPS22,SBKAPS22,1.5,ILS,ACSC,,2026-11-04T09:00:00Z\n").toByteArray()
        val b = announce("2026-11-04", "iburaq", bad)
        sendParts(b["file_id"], chunks(bad).withIndex())
        complete(b["file_id"]).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_FILE") }
            jsonPath("$.detail") { value(org.hamcrest.Matchers.startsWith("line 6")) }
        }
        assertEquals(
            0,
            jdbc.sql(
                "SELECT count(*) FROM recon_files WHERE tenant_id = 'sbkb' AND business_date = DATE '2026-11-04'",
            ).query(Int::class.java).single(),
        )
    }
}
