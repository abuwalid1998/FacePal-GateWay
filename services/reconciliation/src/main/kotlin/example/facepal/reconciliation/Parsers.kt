package example.facepal.reconciliation

import example.facepal.common.Money
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** A file is refused whole, naming the first line that is wrong (ADR-0034). */
class FileProblem(val detail: String) : RuntimeException(detail)

/** A kept row of an iBURAQ or bank file. */
data class StagedRow(
    val endToEndId: String,
    val amount: String,
    val currency: String,
    val status: String,
    val reason: String?,
    val at: Instant,
)

data class FacePalRow(val endToEndId: String, val record: FacePalRecord)

/** Rows read one at a time; [total] counts every data row seen so far, kept or not. */
class ParsedFile<T>(private val rows: (ParsedFile<T>) -> Iterator<T>) : Sequence<T> {
    var total = 0
        internal set

    override fun iterator(): Iterator<T> = rows(this)
}

/**
 * The file formats (contracts/iso20022/README.md for iBURAQ's; the bank's is ADR-0034's). Every
 * field is checked: amounts are decimal strings with two digits (never parsed as floats), times
 * carry an offset and fall on the business date, and an end-to-end ID appears once.
 */
object Parsers {
    const val IBURAQ_HEADER = "end_to_end_id,tx_id,debtor_bic,creditor_bic,amount,currency,status,reason,settled_at"
    const val ACQUIRER_HEADER = "end_to_end_id,payment_id,amount,currency,settled_at"
    const val BANK_HEADER = "end_to_end_id,amount,currency,status,booked_at"
    const val FACEPAL_HEADER = "kind,payment_id,end_to_end_id,amount,currency,status,settled_at"

    /** FacePal's end-to-end IDs (Ids.endToEndId); the bank's other iBURAQ traffic is not ours. */
    const val FACEPAL_PREFIX = "FPL"

    private val E2E = Regex("^[A-Za-z0-9]{1,35}$")
    private val CURRENCY = Regex("^[A-Z]{3}$")
    private val BIC = Regex("^[A-Z0-9]{8}([A-Z0-9]{3})?$")
    private val REASON = Regex("^[A-Z0-9]{0,8}$")
    private val ID = Regex("^[A-Za-z0-9_]{1,64}$")
    private val STATUS = Regex("^[A-Z_]{1,16}$")

    fun iburaq(input: InputStream, day: LocalDate, zone: ZoneId, bankBic: String): ParsedFile<StagedRow> =
        read(input, IBURAQ_HEADER, 9) { f, n ->
            val e2e = e2e(f[0], n)
            if (!BIC.matches(f[2])) fail(n, "debtor_bic")
            if (!BIC.matches(f[3])) fail(n, "creditor_bic")
            val (amount, currency) = money(f[4], f[5], n)
            val status = f[6].takeIf { it == "ACSC" || it == "RJCT" } ?: fail(n, "status")
            if (!REASON.matches(f[7])) fail(n, "reason")
            val at = time(f[8], n, "settled_at", day, zone)
            if (f[2] == bankBic &&
                e2e.startsWith(FACEPAL_PREFIX)
            ) {
                StagedRow(e2e, amount, currency, status, f[7].ifEmpty { null }, at)
            } else {
                null
            }
        }

    fun bank(input: InputStream, day: LocalDate, zone: ZoneId): ParsedFile<StagedRow> = read(input, BANK_HEADER, 5) { f, n ->
        val e2e = e2e(f[0], n)
        val (amount, currency) = money(f[1], f[2], n)
        val status = f[3].takeIf { it == "BOOKED" || it == "REJECTED" } ?: fail(n, "status")
        val at = time(f[4], n, "booked_at", day, zone)
        if (e2e.startsWith(FACEPAL_PREFIX)) StagedRow(e2e, amount, currency, status, null, at) else null
    }

    /** One bank's settled card payments, from the token service (ADR-0078). Settled whenever the acquirer says. */
    fun acquirer(input: InputStream): ParsedFile<StagedRow> = read(input, ACQUIRER_HEADER, 5) { f, n ->
        val e2e = e2e(f[0], n)
        if (!ID.matches(f[1])) fail(n, "payment_id")
        val (amount, currency) = money(f[2], f[3], n)
        StagedRow(e2e, amount, currency, "SETTLED", null, time(f[4], n, "settled_at", null, null))
    }

