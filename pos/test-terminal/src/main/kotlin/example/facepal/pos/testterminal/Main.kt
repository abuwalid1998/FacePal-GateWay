package example.facepal.pos.testterminal

import example.facepal.pos.EmulatorTerminal
import example.facepal.pos.LinkCheck
import example.facepal.pos.MerchantApi
import example.facepal.pos.MerchantAuth
import example.facepal.pos.Money
import example.facepal.pos.Order
import example.facepal.pos.PayerAlias
import example.facepal.pos.QrMatrix
import example.facepal.pos.RefundDesk
import example.facepal.pos.RefundOutcome
import example.facepal.pos.Sale
import example.facepal.pos.SaleEvent
import example.facepal.pos.Shop
import example.facepal.pos.Slip
import example.facepal.pos.Type4Reader
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.system.exitProcess

/**
 * facepal-test-terminal sale --amount 87.50 [--currency ILS] [--order REF] [--phone NUMBER] [--lang en|ar]
 * facepal-test-terminal refund --payment pay_... --amount 20.00 [--reason TEXT]
 *
 * Configuration (environment):
 *   POS_MERCHANT_API      merchant API base, e.g. https://sandbox.merchant.api.facepal.example
 *   POS_TERMINAL_ID       the registered terminal, e.g. term_001_01
 *   POS_CLIENT_CERT       the terminal's PKCS#12 client certificate (sandbox), with
 *   POS_CLIENT_CERT_PASSWORD_FILE  a file holding its password (never the password itself)
 *   POS_LOCAL_TENANT, POS_LOCAL_SUBJECT   a local stack without the edge (make e2e): the router's headers
 *   POS_LINK_HOSTS        link hosts to accept, comma-separated (default the sandbox host)
 *   POS_SHOP_NAME, POS_SHOP_LOCATION, POS_ZONE   what the slip prints
 *
 * Every event is one JSON line on stdout: presented, tapped (the link read back from the emulated
 * tag with real Type 4 commands), pending, result, slip, refund. The QR is drawn on stderr.
 */
fun main(args: Array<String>) {
    val cmd = args.firstOrNull() ?: usage()
    val opts = options(args.drop(1))
    val env = System.getenv()
    val base = env["POS_MERCHANT_API"] ?: usage("POS_MERCHANT_API is not set")
    val terminalId = env["POS_TERMINAL_ID"] ?: usage("POS_TERMINAL_ID is not set")
    val api = MerchantApi(base, terminalId, auth(base, env), client(env))
    val shop = Shop(env["POS_SHOP_NAME"] ?: "FacePal test terminal", env["POS_SHOP_LOCATION"], terminalId)
    val locale = Locale.forLanguageTag(opts["lang"] ?: "en")
    val zone = ZoneId.of(env["POS_ZONE"] ?: "Asia/Hebron")
    val currency = opts["currency"] ?: "ILS"
    val amount = opts["amount"]?.let { runCatching { Money(it, currency) }.getOrNull() } ?: usage("--amount like 87.50")
    when (cmd) {
        "sale" -> sale(api, shop, locale, zone, amount, opts, env)
        "refund" -> refund(api, shop, locale, zone, amount, opts)
        else -> usage()
    }
}

private fun sale(
    api: MerchantApi,
    shop: Shop,
    locale: Locale,
    zone: ZoneId,
    amount: Money,
    opts: Map<String, String>,
    env: Map<String, String>,
) {
    val alias = opts["phone"]?.let { PayerAlias.parse(it) ?: usage("--phone is not a mobile number") }
    lateinit var terminal: EmulatorTerminal
    terminal =
        EmulatorTerminal { e ->
            when (e) {
                is EmulatorTerminal.Event.Presented -> emit("tapped", "link" to Type4Reader.readLink(terminal.tag::process))
                is EmulatorTerminal.Event.Shown -> System.err.println(draw(e.qr))
                is EmulatorTerminal.Event.SentToPhone -> emit("sent_to_phone", "to" to e.maskedAlias)
                is EmulatorTerminal.Event.Printed -> emit("slip", "text" to e.slip.text)
                else -> Unit
            }
        }
    val hosts = env["POS_LINK_HOSTS"]?.split(',')?.map { it.trim() }?.toSet() ?: LinkCheck.SANDBOX
    val sale = Sale(api, terminal, LinkCheck(hosts))
    Runtime.getRuntime().addShutdownHook(Thread { sale.cancel() })
    val result =
        sale.run(Order(amount, opts["order"], alias)) { e ->
            when (e) {
                is SaleEvent.Presented ->
                    emit(
                        "presented",
                        "request_id" to e.request.id,
                        "payment_id" to e.request.paymentId,
                        "link" to e.request.linkUrl,
                        "expires_at" to e.request.expiresAt.toString(),
                    )
                is SaleEvent.StillPending -> emit("pending", "request_id" to e.request.id)
                is SaleEvent.Finished -> Unit
            }
        }
    emit(
        "result",
        "outcome" to result.outcome.name,
        "request_id" to result.requestId,
        "payment_id" to result.paymentId,
        "end_to_end_id" to result.endToEndId,
        "reason" to result.reason,
    )
    terminal.printer!!.print(Slip.sale(result, shop, locale, zone))
}

