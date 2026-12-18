package example.facepal.transactionengine.payments

import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.refunds.Refunds
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled

/**
 * Drives payments, refunds and recalls whose timer ran out (design 4.5 timeouts) and posts queued facts
 * to the merchant API. Every replica runs it; rows are claimed with SKIP LOCKED, so each is
 * handled by one replica at a time, and a replica that dies mid-way leaves a timer that another
 * one picks up (L.8).
 */
class Worker(
    private val payments: Payments,
    private val refunds: Refunds,
    private val recalls: Recalls,
    private val notifications: MerchantNotifications,
) {
    private val log = LoggerFactory.getLogger(Worker::class.java)

    @Scheduled(fixedDelayString = "\${transaction-engine.worker.interval:200ms}")
    fun tick() {
        run("payment", payments.due(), payments::drive)
        run("refund", refunds.due(), refunds::drive)
        run("recall", recalls.due(), recalls::drive)
        run("notification", notifications.due(), notifications::deliver)
    }

    private fun run(kind: String, ids: List<String>, step: (String) -> Unit) {
        for (id in ids) {
            try {
                step(id)
            } catch (e: Exception) {
                log.error("driving {} failed id={} error={}", kind, id, e.javaClass.simpleName, e)
            }
        }
    }
}
