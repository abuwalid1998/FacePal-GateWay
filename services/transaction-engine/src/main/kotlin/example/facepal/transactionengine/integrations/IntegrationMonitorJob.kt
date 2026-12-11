package example.facepal.transactionengine.integrations

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled

/** Runs the monitor every 30 seconds (IN-01) wherever the worker runs. */
class IntegrationMonitorJob(private val monitor: IntegrationMonitor) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${transaction-engine.integrations.interval:30s}",
        initialDelayString = "\${transaction-engine.integrations.interval:30s}",
    )
    fun tick() {
        try {
            monitor.runOnce()
        } catch (e: Exception) {
            log.warn("integration status check failed: {}", e.javaClass.simpleName)
        }
    }
}
