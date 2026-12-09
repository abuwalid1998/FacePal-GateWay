package example.facepal.trustengine.replay

import example.facepal.trustengine.approval.ReplayStore
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Duration

/**
 * Used nonces in the cell's Redis (design 4.8: TTL 10 minutes, well past the 120-second life of
 * a request). SET NX makes the claim atomic across trust engine instances. Fails closed: if
 * Redis cannot answer, the call fails and no approval is accepted.
 */
class RedisReplayStore(private val redis: StringRedisTemplate) : ReplayStore {
    override fun holder(nonce: String): String? = redis.opsForValue().get(key(nonce))

    override fun claim(nonce: String, approvalDigest: String, ttl: Duration): String? {
        val won = redis.opsForValue().setIfAbsent(key(nonce), approvalDigest, ttl) ?: false
        if (won) return null
        // Taken: report who holds it. Gone in between (expired) still counts as taken.
        return redis.opsForValue().get(key(nonce)) ?: "expired"
    }

    private fun key(nonce: String) = "facepal:trust:nonce:$nonce"
}
