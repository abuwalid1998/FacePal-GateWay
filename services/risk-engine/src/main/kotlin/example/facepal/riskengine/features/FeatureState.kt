package example.facepal.riskengine.features

import org.springframework.data.redis.connection.StringRedisConnection
import org.springframework.data.redis.core.RedisCallback
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The realtime state behind the features: per FPID its payments and payees, per device when it
 * was first seen, its failed checks and any block. Writes are keyed by payment or event ID, so a
 * retried write changes nothing.
 */
interface FeatureState {
    fun read(fpid: String, device: String, merchant: String, paymentId: String, at: Instant): Snapshot

    fun recordPayment(fpid: String, device: String, merchant: String, paymentId: String, amount: BigDecimal, at: Instant)

    /** Records a failed check; returns the device's failed checks in the hour up to [at]. */
    fun recordFailure(device: String, eventId: String, at: Instant): Int

    /** The device's failed checks in the hour up to [at], without recording one. */
    fun failures(device: String, at: Instant): Int

    fun blockDevice(device: String, until: Instant, now: Instant)

    data class Snapshot(val history: History, val deviceBlockedUntil: Instant?)
}

private val HISTORY: Duration = Duration.ofDays(30)
private val FAILURES: Duration = Duration.ofHours(1)

/** For tests and the golden vectors. */
class InMemoryFeatureState : FeatureState {
    private val payments = ConcurrentHashMap<String, MutableMap<String, PriorPayment>>()
    private val payees = ConcurrentHashMap<String, Instant>()
    private val firstSeen = ConcurrentHashMap<String, Instant>()
    private val failures = ConcurrentHashMap<String, MutableMap<String, Instant>>()
    private val blocks = ConcurrentHashMap<String, Instant>()

    @Synchronized
    override fun read(fpid: String, device: String, merchant: String, paymentId: String, at: Instant): FeatureState.Snapshot {
        val prior = payments[fpid].orEmpty().filterKeys { it != paymentId }.values.filter { it.at.isAfter(at.minus(HISTORY)) }
        return FeatureState.Snapshot(
            History(prior.sortedBy { it.at }, payees["$fpid|$merchant"], firstSeen[device], failures[device].orEmpty().values.toList()),
            blocks[device]?.takeIf { it.isAfter(at) },
        )
    }

    @Synchronized
    override fun recordPayment(fpid: String, device: String, merchant: String, paymentId: String, amount: BigDecimal, at: Instant) {
        payments.getOrPut(fpid) { linkedMapOf() }[paymentId] = PriorPayment(at, amount)
        payees["$fpid|$merchant"] = at
        firstSeen.putIfAbsent(device, at)
    }

    @Synchronized
    override fun recordFailure(device: String, eventId: String, at: Instant): Int {
        firstSeen.putIfAbsent(device, at)
        val f = failures.getOrPut(device) { linkedMapOf() }
        f[eventId] = at
        return f.values.count { it.isAfter(at.minus(FAILURES)) && !it.isAfter(at) }
    }

    @Synchronized
    override fun failures(device: String, at: Instant): Int =
        failures[device].orEmpty().values.count { it.isAfter(at.minus(FAILURES)) && !it.isAfter(at) }

    @Synchronized
    override fun blockDevice(device: String, until: Instant, now: Instant) {
        blocks[device] = until
    }
}

/**
 * The cell's Redis. One pipelined round trip to read, one to write. Keys:
 *
 *     facepal:risk:fpid:<fpid>:pay       sorted set, score = time, member = <payment ID>|<amount>   (31 days)
 *     facepal:risk:fpid:<fpid>:payee     hash, merchant -> time of last payment                     (181 days)
 *     facepal:risk:dev:<device>:first    time first seen                                            (400 days)
 *     facepal:risk:dev:<device>:fail     sorted set, score = time, member = event ID                (2 hours)
 *     facepal:risk:dev:<device>:block    blocked until                                              (until then)
 *
 * The values are times, amounts and merchant IDs: no account reference, name or face data.
 */
