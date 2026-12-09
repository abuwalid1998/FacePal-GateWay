package example.facepal.kit

import example.facepal.common.IdempotencyConflict
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.net.URI

@RestControllerAdvice
class ProblemHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiProblem::class)
    fun apiProblem(e: ApiProblem) = problem(e.status, e.code, e.detail)

    @ExceptionHandler(IdempotencyConflict::class)
    fun conflict(e: IdempotencyConflict) = problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", e.message ?: "")

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException) = problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.message ?: "invalid request")

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalid(e: MethodArgumentNotValidException) = problem(
        HttpStatus.BAD_REQUEST,
        "INVALID_REQUEST",
        e.bindingResult.fieldErrors.joinToString("; ") { "${it.field}: ${it.defaultMessage}" },
    )

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(e: HttpMessageNotReadableException) =
        problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body is not valid JSON for this operation")

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ProblemDetail> {
        log.error("unhandled error", e)
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "unexpected error")
    }

    companion object {
        fun problem(status: HttpStatus, code: String, detail: String): ResponseEntity<ProblemDetail> {
            val pd = ProblemDetail.forStatusAndDetail(status, detail)
            pd.type = URI.create("https://errors.facepal.example/" + code.lowercase().replace('_', '-'))
            pd.title = code
            pd.setProperty("code", code)
            return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd)
        }
    }
}
