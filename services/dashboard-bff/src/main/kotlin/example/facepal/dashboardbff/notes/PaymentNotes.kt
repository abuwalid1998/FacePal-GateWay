package example.facepal.dashboardbff.notes

import example.facepal.dashboardbff.admin.badRequest
import example.facepal.dashboardbff.admin.refused
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reads.Reads
import example.facepal.dashboardbff.reports.Reports
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/** [file] is Base64; with it comes the file's name. */
data class NoteRequest(val text: String, val fileName: String? = null, val file: String? = null)

data class NoteEdit(val text: String)

/**
 * TX-07 (ADR-0081): notes on a payment, each with at most one file. A note may name the customer,
 * so only roles that see the customer unmasked read or write them. Its author may correct the text
 * for 15 minutes, as the database checks too (migration V12); nothing is deleted. The audit log
 * says that a note was written, corrected or its file taken, never what it says.
 */
@Component
class PaymentNotes(
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val reads: Reads,
    private val audit: AuditLog,
    private val jdbc: JdbcClient,
    private val clock: Clock,
) {
    fun list(s: Session, paymentId: String): Map<String, Any?> {
        permitted(s)
        return mapOf("items" to notes(s, paymentId).map { view(s, it) }, "most" to MOST)
    }

    @Transactional
    fun add(s: Session, paymentId: String, idempotencyKey: String, req: NoteRequest): Map<String, Any?> {
        permitted(s)
        val text = text(req.text)
        val file = file(req)
        reads.exists(paymentId)
        val id = "note_" + sha256("${s.tenant}\u0000${s.userId}\u0000$idempotencyKey").take(24)
        val hash = sha256(listOf(paymentId, text, req.fileName.orEmpty(), file?.sha256.orEmpty()).joinToString("\u0000"))
        // One writer per payment at a time, so the limit holds and a repeated request waits for the first.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "note:${s.tenant}:$paymentId")
            .query { _, _ -> true }.single()
        if (find(s, id) == null) {
            if (notes(s, paymentId).size >= MOST) throw ApiProblem(HttpStatus.CONFLICT, "TOO_MANY_NOTES", "at most $MOST on a payment")
            jdbc.sql(
                """
                INSERT INTO payment_notes (tenant_id, id, payment_id, author_id, author_name, text, request_hash, created_at)
                VALUES (:t, :id, :p, :u, :n, :text, :h, :now)
                """.trimIndent(),
            ).param("t", s.tenant).param("id", id).param("p", paymentId).param("u", s.userId).param("n", s.displayName)
                .param("text", text).param("h", hash).param("now", Timestamp.from(now())).update()
            if (file != null) {
                jdbc.sql(
                    """
                    INSERT INTO payment_attachments (tenant_id, note_id, name, media_type, sha256, size, data)
                    VALUES (:t, :id, :n, :m, :h, :size, :data)
                    """.trimIndent(),
                ).param("t", s.tenant).param("id", id).param("n", file.name).param("m", file.mediaType).param("h", file.sha256)
                    .param("size", file.bytes.size).param("data", file.bytes).update()
            }
            audit.append(s.tenant, s.userId, s.roles, "payment.note.added", "$paymentId:$id", "OK")
        }
        val note = find(s, id)!!
        if (note.requestHash != hash) {
            throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
        }
        return view(s, note)
    }

    /** The author's own correction, while the 15 minutes last. The same text twice changes nothing. */
    fun edit(s: Session, paymentId: String, id: String, req: NoteEdit): Map<String, Any?> {
        permitted(s)
        val text = text(req.text)
        val note = own(s, paymentId, id)
        if (note.authorId != s.userId) throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_THE_AUTHOR", "only its author corrects a note")
        if (!open(note)) throw ApiProblem(HttpStatus.CONFLICT, "NOTE_FIXED", "a note is fixed after ${EDITABLE.toMinutes()} minutes")
        if (text != note.text) {
            jdbc.sql("UPDATE payment_notes SET text = :text, edited_at = :now WHERE tenant_id = :t AND id = :id AND created_at > :since")
                .param("text", text).param("now", Timestamp.from(now())).param("t", s.tenant).param("id", id)
                .param("since", Timestamp.from(clock.instant().minus(EDITABLE))).update()
            audit.append(s.tenant, s.userId, s.roles, "payment.note.corrected", "$paymentId:$id", "OK")
        }
        return view(s, find(s, id)!!)
    }

    fun file(s: Session, paymentId: String, id: String): Reports.StoredFile {
        permitted(s)
        own(s, paymentId, id)
        val file =
            jdbc.sql("SELECT name, media_type, sha256, data FROM payment_attachments WHERE tenant_id = :t AND note_id = :id")
                .param("t", s.tenant).param("id", id)
                .query { rs, _ ->
                    Reports.StoredFile(rs.getString("name"), rs.getString("media_type"), rs.getBytes("data"), rs.getString("sha256"))
                }.optional().orElseThrow { missing() }
        audit.append(s.tenant, s.userId, s.roles, "payment.note.file", "$paymentId:$id", "OK")
        return file
    }

    private fun permitted(s: Session) {
        val user = customRoles.user(s)
        listOf("transactions.view", "customer.unmasked").forEach { p ->
            val d = policy.view(user, p)
            if (!d.allow) throw refused(d)
        }
    }

    private fun text(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 2000) throw badRequest("INVALID_NOTE", "a note is 1 to 2,000 characters")
        if (text.any { it.isISOControl() && it !in "\n\r\t" }) throw badRequest("INVALID_NOTE", "plain text only")
        noCard(text)
        return text
    }

    private fun file(req: NoteRequest): Reports.StoredFile? {
        val encoded = req.file ?: return null
        val name = req.fileName.orEmpty()
        if (!NAME.matches(
                name,
            )
        ) {
            throw badRequest("INVALID_FILE_NAME", "a name of up to 80 letters, digits, spaces and . _ - ( ), ending .pdf or .txt")
        }
        if (encoded.length > MAX_FILE * 4 / 3 + 4) throw badRequest("FILE_TOO_LARGE", "at most 1 MB")
        val bytes =
            try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                throw badRequest("INVALID_FILE", "the file is Base64")
            }
        if (bytes.size > MAX_FILE) throw badRequest("FILE_TOO_LARGE", "at most 1 MB")
        // By what it holds, not by its name. No pictures: one could hold a face.
        val type =
            if (name.lowercase().endsWith(".pdf")) {
                if (!bytes.decodeToString(0, minOf(5, bytes.size)).startsWith("%PDF-")) throw badRequest("INVALID_FILE", "not a PDF")
                "application/pdf"
            } else {
                val content =
                    try {
                        StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    } catch (_: CharacterCodingException) {
                        throw badRequest("INVALID_FILE", "not UTF-8 text")
                    }
                if (content.isBlank() || '\u0000' in content) throw badRequest("INVALID_FILE", "not plain text")
                noCard(content)
                "text/plain;charset=UTF-8"
            }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return Reports.StoredFile(name, type, bytes, hash)
    }

    /** CLAUDE.md: never store a card number. 13 to 19 digits, spaced or not, with a right check digit. */
    private fun noCard(text: String) {
        val found =
            DIGITS.findAll(text).map { m -> m.value.filter(Char::isDigit) }.any { it.length in 13..19 && luhn(it) }
        if (found) throw badRequest("CARD_NUMBER", "leave the card number out; use the payment ID")
    }

    private fun luhn(digits: String): Boolean = digits.reversed().mapIndexed { i, c ->
        val d = c - '0'
        if (i % 2 == 0) d else (d * 2).let { if (it > 9) it - 9 else it }
    }.sum() % 10 == 0

    private data class Note(
        val id: String,
        val paymentId: String,
        val authorId: String,
        val authorName: String?,
        val text: String,
        val requestHash: String,
        val createdAt: Instant,
        val editedAt: Instant?,
        val file: Map<String, Any?>?,
    )

    private fun open(n: Note) = n.createdAt.plus(EDITABLE).isAfter(clock.instant())

    private fun view(s: Session, n: Note): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to n.id,
        "author_id" to n.authorId,
        "author_name" to n.authorName,
        "text" to n.text,
        "created_at" to n.createdAt.toString(),
        "edited_at" to n.editedAt?.toString(),
        "editable_until" to n.createdAt.plus(EDITABLE).toString().takeIf { n.authorId == s.userId && open(n) },
        "file" to n.file,
    ).filterValues { it != null }

    private fun notes(s: Session, paymentId: String): List<Note> =
        jdbc.sql("$SELECT AND n.payment_id = :p ORDER BY n.created_at, n.id").param("t", s.tenant).param("p", paymentId).query { rs, _ ->
            row(rs)
        }
            .list()

    private fun find(s: Session, id: String): Note? =
        jdbc.sql("$SELECT AND n.id = :id").param("t", s.tenant).param("id", id).query { rs, _ -> row(rs) }.optional().orElse(null)

    private fun own(s: Session, paymentId: String, id: String): Note = find(s, id)?.takeIf { it.paymentId == paymentId } ?: throw missing()

    private fun missing() = ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such note")

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MILLIS)

    private fun row(rs: ResultSet) = Note(
        rs.getString("id"),
        rs.getString("payment_id"),
        rs.getString("author_id"),
        rs.getString("author_name"),
        rs.getString("text"),
        rs.getString("request_hash"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("edited_at")?.toInstant(),
        rs.getString("name")?.let { mapOf("name" to it, "size" to rs.getInt("size"), "sha256" to rs.getString("sha256")) },
    )

    companion object {
        /** TX-07: after this a note is fixed. */
        val EDITABLE: Duration = Duration.ofMinutes(15)
        const val MOST = 50
        const val MAX_FILE = 1_000_000
        private val NAME = Regex("^[\\p{L}\\p{M}\\p{N}][\\p{L}\\p{M}\\p{N} ._()-]{0,75}\\.(pdf|txt)$", RegexOption.IGNORE_CASE)
        private val DIGITS = Regex("[0-9](?:[ -]?[0-9]){12,}")
        private const val SELECT =
            "SELECT n.id, n.payment_id, n.author_id, n.author_name, n.text, n.request_hash, n.created_at, n.edited_at, " +
                "a.name, a.size, a.sha256 " +
                "FROM payment_notes n LEFT JOIN payment_attachments a ON a.tenant_id = n.tenant_id AND a.note_id = n.id WHERE n.tenant_id = :t"
    }
}
