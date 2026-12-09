package example.facepal.transactionengine.payments

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled

/**
 * Drives payments whose timer ran out (design 4.5 timeouts). Every replica runs it; rows are
 * claimed with SKIP LOCKED, so a payment is driven by one replica at a time, and a replica that
 * dies mid-payment leaves a timer that another one picks up (L.8).
 */
class Worker(private val payments: Payments) {
    private val log = LoggerFactory.getLogger(Worker::class.java)

    @Scheduled(fixedDelayString = "\${transaction-engine.worker.interval:200ms}")
    fun tick() {
        for (id in payments.due()) {
            try {
                payments.drive(id)
            } catch (e: Exception) {
                log.error("driving payment failed payment_id={} error={}", id, e.javaClass.simpleName, e)
            }
        }
    }
}