private fun refund(api: MerchantApi, shop: Shop, locale: Locale, zone: ZoneId, amount: Money, opts: Map<String, String>) {
    val payment = opts["payment"] ?: usage("--payment pay_...")
    when (val out = RefundDesk(api).refund(payment, amount, opts["reason"])) {
        is RefundOutcome.Sent -> {
            emit("refund", "refund_id" to out.refund.id, "status" to out.refund.status, "payment_id" to out.refund.paymentId)
            emit("slip", "text" to Slip.refund(out.refund, shop, Instant.now(), locale, zone).text)
        }
        is RefundOutcome.Refused -> {
            emit("refund", "refused" to out.code)
            exitProcess(3)
        }
    }
}

private fun auth(base: String, env: Map<String, String>): MerchantAuth {
    val tenant = env["POS_LOCAL_TENANT"]
    val subject = env["POS_LOCAL_SUBJECT"]
    return if (tenant != null &&
        subject != null
    ) {
        MerchantAuth.localCell(base.toHttpUrl(), tenant, subject)
    } else {
        MerchantAuth.CLIENT_CERTIFICATE
    }
}

/** The terminal's client certificate for mTLS; its password is read from a file, never from the command line. */
private fun client(env: Map<String, String>): OkHttpClient {
    val path = env["POS_CLIENT_CERT"] ?: return OkHttpClient()
    val pwFile = env["POS_CLIENT_CERT_PASSWORD_FILE"] ?: usage("POS_CLIENT_CERT_PASSWORD_FILE is not set")
    val password = File(pwFile).readText().trim().toCharArray()
    val ks = KeyStore.getInstance("PKCS12").apply { File(path).inputStream().use { load(it, password) } }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
    val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(tm), null) }
    return OkHttpClient.Builder().sslSocketFactory(ctx.socketFactory, tm).build()
}

/** Two modules per character row, with the four-module quiet zone, so a phone can scan it off a terminal window. */
fun draw(m: QrMatrix): String {
    val q = 4
    val n = m.size + 2 * q
    fun dark(x: Int, y: Int) = x - q in 0 until m.size && y - q in 0 until m.size && m[x - q, y - q]
    val sb = StringBuilder()
    for (y in 0 until n step 2) {
        for (x in 0 until n) {
            val top = dark(x, y)
            val bottom = y + 1 < n && dark(x, y + 1)
            sb.append(
                when {
                    top && bottom -> ' '
                    top -> '▄'
                    bottom -> '▀'
                    else -> '█'
                },
            )
        }
        sb.append('\n')
    }
    return sb.toString()
}

private fun emit(event: String, vararg fields: Pair<String, String?>) {
    val o =
        buildJsonObject {
            put("event", event)
            for ((k, v) in fields) if (v != null) put(k, v)
        }
    println(o.toString())
    System.out.flush()
}

private fun options(args: List<String>): Map<String, String> {
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val k = args[i]
        if (!k.startsWith("--") || i + 1 >= args.size) usage("bad option $k")
        out[k.removePrefix("--")] = args[i + 1]
        i += 2
    }
    return out
}

private fun usage(problem: String? = null): Nothing {
    problem?.let { System.err.println("facepal-test-terminal: $it") }
    System.err.println("usage: facepal-test-terminal sale --amount 87.50 [--order REF] [--phone NUMBER] [--lang en|ar]")
    System.err.println("       facepal-test-terminal refund --payment pay_... --amount 20.00 [--reason TEXT]")
    exitProcess(2)
}
