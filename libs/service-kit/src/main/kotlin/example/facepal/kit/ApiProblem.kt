package example.facepal.kit

import org.springframework.http.HttpStatus

/**
 * A refusal with a stable FacePal error code, rendered as RFC 9457 problem details.
 * Codes are part of the contracts; never put secrets, account references or PII in [detail].
 */
open class ApiProblem(val status: HttpStatus, val code: String, val detail: String = code) : RuntimeException("$code: $detail")
