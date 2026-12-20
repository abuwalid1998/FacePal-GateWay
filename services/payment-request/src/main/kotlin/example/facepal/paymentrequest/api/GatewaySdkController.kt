package example.facepal.paymentrequest.api

import example.facepal.kit.ApiProblem
import example.facepal.paymentrequest.settings.SdkSettings
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 getSdkSettings (IN-09, ADR-0059), reached only through gateway-api, which checked the
 * bank's dashboard client and names the bank in X-FacePal-Tenant. contracts/callers.yaml admits
 * gateway-api alone to the internal gateway paths. Changing the settings (putSdkSettings) is not
 * served here: the tenant file is changed through review (ADR-0058).
 */
@RestController
class GatewaySdkController(private val settings: SdkSettings) {
    @GetMapping("/internal/gateway/v1/sdk/settings")
    fun get(@RequestHeader(PaymentRequestController.TENANT) tenant: String): Map<String, Any?> =
        settings.view(tenant) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "no such bank")
}
