package example.facepal.riskengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.riskengine.features.FeastBatchFeatures
import example.facepal.riskengine.model.CanarySplit
import example.facepal.riskengine.model.ModelOutcome
import example.facepal.riskengine.model.V2RiskModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.TimeUnit

class ModelClientTest {
    private val mapper = ObjectMapper()
    private val features = DoubleArray(15) { 0.0 }

    private fun client(url: String, timeout: Long = 40) = V2RiskModel(url, "risk-features/1", 15, mapper, Duration.ofMillis(timeout))

    @Test
    fun `scores through the V2 protocol`() = FakeModelServer(probability = 0.42, version = "lgbm-canary").use { s ->
        val out = client(s.url).score(features, "pay_1") as ModelOutcome.Scored
        assertEquals(0.42, out.answer.probability)
        assertEquals("lgbm-canary", out.answer.version) // each version answers under its own name
        assertEquals(16, out.answer.contributions.size)
    }

    @Test
    fun `slow, failing, wrong or foreign models are unavailable`() {
        FakeModelServer(delayMs = 200).use {
            assertEquals("timeout", (client(it.url).score(features, "p") as ModelOutcome.Unavailable).reason)
        }
        FakeModelServer(status = 503).use {
            assertEquals("http_503", (client(it.url).score(features, "p") as ModelOutcome.Unavailable).reason)
        }
        FakeModelServer(probability = 1.7).use {
            assertEquals("bad_answer", (client(it.url).score(features, "p") as ModelOutcome.Unavailable).reason)
        }
        FakeModelServer(featureSet = "risk-features/0").use {
            assertEquals("feature_set", (client(it.url).score(features, "p") as ModelOutcome.Unavailable).reason)
            assertEquals(0, it.calls.get())
        }
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals("unreachable", (client("http://127.0.0.1:$closed").score(features, "p") as ModelOutcome.Unavailable).reason)
    }

    // ADR-0054: the engine sends the canary the share its metadata reports, by payment ID.
    @Test
    fun `S6 the engine sends the canary its share of payments, the same model for a retried payment`() =
        FakeModelServer(version = "lgbm-live").use { live ->
            FakeModelServer(version = "lgbm-canary", trafficPercent = 10).use { canary ->
                val split = CanarySplit(client(live.url), client(canary.url))
                val versions = (1..2000).map { (split.score(features, "pay_$it") as ModelOutcome.Scored).answer.version }
                val share = versions.count { it == "lgbm-canary" }
                assertTrue(share in 150..250, "canary scored $share of 2000")
                assertEquals(share, canary.calls.get())
                assertEquals(2000 - share, live.calls.get())
                val first = versions.indexOf("lgbm-canary") + 1
                repeat(3) { assertEquals("lgbm-canary", (split.score(features, "pay_$first") as ModelOutcome.Scored).answer.version) }
            }
        }

    @Test
    fun `S6 a canary that fails, or reports a share outside 1 to 50, takes no payment from live`() {
        FakeModelServer(version = "lgbm-live").use { live ->
            FakeModelServer(version = "lgbm-canary", trafficPercent = 50, status = 503).use { canary ->
                val split = CanarySplit(client(live.url), client(canary.url))
                val versions = (1..200).map { (split.score(features, "pay_$it") as ModelOutcome.Scored).answer.version }
                assertTrue(versions.all { it == "lgbm-live" })
                assertTrue(canary.calls.get() > 0, "the canary was tried")
            }
            for (share in listOf(null, 0, 51, 100)) {
                FakeModelServer(version = "lgbm-canary", trafficPercent = share).use { canary ->
                    val split = CanarySplit(client(live.url), client(canary.url))
                    repeat(200) { assertEquals("lgbm-live", (split.score(features, "pay_$it") as ModelOutcome.Scored).answer.version) }
                    assertEquals(0, canary.calls.get(), "share $share")
                }
            }
            // No canary deployed: its address refuses every connection. It is asked once, not per payment.
            ServerSocket(0).use { refusing ->
                val accepted = java.util.concurrent.atomic.AtomicInteger()
                Thread.ofVirtual().start {
                    runCatching { while (true) refusing.accept().use { accepted.incrementAndGet() } }
                }
                val split = CanarySplit(client(live.url), client("http://127.0.0.1:${refusing.localPort}"))
                repeat(50) { assertEquals("lgbm-live", (split.score(features, "pay_$it") as ModelOutcome.Scored).answer.version) }
                // One metadata read in the backoff, not one per payment. java.net.http repeats a GET
                // once when the connection closes before an answer, so one read is 1 or 2 connections.
                assertTrue(accepted.get() in 1..2, "the missing canary was asked ${accepted.get()} times for 50 payments")
            }
        }
    }

