package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.notes.NoteEdit
import example.facepal.dashboardbff.notes.NoteRequest
import example.facepal.dashboardbff.notes.PaymentNotes
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/** Notes on a payment (TX-07, ADR-0081). */
@RestController
class NotesController(private val notes: PaymentNotes) {
    @GetMapping("/api/payments/{id}/notes")
    fun list(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> = notes.list(SessionInterceptor.session(request), id)

    @PostMapping("/api/payments/{id}/notes")
    fun add(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: NoteRequest,
    ): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(HttpStatus.CREATED).body(notes.add(SessionInterceptor.session(request), id, key, body))

    /** Setting the same text again changes nothing; the header is asked for like on every write. */
    @PostMapping("/api/payments/{id}/notes/{note}/edit")
    fun edit(
        request: HttpServletRequest,
        @PathVariable id: String,
        @PathVariable note: String,
        @Suppress("UNUSED_PARAMETER") @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: NoteEdit,
    ): Map<String, Any?> = notes.edit(SessionInterceptor.session(request), id, note, body)

    @GetMapping("/api/payments/{id}/notes/{note}/file")
    fun file(request: HttpServletRequest, @PathVariable id: String, @PathVariable note: String): ResponseEntity<ByteArray> =
        download(notes.file(SessionInterceptor.session(request), id, note))
}
