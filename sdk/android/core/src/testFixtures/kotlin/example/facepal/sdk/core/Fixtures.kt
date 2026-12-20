package example.facepal.sdk.core

import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64

/** A software key for tests; phones use hardware keys (the Android layer's AndroidKeystoreDeviceKey). */
class SoftwareKey : DeviceKey {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    override val publicKey = pair.public as ECPublicKey
    val private: PrivateKey get() = pair.private

    override fun sign(input: ByteArray): ByteArray = Es256.rawFromDer(
        Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(input)
            sign()
        },
    )

    fun jwk(kid: String = keyId) = """{"kty":"EC","crv":"P-256","kid":"$kid","x":"${Es256.x(publicKey)}","y":"${Es256.y(publicKey)}"}"""
}

/** FacePal's side in tests: its link and settings key, generated at test time. */
object FacePalKeys {
    val link = SoftwareKey()
    const val KID = "link-2026-01"

    fun jwks(vararg extra: String) = """{"keys":[${(listOf(link.jwk(KID)) + extra).joinToString(",")}]}"""

    fun source() = KeySource { kid -> if (kid == KID) link.publicKey else null }

    /** Signs like the server: header with FacePal's kid, not the device thumbprint. */
    fun sign(type: String, payload: String, key: SoftwareKey = link, kid: String = KID): String {
        val input = b64("""{"alg":"ES256","kid":"$kid","typ":"$type"}""") + "." + b64(payload)
        return input + "." + b64(key.sign(input.toByteArray()))
    }
}

object Samples {
    const val REQUEST_ID = "rq_01JF8Z6X0Y3V5T7R9P1N3M5K7H"
    const val DEVICE_ID = "dev_01JF8Z6X0Y3V5T7R9P1N3M5K7J"
    const val NONCE = "q1w2e3r4t5y6u7i8o9p0aA"
    const val LINK_HOST = "pay.facepal.test"
    val NOW: Instant = Instant.parse("2026-12-10T10:00:00Z")

    fun linkClaims(id: String = REQUEST_ID, amount: String = "87.50", exp: Long = NOW.epochSecond + 120, iat: Long = NOW.epochSecond) =
        """{"request_id":"$id","tenant_id":"sbka","merchant_id":"mer_cafe","terminal_id":"t-01","amount":"$amount","currency":"ILS","iat":$iat,"exp":$exp}"""

    fun link(claims: String = linkClaims(), id: String = REQUEST_ID) =
        "https://$LINK_HOST/r/$id?sig=" + FacePalKeys.sign(LinkVerifier.TYPE, claims)

    fun payerRequest(
        id: String = REQUEST_ID,
        amount: String = "87.50",
        status: String = "CREATED",
        expires: Instant = NOW.plusSeconds(120),
        stepUp: Boolean? = null,
    ) = """{"id":"$id","tenant_id":"sbka","merchant":{"id":"mer_cafe","name":"Café Yafa","city":"Ramallah"},"terminal_id":"t-01",""" +
        """"amount":"$amount","currency":"ILS","order_reference":"ord-7","nonce":"$NONCE","issued_at":"$NOW","expires_at":"$expires",""" +
        """"status":"$status"${stepUp?.let { ",\"step_up_required\":$it" } ?: ""}}"""

    fun settingsClaims(
        tenant: String = "sbka",
        iat: Long = NOW.epochSecond,
        exp: Long = NOW.epochSecond + 86400,
        enabled: Boolean = true,
        rollout: Int = 100,
        min: String = "1.0.0",
        fallback: String = "bank_confirmation",
        minMatch: String = "0.90",
        policy: String = """{"block_rooted":true,"require_attestation":true,"block_emulators":true}""",
        cohorts: String? = null,
        rolloutVersion: String? = null,
    ) = """{"ver":1,"tenant_id":"$tenant","iat":$iat,"exp":$exp,"enabled":$enabled,"rollout_percent":$rollout,""" +
        (cohorts?.let { """"cohorts":$it,""" } ?: "") + (rolloutVersion?.let { """"rollout_version":$it,""" } ?: "") +
        """"min_sdk_version":"$min",""" +
        """"fallback":"$fallback","device_policy":$policy,"face_check":{"min_match":"$minMatch","min_liveness":"0.90","min_rppg":"0.60","max_deepfake":"0.10"}}"""

    fun settings(claims: String = settingsClaims()) = FacePalKeys.sign(SdkSettings.TYPE, claims)
}

class MemoryStore : CoreStore {
    val values = mutableMapOf<String, String>()

    override fun get(name: String) = values[name]

    override fun put(name: String, value: String?) {
        if (value == null) values.remove(name) else values[name] = value
    }
}

private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun b64(text: String): String = b64(text.toByteArray())
