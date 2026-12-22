package example.facepal.dashboardbff

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** Notes and files on a payment (TX-07, ADR-0081). */
class PaymentNotesTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    @Autowired lateinit var jdbc: JdbcClient

    private val started = TestClock.now

    /** The database checks the 15 minutes by its own clock, so the test's clock starts there. */
    @BeforeEach
    fun together() {
        TestClock.now = Instant.now()
    }

    @AfterEach
    fun back() {
        TestClock.now = started
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    private fun Browser.note(payment: String, text: String, more: String = "", key: String = java.util.UUID.randomUUID().toString()) =
        post("/api/payments/$payment/notes", """{"text":"$text"$more}""", key)

    private fun id(json: String) = Regex("note_[0-9a-f]{24}").find(json)!!.value

    @Test
    fun `TX-07 a note is kept once with its time and author, seen by the roles that see the customer, and never logged`() {
        val csa = signIn("u_csa_tx07", "CSA")
        val first = csa.note("pay_n1", "Customer called; shop agrees", key = "k1").andExpect {
            status { isCreated() }
            jsonPath("$.author_id") { value("u_csa_tx07") }
            jsonPath("$.editable_until") { exists() }
        }.andReturn().response.contentAsString
        assertEquals(id(first), id(csa.note("pay_n1", "Customer called; shop agrees", key = "k1").andReturn().response.contentAsString))
        csa.note("pay_n1", "Another text", key = "k1").andExpect { jsonPath("$.code") { value("IDEMPOTENCY_CONFLICT") } }
        signIn("u_ops_tx07", "OPS").get("/api/payments/pay_n1/notes").andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].text") { value("Customer called; shop agrees") }
            jsonPath("$.items[0].editable_until") { doesNotExist() }
        }
        listOf("AUD", "VWR", "ENG", "EXE", "ADM").forEach {
            val b = signIn("u_${it.lowercase()}_tx07", it)
            b.get("/api/payments/pay_n1/notes").andExpect { status { isForbidden() } }
            b.note("pay_n1", "x").andExpect { status { isForbidden() } }
        }
        val entry = audit.recent("sbka", 50).first { it.event == "payment.note.added" && it.userId == "u_csa_tx07" }
        assertEquals("pay_n1:${id(first)}", entry.obj)
        assertFalse(audit.recent("sbka", 50).any { "shop agrees" in it.toString() })
    }

    @Test
    fun `TX-07 the author corrects a note for 15 minutes, nobody else does, and then it is fixed`() {
        val ops = signIn("u_ops_tx07e", "OPS")
        val n = id(ops.note("pay_n2", "Frist look").andReturn().response.contentAsString)
        val edit = "/api/payments/pay_n2/notes/$n/edit"
        signIn("u_sup_tx07e", "SUP").post(edit, """{"text":"mine"}""").andExpect { jsonPath("$.code") { value("NOT_THE_AUTHOR") } }
        TestClock.advance(Duration.ofMinutes(14))
        signIn("u_ops_tx07e", "OPS").post(edit, """{"text":"First look"}""").andExpect {
            jsonPath("$.text") { value("First look") }
            jsonPath("$.edited_at") { exists() }
        }
        signIn("u_ops_tx07e", "OPS").post(edit.replace("pay_n2", "pay_n1"), """{"text":"x"}""").andExpect { status { isNotFound() } }
        TestClock.advance(Duration.ofMinutes(1))
        signIn("u_ops_tx07e", "OPS").post(edit, """{"text":"Changed my mind"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOTE_FIXED") }
        }
        // The database holds the same rule for whoever holds its login.
        jdbc.sql(
            """
            INSERT INTO payment_notes (tenant_id, id, payment_id, author_id, text, request_hash, created_at)
            VALUES ('sbka', 'note_old', 'pay_n2', 'u', 'old', 'h', now() - INTERVAL '16 minutes'),
                   ('sbka', 'note_new', 'pay_n2', 'u', 'new', 'h', now() - INTERVAL '14 minutes')
            """.trimIndent(),
        ).update()
        jdbc.sql("UPDATE payment_notes SET text = 'newer' WHERE id = 'note_new'").update()
        listOf(
            "UPDATE payment_notes SET text = 'other' WHERE id = 'note_old'",
            "UPDATE payment_notes SET author_id = 'other' WHERE id = 'note_new'",
            "UPDATE payment_notes SET created_at = now() WHERE id = 'note_old'",
            "DELETE FROM payment_notes WHERE id = 'note_new'",
        ).forEach { sql -> assertThrows<Exception>(sql) { jdbc.sql(sql).update() } }
    }

    @Test
    fun `TX-07 a PDF or a text file goes with a note and comes back as a download with its hash`() {
        val fra = signIn("u_fra_tx07", "FRA")
        val made = fra.note("pay_n3", "Letter", ""","file_name":"رسالة 1.pdf","file":"${b64("%PDF-1.7 body")}"""").andExpect {
            jsonPath("$.file.size") { value(13) }
        }.andReturn().response.contentAsString
        val r = fra.get("/api/payments/pay_n3/notes/${id(made)}/file").andExpect { status { isOk() } }.andReturn().response
        assertEquals("%PDF-1.7 body", r.contentAsByteArray.decodeToString())
        assertEquals("application/pdf", r.contentType)
        assertTrue(r.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        assertEquals("nosniff", r.getHeader("X-Content-Type-Options"))
        assertTrue(audit.recent("sbka", 10).any { it.event == "payment.note.file" && it.userId == "u_fra_tx07" })
        fra.get("/api/payments/pay_n1/notes/${id(made)}/file").andExpect { status { isNotFound() } }
        assertThrows<Exception> { jdbc.sql("DELETE FROM payment_attachments").update() }
    }

    @Test
    fun `TX-07 pictures, card numbers, other files and unknown payments are refused`() {
        val ops = signIn("u_ops_tx07r", "OPS")
        fun code(text: String, more: String = "") =
            Regex("\"code\":\"([^\"]+)\"").find(ops.note("pay_n4", text, more).andReturn().response.contentAsString)
                ?.groupValues?.get(1)
        fun file(name: String, content: String) = ""","file_name":"$name","file":"${b64(content)}""""
        // Made of parts: a card number is never written in the repository, not even a test one.
        val card = "4" + "1".repeat(15)
        assertEquals("CARD_NUMBER", code("paid with ${card.chunked(4).joinToString(" ")}"))
        assertEquals("CARD_NUMBER", code("see file", file("a.txt", "card $card")))
        assertEquals("INVALID_NOTE", code("  "))
        assertEquals("INVALID_NOTE", code("x".repeat(2001)))
        assertEquals("INVALID_FILE_NAME", code("face", file("face.jpg", "\u00FF")))
        assertEquals("INVALID_FILE_NAME", code("up", file("../a.txt", "a")))
        assertEquals("INVALID_FILE", code("jpg inside", file("a.pdf", "JFIF")))
        assertEquals("INVALID_FILE", code("binary", file("a.txt", "a\u0000b")))
        assertEquals("FILE_TOO_LARGE", code("big", file("a.txt", "a".repeat(1_000_001))))
        assertEquals(null, code("Reference 1234567890123456 is not a card, its check digit is wrong"))
        gateway.answer("/payments/pay_n5", 404, """{"code":"NOT_FOUND"}""")
        ops.note("pay_n5", "x").andExpect { status { isNotFound() } }
        ops.get("/api/payments/pay_n5/notes").andExpect { jsonPath("$.items.length()") { value(0) } }
    }
}
