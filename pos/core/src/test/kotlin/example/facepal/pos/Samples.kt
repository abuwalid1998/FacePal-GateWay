package example.facepal.pos

import okhttp3.mockwebserver.MockResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64

object Samples {
    const val REQUEST_ID = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"
    const val PAYMENT_ID = "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"
    val NOW: Instant = Instant.parse("2026-12-10T15:42:05Z")

    /** A link shaped like the gateway's: the JWS's three parts are as long as a real ES256 link JWS. */
    val LINK: String = run {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val header = b64.encodeToString("""{"alg":"ES256","typ":"facepal-link+jws","kid":"link-key-1"}""".toByteArray())
        val payload =
            b64.encodeToString(
                (
                    """{"request_id":"$REQUEST_ID","tenant_id":"sbka","merchant_id":"mer_001","terminal_id":"term_001_01",""" +
                        """"amount":"87.50","currency":"ILS","iat":1765381325,"exp":1765381445}"""
                    ).toByteArray(),
            )
        val sig = b64.encodeToString(ByteArray(64) { it.toByte() })
        "https://pay.sandbox.facepal.example/r/$REQUEST_ID?sig=$header.$payload.$sig"
    }

    fun request(amount: String = "87.50", link: String = LINK, expires: Instant = NOW.plusSeconds(120)) = PresentedRequest(
        id = REQUEST_ID,
        paymentId = PAYMENT_ID,
        status = "CREATED",
        amount = Money(amount, "ILS"),
        linkUrl = link,
        qrPayload = link,
        ndefUri = link,
        expiresAt = expires,
    )

    fun created(amount: String = "87.50", link: String = LINK, qr: String = link, expires: Instant = NOW.plusSeconds(120)): MockResponse =
        json(
            201,
            """{"id":"$REQUEST_ID","payment_id":"$PAYMENT_ID","status":"CREATED","amount":"$amount","currency":"ILS",""" +
                """"link_url":"$link","qr_payload":"$qr","ndef_uri":"$link","expires_at":"$expires"}""",
        )

    fun result(pos: String, status: String = "CREATED", e2e: String? = null): MockResponse = json(
        200,
        """{"request_id":"$REQUEST_ID","payment_id":"$PAYMENT_ID","status":"$status","pos_result":"$pos",""" +
            (e2e?.let { "\"end_to_end_id\":\"$it\"," } ?: "") + """"amount":"87.50","currency":"ILS"}""",
    )

    fun problem(status: Int, code: String): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/problem+json")
        .setBody("""{"type":"about:blank","title":"x","status":$status,"code":"$code"}""")

    fun json(status: Int, body: String): MockResponse =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)
}

/** A clock the test moves; each read moves it on by [step] so polling loops reach their deadlines. */
class StepClock(var now: Instant = Samples.NOW, private val step: Duration = Duration.ZERO) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now.also { now = now.plus(step) }
}

class RecordingSleeper : Sleeper {
    val slept = mutableListOf<Duration>()

    override fun sleep(d: Duration) {
        slept += d
    }
}
