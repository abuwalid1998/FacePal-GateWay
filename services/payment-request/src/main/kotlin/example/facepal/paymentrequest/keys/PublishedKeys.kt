package example.facepal.paymentrequest.keys

import com.nimbusds.jose.jwk.ECKey
import example.facepal.paymentrequest.PublicKeys
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * FacePal's JWKS: the link keys this service signs with, and the keys other services sign with
 * from the same HSM, such as the transaction engine's instruction key that bank connectors verify
 * (ADR-0019). Such a key may appear after this service started (a key ceremony, or the engine
 * creating it in a local run): a missing alias is looked for again at most every [retry].
 */
class PublishedKeys(
    private val own: List<ECKey>,
    private val aliases: List<String>,
    private val lookup: (String) -> ECKey?,
    private val reload: () -> Unit,
    private val clock: Clock,
    private val retry: Duration = Duration.ofSeconds(5),
) : PublicKeys {
    private val found = LinkedHashMap<String, ECKey>()
    private var lastReload: Instant = Instant.MIN

    init {
        find()
    }

    @Synchronized
    override fun all(): List<ECKey> {
        if (found.size < aliases.size && Duration.between(lastReload, clock.instant()) >= retry) {
            lastReload = clock.instant()
            runCatching(reload)
            find()
        }
        return own + aliases.mapNotNull { found[it] }
    }

    private fun find() {
        for (a in aliases) if (a !in found) runCatching { lookup(a) }.getOrNull()?.let { found[a] = it.toPublicJWK() }
    }
}
