package example.facepal.sdk.core

import java.security.SecureRandom
import java.security.interfaces.ECPublicKey

/**
 * The phone's signing key. On Android it lives in StrongBox or the TEE, on iOS in the Secure
 * Enclave; the private key never leaves the hardware and cannot be exported. The SDK uses it only
 * after a passing face check (approvals) or for a device proof (each API call).
 */
interface DeviceKey {
    val publicKey: ECPublicKey

    /** RFC 7638 thumbprint, the FPID vault's key ID. */
    val keyId: String get() = Es256.thumbprint(publicKey)

    /** ES256 over [input]; raw r || s. */
    fun sign(input: ByteArray): ByteArray
}

/**
 * The phone's proof for each call to FacePal (ADR-0020): `X-FacePal-App-Attestation`, bound to
 * method and path, short-lived, signed with the enrolled key.
 */
class DeviceProofs(
    private val key: DeviceKey,
    private val tenantId: String,
    private val clock: () -> Long,
    private val random: SecureRandom = SecureRandom(),
) {
    fun forRequest(method: String, path: String): String {
        val jti = ByteArray(16).also { random.nextBytes(it) }
        val payload = buildString {
            append("{\"tenant_id\":").append(quote(tenantId))
            append(",\"htm\":").append(quote(method))
            append(",\"htu\":").append(quote(path))
            append(",\"iat\":").append(clock())
            append(",\"jti\":\"").append(B64.url(jti)).append("\"}")
        }
        return Jws.sign(TYPE, payload, key)
    }

    companion object {
        const val TYPE = "facepal-device+jws"
    }
}

internal fun quote(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()
