package example.facepal.crypto

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** Keys generated in memory at test time (CLAUDE.md: test keys are never committed). */
object TestKeys {
    fun p256(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun signer(keyId: String, pair: KeyPair = p256()): EcJwsSigner = EcJwsSigner(keyId, pair.private, pair.public as ECPublicKey)
}
