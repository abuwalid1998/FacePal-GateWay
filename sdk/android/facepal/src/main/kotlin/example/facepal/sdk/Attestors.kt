package example.facepal.sdk

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import example.facepal.sdk.core.Attestation
import example.facepal.sdk.core.AttestationTokens
import example.facepal.sdk.core.DeviceKey
import example.facepal.sdk.core.KeyCreationFailed
import java.util.concurrent.TimeUnit

/**
 * Play Integrity bound to the key attestation (ADR-0020): the nonce is derived from the key's
 * thumbprint and the attestation challenge, so the verdict is about this key on this phone now.
 * The bank's Google Cloud project decrypts nothing on the phone; the vault does, with its keys.
 */
class PlayIntegrityAttestor(context: Context, private val cloudProjectNumber: Long) : Attestor {
    private val manager = IntegrityManagerFactory.create(context.applicationContext)

    override fun attest(key: DeviceKey, challenge: ByteArray, chain: List<ByteArray>): Attestation {
        if (chain.size < 2) throw KeyCreationFailed("ATTESTATION_UNAVAILABLE", "the Keystore gave no attestation chain")
        val request = IntegrityTokenRequest.builder()
            .setNonce(AttestationTokens.androidNonce(key.keyId, challenge))
            .setCloudProjectNumber(cloudProjectNumber)
            .build()
        val token = try {
            Tasks.await(manager.requestIntegrityToken(request), 20, TimeUnit.SECONDS).token()
        } catch (e: Exception) {
            throw KeyCreationFailed("ATTESTATION_UNAVAILABLE", "Play Integrity did not answer")
        }
        return Attestation("play_integrity", AttestationTokens.playIntegrity(chain, token))
    }
}

/** Sandbox banks in sandbox deployments only (FacePalConfig refuses it for other environments). */
object SandboxAttestor : Attestor {
    override fun attest(key: DeviceKey, challenge: ByteArray, chain: List<ByteArray>) =
        Attestation("sandbox", AttestationTokens.sandbox(key.keyId))
}
