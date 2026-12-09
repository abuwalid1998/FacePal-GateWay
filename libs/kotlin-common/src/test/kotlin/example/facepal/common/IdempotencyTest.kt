package example.facepal.common

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class IdempotencyTest {
    @Test
    fun `a repeated key returns the first result and runs once`() {
        val store = InMemoryIdempotencyStore()
        val runs = AtomicInteger()
        val first = store.execute("pay", "k1", "f") { runs.incrementAndGet() }
        val second = store.execute("pay", "k1", "f") { runs.incrementAndGet() }
        assertThat(first).isEqualTo(1)
        assertThat(second).isEqualTo(1)
        assertThat(runs.get()).isEqualTo(1)
    }

    @Test
    fun `a reused key with another body is a conflict`() {
        val store = InMemoryIdempotencyStore()
        store.execute("pay", "k1", "a") { 1 }
        assertThatThrownBy { store.execute("pay", "k1", "b") { 2 } }.isInstanceOf(IdempotencyConflict::class.java)
    }

    @Test
    fun `concurrent double taps execute once`() {
        val store = InMemoryIdempotencyStore()
        val runs = AtomicInteger()
        val pool = Executors.newFixedThreadPool(16)
        repeat(200) { pool.submit { store.execute("pay", "tap", "f") { runs.incrementAndGet() } } }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
        assertThat(runs.get()).isEqualTo(1)
    }
}
