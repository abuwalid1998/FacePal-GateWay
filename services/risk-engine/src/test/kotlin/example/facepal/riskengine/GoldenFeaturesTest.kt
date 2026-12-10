package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import example.facepal.riskengine.features.BatchValues
import example.facepal.riskengine.features.Calculator
import example.facepal.riskengine.features.FeatureState
import example.facepal.riskengine.features.InMemoryFeatureState
import example.facepal.riskengine.features.PaymentFacts
import example.facepal.riskengine.features.RedisFeatureState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal
import java.time.Instant

/** The engine computes exactly what training saw: ml/features/golden.jsonl (ADR-0023). */
class GoldenFeaturesTest {
    private val calc = Calculator(Fixtures.spec)

    @Test
    fun `in-memory state reproduces the golden vectors`() = replay(InMemoryFeatureState())

    @Test
    fun `redis state reproduces the golden vectors`() {
        val factory = LettuceConnectionFactory("127.0.0.1", LocalRedis.port).apply { afterPropertiesSet() }
        val redis = StringRedisTemplate(factory).apply { afterPropertiesSet() }
        redis.connectionFactory!!.connection.use { it.serverCommands().flushAll() }
        try {
            replay(RedisFeatureState(redis))
        } finally {
            factory.destroy()
        }
    }

    @Test
    fun `the spec is the one training uses`() {
        assertEquals("risk-features/1", Fixtures.spec.featureSet)
        assertEquals(15, Fixtures.spec.names.size)
    }

    private fun replay(state: FeatureState) {
        var payments = 0
        Fixtures.golden().forEachIndexed { line, l ->
            val e = l["event"]
            val at = Instant.parse(e["at"].asText())
            when (e["kind"].asText()) {
                "failed_check" -> state.recordFailure(e["device"].asText(), "golden-$line", at)
                "payment" -> {
                    payments++
                    val id = "pay_GOLDEN$line"
                    val snap = state.read(e["fpid"].asText(), e["device"].asText(), e["merchant"].asText(), id, at)
                    val got = calc.compute(facts(e, at), snap.history, batch(e))
                    val want = l["expect"]
                    Fixtures.spec.names.forEachIndexed { i, name ->
                        assertEquals(want[name].asDouble(), got[i], 1e-9, "line $line, $name")
                    }
                    state.recordPayment(
                        e["fpid"].asText(),
                        e["device"].asText(),
                        e["merchant"].asText(),
                        id,
                        BigDecimal(e["amount"].asText()),
                        at,
                    )
                }
            }
        }
        assertEquals(8, payments)
    }

    private fun facts(e: JsonNode, at: Instant) = PaymentFacts(
        at,
        BigDecimal(e["amount"].asText()),
        e["channel"].asText(),
        e["match_score"].asText().toDouble(),
        e["min_match"].asText().toDouble(),
        e["deepfake_score"].asText().toDouble(),
    )

    private fun batch(e: JsonNode) = BatchValues(
        e["merchant_fraud_rate_30d"]?.asDouble() ?: BatchValues.UNKNOWN,
        e["merchant_age_days"]?.asDouble() ?: BatchValues.UNKNOWN,
    )
}
