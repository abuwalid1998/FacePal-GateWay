package example.facepal.fpidvault.customers

import example.facepal.fpidvault.tenants.BankLimits
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.body

/** The bank's limits as the risk engine applies them now, by currency (risk-v1 getBankLimits, ADR-0079). */
fun interface LiveLimits {
    /** Null when the risk engine does not answer: the caller falls back to the tenant file. */
    fun of(tenantId: String): Map<String, BankLimits>?
}

class HttpLiveLimits(private val client: RestClient) : LiveLimits {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Answer(val limits: Map<String, BankLimits>)

    override fun of(tenantId: String): Map<String, BankLimits>? = try {
        client.get().uri("/internal/v1/risk/limits").header("X-FacePal-Tenant", tenantId).retrieve().body<Answer>()?.limits
    } catch (e: Exception) {
        log.warn("the risk engine did not give the bank's limits, using its file error={}", e.javaClass.simpleName)
        null
    }
}
