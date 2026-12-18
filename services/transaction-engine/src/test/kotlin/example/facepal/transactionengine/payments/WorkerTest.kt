package example.facepal.transactionengine.payments

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

/**
 * The worker drives due rows in parallel, at most `parallelism` at a time (stage W, ADR-0051):
 * one slow bank answer no longer holds up every payment behind it.
 */
class WorkerTest {
    @Test
    fun `SD-4-12 throughput, due payments are driven side by side, each once, and a tick waits for all of them`() {
        val done = Collections.synchronizedList(mutableListOf<String>())
        val ids = (1..40).map { "pay_$it" }
        val took = measureTimeMillis {
            Worker.driveAll("payment", ids, parallelism = 20) {
                Thread.sleep(100)
                done += it
            }
        }
        assertThat(done).containsExactlyInAnyOrderElementsOf(ids)
        // Sequential driving would take 4 s; two waves of 20 take about 200 ms.
        assertThat(took).isLessThan(1_500)
    }

    @Test
    fun `SD-4-12 throughput, never more rows at once than the parallelism allows`() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        Worker.driveAll("payment", (1..30).map { "pay_$it" }, parallelism = 4) {
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(20)
            now.decrementAndGet()
        }
        assertThat(most.get()).isEqualTo(4)
    }

    @Test
    fun `SD-4-12 throughput, a row that fails does not stop the others`() {
        val done = Collections.synchronizedList(mutableListOf<String>())
        Worker.driveAll("payment", listOf("pay_1", "pay_2", "pay_3"), parallelism = 2) {
            if (it == "pay_2") error("the bank timed out")
            done += it
        }
        assertThat(done).containsExactlyInAnyOrder("pay_1", "pay_3")
    }

    @Test
    fun `SD-4-12 throughput, parallelism 1 keeps the old one-at-a-time order`() {
        val done = mutableListOf<String>()
        val ids = (1..10).map { "pay_$it" }
        Worker.driveAll("payment", ids, parallelism = 1) { done += it }
        assertThat(done).containsExactlyElementsOf(ids)
    }
}
