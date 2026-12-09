package example.facepal.common

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers the first result for each idempotency key so a repeat returns it unchanged
 * (BRD conventions: repeats within 24 hours return the first result).
 *
 * A request that reuses a key with a different body is a client error, reported as
 * [IdempotencyConflict]. This in-memory store is for one instance; cells use Redis.
 */
interface IdempotencyStore {
    fun <T : Any> execute(scope: String, key: String, fingerprint: String, action: () -> T): T
}

class IdempotencyConflict(message: String) : RuntimeException(message)

class InMemoryIdempotencyStore(private val clock: Clock = Clock.systemUTC(), private val ttl: Duration = Duration.ofHours(24)) :
    IdempotencyStore {
    private data class Entry(val fingerprint: String, val result: Any, val at: Instant)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Any>()

    override fun <T : Any> execute(scope: String, key: String, fingerprint: String, action: () -> T): T {
        require(key.isNotBlank()) { "Idempotency-Key is required" }
        val id = "$scope:$key"
        val lock = locks.computeIfAbsent(id) { Any() }
        synchronized(lock) {
            val existing = entries[id]
            if (existing != null && existing.at.plus(ttl).isAfter(clock.instant())) {
                if (existing.fingerprint != fingerprint) {
                    throw IdempotencyConflict("Idempotency-Key reused with a different request")
                }
                @Suppress("UNCHECKED_CAST")
                return existing.result as T
            }
            val result = action()
            entries[id] = Entry(fingerprint, result, clock.instant())
            return result
        }
    }
}
