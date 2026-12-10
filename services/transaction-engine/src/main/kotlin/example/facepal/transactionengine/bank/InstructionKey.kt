package example.facepal.transactionengine.bank

import example.facepal.crypto.JwsSigner
import example.facepal.crypto.Pkcs11Token
import org.slf4j.LoggerFactory

/**
 * FacePal's instruction key, found in the HSM on first use. A key that is not there yet (a key
 * ceremony still to come, or another process creating it locally) makes bank calls fail as
 * unavailable, so payments wait and retry instead of the engine refusing to start.
 */
class InstructionKey(private val token: () -> Pkcs11Token, private val alias: String, private val allowCreate: Boolean) {
    private val log = LoggerFactory.getLogger(InstructionKey::class.java)

    @Volatile private var signer: JwsSigner? = null

    @Volatile private var opened: Pkcs11Token? = null

    fun get(): JwsSigner = signer ?: synchronized(this) {
        signer ?: run {
            val t = opened ?: token().also { opened = it }
            if (!t.has(alias)) t.reload()
            t.signerOrCreate(alias, allowCreate).also { signer = it }
        }
    }

    fun warmUp() {
        try {
            log.info("instruction key ready: kid={}", get().keyId)
        } catch (e: Exception) {
            log.warn("instruction key not available yet: {}", e.javaClass.simpleName)
        }
    }
}
