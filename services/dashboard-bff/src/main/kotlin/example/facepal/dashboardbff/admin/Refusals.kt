package example.facepal.dashboardbff.admin

import example.facepal.dashboardbff.policy.Decision
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus

/** A refused read: 503 when the policy did not answer (it fails closed), else 403. */
internal fun refused(d: Decision): ApiProblem {
    val status = if (d.reason == "POLICY_UNAVAILABLE") HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.FORBIDDEN
    return ApiProblem(status, d.reason ?: "NOT_PERMITTED", "Not permitted")
}

internal fun badRequest(code: String, detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, detail)