    fun facepal(input: InputStream): ParsedFile<FacePalRow> = read(input, FACEPAL_HEADER, 7) { f, n ->
        val kind = f[0].takeIf { it == "payment" || it == "refund" } ?: fail(n, "kind")
        if (!ID.matches(f[1])) fail(n, "payment_id")
        val e2e = e2e(f[2], n)
        val (amount, currency) = money(f[3], f[4], n)
        if (!STATUS.matches(f[5])) fail(n, "status")
        val settled = f[6].ifEmpty { null }?.let { time(it, n, "settled_at", null, null) }
        FacePalRow(e2e, FacePalRecord(kind, f[1], amount, currency, f[5], settled))
    }

    private fun <T : Any> read(input: InputStream, header: String, columns: Int, row: (List<String>, Int) -> T?): ParsedFile<T> =
        ParsedFile { parsed ->
            val lines = input.bufferedReader().lineSequence().iterator()
            if (!lines.hasNext() || lines.next().removeSuffix("\r") != header) fail(1, "header")
            val seen = LongSet()
            var n = 1
            generateSequence {
                var out: T? = null
                while (out == null && lines.hasNext()) {
                    n++
                    val line = lines.next().removeSuffix("\r")
                    if (line.isEmpty()) fail(n, "empty line")
                    if ('"' in line) fail(n, "quotes")
                    val f = line.split(',')
                    if (f.size != columns) fail(n, "columns")
                    parsed.total++
                    out = row(f, n)
                    if (out != null && !seen.add(hash(keyOf(out)))) fail(n, "end_to_end_id repeated")
                }
                out
            }.iterator()
        }

    private fun keyOf(row: Any): String = when (row) {
        is StagedRow -> row.endToEndId
        is FacePalRow -> row.endToEndId
        else -> error("row")
    }

    private fun fail(line: Int, detail: String): Nothing = throw FileProblem("line $line: $detail")

    private fun e2e(v: String, n: Int): String = v.takeIf { E2E.matches(it) } ?: fail(n, "end_to_end_id")

    private fun money(amount: String, currency: String, n: Int): Pair<String, String> {
        if (!Money.isValidAmount(amount)) fail(n, "amount")
        if (!CURRENCY.matches(currency)) fail(n, "currency")
        return amount to currency
    }

    private fun time(v: String, n: Int, name: String, day: LocalDate?, zone: ZoneId?): Instant {
        val at = runCatching { OffsetDateTime.parse(v).toInstant() }.getOrElse { fail(n, name) }
        if (day != null && zone != null && at.atZone(zone).toLocalDate() != day) fail(n, "$name is not on $day")
        return at
    }

    /** 64-bit FNV-1a then a mixer; a false "repeated" at a million rows is about 1 in 30 million. */
    private fun hash(s: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (c in s) {
            h = h xor c.code.toLong()
            h *= 0x100000001b3L
        }
        h = h xor (h ushr 33)
        h *= -0xae502812aa7333L
        return h xor (h ushr 33)
    }
}

/** An open-addressing set of longs: a million IDs in 16 MB instead of a HashSet's hundreds. */
internal class LongSet {
    private var keys = LongArray(1 shl 12)
    private var used = BooleanArray(1 shl 12)
    private var size = 0

    fun add(k: Long): Boolean {
        if (size * 2 >= keys.size) grow()
        return put(k)
    }

    private fun put(k: Long): Boolean {
        val mask = keys.size - 1
        var i = (k xor (k ushr 29)).toInt() and mask
        while (used[i]) {
            if (keys[i] == k) return false
            i = (i + 1) and mask
        }
        used[i] = true
        keys[i] = k
        size++
        return true
    }

    private fun grow() {
        val oldKeys = keys
        val oldUsed = used
        keys = LongArray(oldKeys.size * 2)
        used = BooleanArray(oldKeys.size * 2)
        size = 0
        for (i in oldKeys.indices) if (oldUsed[i]) put(oldKeys[i])
    }
}
