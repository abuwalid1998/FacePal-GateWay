package example.facepal.pos

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the shop prints on slips: its own name and place and the terminal. */
data class Shop(val name: String, val location: String?, val terminalId: String)

/**
 * A slip of [WIDTH] columns. It carries the shop, the amount, the result and the references the
 * merchant statement and the bank dashboard use. Never the customer's number, account or name.
 */
data class Slip(val lines: List<String>) {
    val text: String get() = lines.joinToString("\n")

    companion object {
        const val WIDTH = 32
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun sale(r: SaleResult, shop: Shop, locale: Locale, zone: ZoneId): Slip = build(shop, r.at, locale, zone) {
            add(Texts["slip_sale", locale])
            pair(Texts["slip_amount", locale], r.amount.display(locale))
            pair(Texts["slip_result", locale], Texts.title(r.outcome, locale))
            r.orderReference?.let { pair(Texts["slip_order", locale], it) }
            r.requestId?.let { pair(Texts["slip_request", locale], it) }
            r.paymentId?.let { pair(Texts["slip_payment", locale], it) }
            r.endToEndId?.let { pair(Texts["slip_reference", locale], it) }
            rule()
            add(Texts[if (r.outcome == Outcome.APPROVED) "slip_footer" else "slip_footer_other", locale])
        }

        fun refund(r: RefundAnswer, shop: Shop, at: Instant, locale: Locale, zone: ZoneId): Slip = build(shop, at, locale, zone) {
            add(Texts["slip_refund", locale])
            pair(Texts["slip_amount", locale], r.amount.display(locale))
            pair(Texts["slip_refund_status", locale], Texts["${r.status}_refund", locale])
            pair(Texts["slip_payment", locale], r.paymentId)
            pair(Texts["slip_refund_id", locale], r.id)
            rule()
            add(Texts["slip_footer_other", locale])
        }

        private fun build(shop: Shop, at: Instant, locale: Locale, zone: ZoneId, body: Builder.() -> Unit): Slip {
            val b = Builder()
            b.add(shop.name)
            shop.location?.let { b.add(it) }
            b.pair(Texts["slip_terminal", locale], shop.terminalId)
            val time = TIME.format(at.atZone(zone))
            b.add(if (locale.language == "ar") Money.arabicDigits(time) else time)
            b.rule()
            b.body()
            return Slip(b.lines)
        }
    }

    private class Builder {
        val lines = mutableListOf<String>()

        /** Long text wraps at [WIDTH]; long IDs break across lines rather than being cut. */
        fun add(text: String) {
            var rest = text
            while (rest.length > WIDTH) {
                val cut = rest.lastIndexOf(' ', WIDTH).takeIf { it > 0 } ?: WIDTH
                lines += rest.substring(0, cut).trimEnd()
                rest = rest.substring(cut).trimStart()
            }
            lines += rest
        }

        fun pair(label: String, value: String) {
            val gap = WIDTH - label.length - value.length
            if (gap >= 1) {
                lines += label + " ".repeat(gap) + value
            } else {
                lines += label
                add(value.padStart(minOf(WIDTH, value.length)))
            }
        }

        fun rule() {
            lines += "-".repeat(WIDTH)
        }
    }
}
