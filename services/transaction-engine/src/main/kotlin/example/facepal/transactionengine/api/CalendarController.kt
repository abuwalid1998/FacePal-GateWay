package example.facepal.transactionengine.api

import example.facepal.data.ServiceCalendars
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/** gateway-v1 `putBankCalendar` for the `exceptions` clock (BR-13, ADR-0070): when EX-07 and EX-08 are due. */
@RestController
class CalendarController(private val calendars: ServiceCalendars) {
    @PutMapping("/internal/gateway/v1/calendars/exceptions")
    fun put(
        @RequestHeader("X-FacePal-Tenant") tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = "X-FacePal-Actor-Sub", required = false) actor: String?,
        @RequestHeader(name = "X-FacePal-Checker-Sub", required = false) checker: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val answer = calendars.put(tenant, raw, actor, checker, key)
        return ResponseEntity.status(answer.status).contentType(MediaType.APPLICATION_JSON).body(answer.body)
    }
}
