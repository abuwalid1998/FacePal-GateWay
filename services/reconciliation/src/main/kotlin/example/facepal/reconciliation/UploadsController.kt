package example.facepal.reconciliation

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.ApiProblem
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * payment-v1 `createReconciliationFile`, `uploadReconciliationFilePart` and
 * `completeReconciliationFile` (ADR-0035). The cell router lets only the bank's connector (mTLS)
 * through and names its bank in X-FacePal-Tenant; the caller class is checked here again.
 */
@RestController
@RequestMapping("/v1/reconciliation-files")
class UploadsController(private val uploads: Uploads, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        const val CALLER = "X-FacePal-Caller"
        private val FILE_ID = Regex("^rcf_[0-9A-HJKMNP-TV-Z]{26}$")
    }

    private fun connector(caller: String?) {
        if (caller != "mtls") {
            throw ApiProblem(HttpStatus.FORBIDDEN, "CALLER_NOT_ALLOWED", "reconciliation files come from the bank's connector")
        }
    }

    private fun fileId(id: String): String = id.takeIf { FILE_ID.matches(it) }
        ?: throw ApiProblem(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "no such upload for this bank")

    @PostMapping
    fun create(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER, required = false) caller: String?,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<Map<String, Any?>> {
        connector(caller)
        val req =
            runCatching { strict.readValue(raw, CreateUpload::class.java) }
                .getOrElse { throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "business_date, source, size and sha256 only") }
        val (upload, created) = uploads.create(tenant, key, req)
        return ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.OK).body(upload.view())
    }

    @PutMapping("/{id}/parts/{number}")
    fun part(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER, required = false) caller: String?,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestHeader("Content-Digest", required = false) digest: String?,
        @PathVariable id: String,
        @PathVariable number: String,
        request: HttpServletRequest,
    ): ResponseEntity<Void> {
        connector(caller)
        val n = number.toIntOrNull() ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PART_NOT_FOUND", "parts are numbered from 1")
        uploads.putPart(tenant, fileId(id), n, digest, request.inputStream)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{id}/completion")
    fun complete(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER, required = false) caller: String?,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable id: String,
    ): Map<String, Any?> {
        connector(caller)
        return uploads.complete(tenant, fileId(id)).view()
    }
}