class RedisFeatureState(private val redis: StringRedisTemplate) : FeatureState {
    override fun read(fpid: String, device: String, merchant: String, paymentId: String, at: Instant): FeatureState.Snapshot {
        val from = at.minus(HISTORY).toEpochMilli()
        val out =
            redis.executePipelined(
                RedisCallback<Any?> { c ->
                    val s = c as StringRedisConnection
                    s.zRangeByScoreWithScores(pay(fpid), (from + 1).toDouble(), Double.MAX_VALUE)
                    s.hGet(payee(fpid), merchant)
                    s.get(first(device))
                    s.zRangeByScoreWithScores(
                        fail(device),
                        (at.toEpochMilli() - FAILURES.toMillis() + 1).toDouble(),
                        at.toEpochMilli().toDouble(),
                    )
                    s.get(block(device))
                    null
                },
            )

        @Suppress("UNCHECKED_CAST")
        fun tuples(o: Any?) =
            (o as? Collection<Any?>).orEmpty().map { it as org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> }
        val payments =
            tuples(out[0]).mapNotNull { t ->
                val (id, amount) = t.value!!.split('|', limit = 2)
                if (id == paymentId) null else PriorPayment(Instant.ofEpochMilli(t.score!!.toLong()), BigDecimal(amount))
            }.sortedBy { it.at }
        val failures = tuples(out[3]).map { Instant.ofEpochMilli(it.score!!.toLong()) }
        val blocked = (out[4] as String?)?.let { Instant.ofEpochMilli(it.toLong()) }?.takeIf { it.isAfter(at) }
        return FeatureState.Snapshot(
            History(
                payments,
                (out[1] as String?)?.let {
                    Instant.ofEpochMilli(it.toLong())
                },
                (out[2] as String?)?.let { Instant.ofEpochMilli(it.toLong()) },
                failures,
            ),
            blocked,
        )
    }

    override fun recordPayment(fpid: String, device: String, merchant: String, paymentId: String, amount: BigDecimal, at: Instant) {
        val ms = at.toEpochMilli()
        redis.executePipelined(
            RedisCallback<Any?> { c ->
                val s = c as StringRedisConnection
                s.zAdd(pay(fpid), ms.toDouble(), "$paymentId|${amount.toPlainString()}")
                s.zRemRangeByScore(pay(fpid), 0.0, (ms - HISTORY.toMillis()).toDouble())
                s.pExpire(pay(fpid), HISTORY.plusDays(1).toMillis())
                s.hSet(payee(fpid), merchant, ms.toString())
                s.pExpire(payee(fpid), Duration.ofDays(181).toMillis())
                s.setNX(first(device), ms.toString())
                s.pExpire(first(device), Duration.ofDays(400).toMillis())
                null
            },
        )
    }

    override fun recordFailure(device: String, eventId: String, at: Instant): Int {
        val ms = at.toEpochMilli()
        val out =
            redis.executePipelined(
                RedisCallback<Any?> { c ->
                    val s = c as StringRedisConnection
                    s.setNX(first(device), ms.toString())
                    s.pExpire(first(device), Duration.ofDays(400).toMillis())
                    s.zAdd(fail(device), ms.toDouble(), eventId)
                    s.zRemRangeByScore(fail(device), 0.0, (ms - FAILURES.toMillis()).toDouble())
                    s.pExpire(fail(device), Duration.ofHours(2).toMillis())
                    s.zCount(fail(device), (ms - FAILURES.toMillis() + 1).toDouble(), ms.toDouble())
                    null
                },
            )
        return (out.last() as Long).toInt()
    }

    override fun failures(device: String, at: Instant): Int = (
        redis.opsForZSet().count(fail(device), (at.toEpochMilli() - FAILURES.toMillis() + 1).toDouble(), at.toEpochMilli().toDouble())
            ?: 0L
        ).toInt()

    override fun blockDevice(device: String, until: Instant, now: Instant) {
        val ttl = Duration.between(now, until)
        if (!ttl.isNegative && !ttl.isZero) redis.opsForValue().set(block(device), until.toEpochMilli().toString(), ttl)
    }

    private fun pay(fpid: String) = "facepal:risk:fpid:$fpid:pay"

    private fun payee(fpid: String) = "facepal:risk:fpid:$fpid:payee"

    private fun first(device: String) = "facepal:risk:dev:$device:first"

    private fun fail(device: String) = "facepal:risk:dev:$device:fail"

    private fun block(device: String) = "facepal:risk:dev:$device:block"
}
