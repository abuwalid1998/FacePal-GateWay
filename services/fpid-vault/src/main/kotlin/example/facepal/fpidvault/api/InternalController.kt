package example.facepal.fpidvault.api

import example.facepal.fpidvault.enrolment.DeviceKey
import example.facepal.fpidvault.enrolment.DeviceLookup
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.tenants.Tenant
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/**
 * In-cell API. Not in any contract the cell router serves, and the network policy admits only
 * the trust engine besides the edge, so account references never leave the cell (ADR-0015).
 */
@RestController
class InternalController(private val enrolments: Enrolments) {
    /** For the trust engine's device check (services/trust-engine HttpDeviceDirectory). Never cached. */
    @GetMapping("/internal/v1/devices/by-key/{keyId}")
    fun byKey(@PathVariable keyId: String): DeviceLookup =
        enrolments.byKeyId(keyId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "DEVICE_NOT_FOUND", "no device holds this key")

    /** For the cell router's phone check (ADR-0020): key and status only, no references. */
    @GetMapping("/internal/v1/devices/by-key/{keyId}/public")
    fun publicKey(@PathVariable keyId: String): DeviceKey =
        enrolments.publicKeyById(keyId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "DEVICE_NOT_FOUND", "no device holds this key")

    /** Tenant service (K.4): what the platform knows about a bank, from tenants/. */
    @GetMapping("/internal/v1/tenants/{tenantId}")
    fun tenant(@PathVariable tenantId: String): Tenant =
        enrolments.tenant(tenantId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "unknown bank")
}