    @Test
    fun `reads the Feast feature server's column-wise answer`() {
        val feast = FeastBatchFeatures("http://unused", mapper)
        val json = """{"metadata":{"feature_names":["merchant_id","merchant_age_days","merchant_fraud_rate_30d"]},
            "results":[{"values":["M-2"],"statuses":["PRESENT"]},{"values":[3.0],"statuses":["PRESENT"]},{"values":[0.25],"statuses":["PRESENT"]}]}"""
        val v = feast.parse(json)
        assertEquals(0.25, v.merchantFraudRate30d)
        assertEquals(3.0, v.merchantAgeDays)
        val missing = feast.parse(json.replace("[3.0],\"statuses\":[\"PRESENT\"]", "[null],\"statuses\":[\"NOT_FOUND\"]"))
        assertEquals(-1.0, missing.merchantAgeDays)
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals(-1.0, FeastBatchFeatures("http://127.0.0.1:$closed", mapper).forMerchant("M-1").merchantFraudRate30d)
    }

    /**
     * The real model server (ml/risk) with a real model. Runs when RISK_PYTHON names a Python
     * with ml/risk/requirements.txt installed; CI's risk job sets it.
     */
    @Test
    fun `the real python model server answers the engine`() {
        val python = System.getenv("RISK_PYTHON")
        assumeTrue(!python.isNullOrBlank() && File(python).canExecute(), "RISK_PYTHON not set")
        val risk = File(Fixtures.root, "ml/risk")
        val modelDir = File(System.getProperty("java.io.tmpdir"), "risk-engine-test-model")
        if (!File(modelDir, "model.txt").exists()) {
            val train = ProcessBuilder(python, "-m", "facepal_risk", "train", "--out", modelDir.path, "--version", "lgbm-kotlin-test")
                .directory(risk).redirectErrorStream(true).start()
            train.inputStream.readAllBytes()
            assertTrue(train.waitFor(120, TimeUnit.SECONDS) && train.exitValue() == 0)
        }
        val port = ServerSocket(0).use { it.localPort }
        val server = ProcessBuilder(python, "-m", "facepal_risk", "serve", "--model", modelDir.path, "--port", "$port")
            .directory(risk).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            // A cold Python start can take well over ten seconds on a busy machine.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
                assertTrue(server.isAlive && System.nanoTime() < deadline, "the model server did not start")
                Thread.sleep(100)
            }
            val m = client("http://127.0.0.1:$port", timeout = 2000)
            val genuine = doubleArrayOf(1.6, 1.1, 20.0, 720.0, 0.0, 0.0, 1.0, 1.6, 0.0, 0.0, 0.0, 0.06, 0.01, 0.0, 300.0)
            val takeover = doubleArrayOf(3.2, 25.0, 20.0, 0.1, 1.0, 2.0, 3.0, 3.3, 2.0, 1.0, 1.0, 0.005, 0.08, 0.3, 20.0)
            val g = (m.score(genuine, "pay_g") as ModelOutcome.Scored).answer
            val t = (m.score(takeover, "pay_t") as ModelOutcome.Scored).answer
            assertEquals("lgbm-kotlin-test", g.version)
            assertTrue(g.probability < 0.2 && t.probability > 0.7, "genuine ${g.probability}, takeover ${t.probability}")
            // Warm calls stay well inside the 40 ms budget.
            val times = (1..50).map { (m.score(genuine, "pay_w") as ModelOutcome.Scored).answer.latencyMs }.sorted()
            assertTrue(times[47] < 40, "p95 ${times[47]} ms")
        } finally {
            server.destroy()
        }
    }
}
