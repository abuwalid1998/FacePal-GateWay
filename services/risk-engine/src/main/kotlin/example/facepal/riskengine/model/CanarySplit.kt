package example.facepal.riskengine.model

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * The canary rollout (ADR-0054, replacing KServe's canaryTrafficPercent): the canary model's
 * metadata says what share of payments it takes, from platform/risk-models/models.yaml, and the
 * engine sends it that share, chosen by the payment ID so a retried payment meets the same model.
 *
 * The canary can only lose traffic: a share outside 1..[MAX_SHARE], metadata it cannot read, or
 * a canary call that fails sends the payment to live.
 */
class CanarySplit(private val live: RiskModel, private val canary: V2RiskModel) : RiskModel {
    override fun score(features: DoubleArray, requestId: String): ModelOutcome {
        val share = canary.trafficPercent()?.takeIf { it in 1..MAX_SHARE } ?: 0
        if (share > 0 && bucket(requestId) < share) {
            val out = canary.score(features, requestId)
            if (out is ModelOutcome.Scored) return out
        }
        return live.score(features, requestId)
    }

    companion object {
        /** A canary never takes more than half the payments; above that it is the live model. */
        const val MAX_SHARE = 50

        /** 0..99, from the payment ID alone. */
        fun bucket(requestId: String): Int {
            val h = MessageDigest.getInstance("SHA-256").digest(requestId.toByteArray())
            return Math.floorMod(ByteBuffer.wrap(h, 0, 8).long, 100L).toInt()
        }
    }
}
