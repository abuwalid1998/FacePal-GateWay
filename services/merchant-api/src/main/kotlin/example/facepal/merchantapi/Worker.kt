package example.facepal.merchantapi

import example.facepal.merchantapi.payments.MerchantPayments
import example.facepal.merchantapi.webhooks.Webhooks
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled

/**
 * Sends due webhooks, cancels what a suspended merchant still has waiting (ME-03) and settles
 * requests nobody approved in time. Every replica runs it.
 */
class Worker(private val webhooks: Webhooks, private val payments: MerchantPayments) {
    private val log = LoggerFactory.getLogger(Worker::class.java)

    @Scheduled(fixedDelayString = "\${merchant-api.worker.interval:500ms}")
    fun tick() {
        for (id in webhooks.due()) {
            try {
                webhooks.deliver(id)
            } catch (e: Exception) {
                log.error("webhook delivery failed delivery_id={} error={}", id, e.javaClass.simpleName, e)
            }
        }
        try {
            payments.cancelForSuspendedMerchants()
        } catch (e: Exception) {
            log.error("suspension sweep failed error={}", e.javaClass.simpleName, e)
        }
        try {
            payments.sweepExpired()
        } catch (e: Exception) {
            log.error("expiry sweep failed error={}", e.javaClass.simpleName, e)
        }
    }
}
