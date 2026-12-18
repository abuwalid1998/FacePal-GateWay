package example.facepal.transactionengine.payments

import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.refunds.Refunds
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * Drives payments, refunds and recalls whose timer ran out (design 4.5 timeouts) and posts queued facts
 * to the merchant API. Every replica runs it; rows are claimed with SKIP LOCKED, so each is
 * handled by one replica at a time, and a replica that dies mid-way leaves a timer that another
 * one picks up (L.8).
 *
 * Within a replica, due rows are driven side by side on virtual threads, at most [parallelism] at
 * a time (stage W, ADR-0051): each drive holds a database transaction only around its own plan and
 * apply, never across the bank call, so one slow bank answer no longer holds up the rows behind it.
 * A tick ends when every row it picked up has been driven, so no row is driven twice at once.
 */
class Worker(
    private val payments: Payments,
    private val refunds: Refunds,
    private val recalls: Recalls,
    private val notifications: MerchantNotifications,
    private val parallelism: Int = 8,
) {

    @Scheduled(fixedDelayString = "\${transaction-engine.worker.interval:200ms}")
    fun tick() {
        driveAll("payment", payments.due(), parallelism, payments::drive)
        driveAll("refund", refunds.due(), parallelism, refunds::drive)
        driveAll("recall", recalls.due(), parallelism, recalls::drive)
        driveAll("notification", notifications.due(), parallelism, notifications::deliver)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Worker::class.java)

        /** Runs [step] for every id, at most [parallelism] at once, and returns when all are done. */
        internal fun driveAll(kind: String, ids: List<String>, parallelism: Int, step: (String) -> Unit) {
            require(parallelism >= 1) { "parallelism must be at least 1" }
            if (ids.isEmpty()) return
            if (parallelism == 1 || ids.size == 1) {
                ids.forEach { drive(kind, it, step) }
                return
            }
            val slots = Semaphore(parallelism)
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                for (id in ids) {
                    slots.acquire()
                    pool.execute {
                        try {
                            drive(kind, id, step)
                        } finally {
                            slots.release()
                        }
                    }
                }
            } // close() waits for every task
        }

        private fun drive(kind: String, id: String, step: (String) -> Unit) {
            try {
                step(id)
            } catch (e: Exception) {
                log.error("driving {} failed id={} error={}", kind, id, e.javaClass.simpleName, e)
            }
        }
    }
}
