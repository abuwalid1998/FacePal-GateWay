package example.facepal.trustengine.devices

import com.fasterxml.jackson.annotation.JsonProperty
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import example.facepal.trustengine.approval.CustomerLimits
import example.facepal.trustengine.approval.Device
import example.facepal.trustengine.approval.DeviceDirectory
import example.facepal.trustengine.approval.DeviceStatus
import org.springframework.web.client.RestClient

/**
 * Device keys from the FPID vault's internal API, `GET /internal/v1/devices/by-key/{keyId}`
 * (stage K). Not cached, so a revocation takes effect on the next approval.
 */
class HttpDeviceDirectory(baseUrl: String, builder: RestClient.Builder = RestClient.builder()) : DeviceDirectory {
    private val client = builder.baseUrl(baseUrl).build()

    data class DeviceRecord(
        @JsonProperty("device_id") val deviceId: String,
        @JsonProperty("key_id") val keyId: String,
        @JsonProperty("tenant_id") val tenantId: String,
        @JsonProperty("fpid") val fpid: String,
        @JsonProperty("status") val status: DeviceStatus,
        @JsonProperty("public_jwk") val publicJwk: Map<String, Any>,
        @JsonProperty("account_refs") val accountRefs: Set<String>,
        @JsonProperty("refusal") val refusal: String? = null,
        @JsonProperty("limits") val limits: Map<String, String>? = null,
    )

    override fun byKeyId(keyId: String): Device? {
        val r =
            client
                .get()
                .uri("/internal/v1/devices/by-key/{keyId}", keyId)
                .exchange { _, response ->
                    when {
                        response.statusCode.value() == 404 -> null
                        response.statusCode.is2xxSuccessful -> response.bodyTo(DeviceRecord::class.java)
                        else -> error("FPID vault answered ${response.statusCode.value()}")
                    }
                } ?: return null
        val jwk = ECKey.parse(r.publicJwk)
        require(jwk.curve == Curve.P_256 && !jwk.isPrivate) { "device keys are public P-256 keys" }
        val limits = r.limits?.let { l ->
            val each = l["per_payment"]
            val day = l["per_day"]
            val currency = l["currency"]
            if (each != null && day != null && currency != null) CustomerLimits(each, day, currency) else null
        }
        return Device(r.deviceId, r.keyId, r.tenantId, r.fpid, r.status, jwk.toECPublicKey(), r.accountRefs, r.refusal, limits)
    }
}
