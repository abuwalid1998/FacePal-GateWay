package example.facepal.template

import example.facepal.common.IdempotencyStore
import example.facepal.common.InMemoryIdempotencyStore
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@SpringBootApplication
class Application {
    @Bean
    fun idempotencyStore(): IdempotencyStore = InMemoryIdempotencyStore()
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}

data class EchoRequest(val message: String)

data class EchoResponse(val message: String, val sequence: Long)

/** The template's sample API: replace with the service's own contract from contracts/. */
@RestController
class HelloController(private val idempotency: IdempotencyStore) {
    private var counter = 0L

    @GetMapping("/v1/hello")
    fun hello() = mapOf("service" to "kotlin-service", "message" to "hello from FacePal")

    @PostMapping("/v1/echo")
    fun echo(@RequestHeader("Idempotency-Key") key: String, @RequestBody body: EchoRequest): EchoResponse =
        idempotency.execute("echo", key, body.message) {
            synchronized(this) { EchoResponse(body.message, ++counter) }
        }
}
