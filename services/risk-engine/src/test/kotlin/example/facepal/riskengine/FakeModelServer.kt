package example.facepal.riskengine

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A stand-in for the KServe V2 model server, answering whatever the test sets. */
class FakeModelServer(
    @Volatile var probability: Double = 0.05,
    @Volatile var version: String = "lgbm-fake",
    @Volatile var featureSet: String = "risk-features/1",
    @Volatile var delayMs: Long = 0,
    @Volatile var status: Int = 200,
    @Volatile var contributions: List<Double> = List(15) { 0.0 } + listOf(-3.5),
    /** A canary's share, reported in its metadata (ADR-0054); null for live and shadow. */
    @Volatile var trafficPercent: Int? = null,
) : AutoCloseable {
    val calls = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/v2/models/facepal-risk") { ex ->
            val body = if (ex.requestURI.path.endsWith("/infer")) {
                calls.incrementAndGet()
                ex.requestBody.readAllBytes()
                if (delayMs > 0) Thread.sleep(delayMs)
                """{"model_name":"facepal-risk","model_version":"$version","outputs":[
                   {"name":"probability","datatype":"FP64","shape":[1],"data":[$probability]},
                   {"name":"contributions","datatype":"FP64","shape":[1,16],"data":$contributions}]}"""
            } else {
                val share = trafficPercent?.let { ""","traffic_percent":$it""" } ?: ""
                """{"name":"facepal-risk","versions":["$version"],"parameters":{"feature_set":"$featureSet"$share}}"""
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(if (ex.requestURI.path.endsWith("/infer")) status else 200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}
