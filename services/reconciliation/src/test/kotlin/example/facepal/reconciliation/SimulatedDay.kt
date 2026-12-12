package example.facepal.reconciliation

import java.io.BufferedWriter
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * A simulated business day for one bank (stage V, V.6): [size] end-to-end IDs written as the three
 * files reconciliation reads (FacePal's export, iBURAQ's file, the bank's records), with known
 * breaks of every kind planted at fixed places. Deterministic: the same size gives the same day.
 *
 * Every 1,000th ID is a break, cycling through the ten ways a break happens in
 * ReconciliationTest; the next five of each thousand are carried payments (one in ten),
 * payments refused everywhere, matching refunds, another bank's transfers and traffic that is not
 * FacePal's. The rest are ordinary payments that match.
 */
class SimulatedDay(val size: Int, val date: LocalDate, private val dir: Path) {
    val facepal: Path = dir.resolve("facepal.csv")
    val iburaq: Path = dir.resolve("iburaq.csv")
    val bank: Path = dir.resolve("bank.csv")

    /** The seeded breaks, by end-to-end ID. */
    val expected = HashMap<String, String>()
    var normal = 0
        private set
    var refunds = 0
        private set
    var carried = 0
        private set

    private enum class Kind { NORMAL, BREAK, CARRY, REFUSED, REFUND, FOREIGN, NOT_FACEPAL }

    private val variants =
        listOf(
            "missing_in_iburaq", "missing_in_iburaq", "missing_in_iburaq",
            "missing_in_facepal", "missing_in_facepal",
            "missing_in_bank", "missing_in_bank",
            "amount_differs", "amount_differs", "amount_differs",
        )

    private fun kind(i: Int): Kind = when (i % 1000) {
        0 -> Kind.BREAK
        1 -> if ((i / 1000) % 10 == 0) Kind.CARRY else Kind.NORMAL
        2 -> Kind.REFUSED
        3 -> Kind.REFUND
        4 -> Kind.FOREIGN
        5 -> Kind.NOT_FACEPAL
        else -> Kind.NORMAL
    }

    fun write(): SimulatedDay {
        Files.createDirectories(dir)
        val tag = date.toString().replace("-", "")
        Files.newBufferedWriter(facepal).use { f ->
            Files.newBufferedWriter(iburaq).use { ib ->
                Files.newBufferedWriter(bank).use { bk ->
                    f.line(Parsers.FACEPAL_HEADER)
                    ib.line(Parsers.IBURAQ_HEADER)
                    bk.line(Parsers.BANK_HEADER)
                    for (i in 0 until size) {
                        val e2e = "FPL$tag" + "%016d".format(i)
                        val amount = BigDecimal(1 + i % 50_000).movePointLeft(2).add(BigDecimal.ONE).toPlainString()
                        val at = date.atTime(LocalTime.of(0, 0).plusSeconds(60L + i % 80_000)).toInstant(ZoneOffset.UTC).toString()
                        val day = Day(e2e, amount, at, f, ib, bk)
                        when (kind(i)) {
                            Kind.NORMAL -> {
                                day.pay()
                                day.ib()
                                day.bk()
                                normal++
                            }
                            Kind.BREAK -> {
                                val v = (i / 1000) % variants.size
                                expected[e2e] = variants[v]
                                day.plant(v)
                            }
                            Kind.CARRY -> {
                                day.pay(settled = date.atTime(23, 55).toInstant(ZoneOffset.UTC).toString())
                                day.bk()
                                carried++
                            }
                            Kind.REFUSED -> {
                                day.pay(status = "REJECTED")
                                day.ib(status = "RJCT")
                                day.bk(status = "REJECTED")
                            }
                            Kind.REFUND -> {
                                day.pay(kind = "refund", status = "COMPLETED")
                                day.ib()
                                day.bk()
                                refunds++
                            }
                            Kind.FOREIGN -> day.ib(debtor = "SBKAPS22")
                            Kind.NOT_FACEPAL -> Day("BANK" + "%011d".format(i), amount, at, f, ib, bk).ib()
                        }
                    }
                }
            }
        }
        return this
    }

    private fun BufferedWriter.line(s: String) {
        write(s)
        write("\n")
    }

    private inner class Day(
        val e2e: String,
        val amount: String,
        val at: String,
        val f: BufferedWriter,
        val ibw: BufferedWriter,
        val bkw: BufferedWriter,
    ) {
        fun pay(status: String = "CREDITED", kind: String = "payment", settled: String? = at, amount: String = this.amount) =
            f.line("$kind,pay_${e2e.takeLast(12)},$e2e,$amount,ILS,$status,${settled ?: ""}")

        fun ib(status: String = "ACSC", debtor: String = "SBKBPS22", amount: String = this.amount, currency: String = "ILS") =
            ibw.line("$e2e,TX$e2e,$debtor,SBKAPS22,$amount,$currency,$status,${if (status == "RJCT") "AC04" else ""},$at")

        fun bk(status: String = "BOOKED", amount: String = this.amount) = bkw.line("$e2e,$amount,ILS,$status,$at")

        /** The ten ways of [variants], in order. */
        fun plant(v: Int) {
            when (v) {
                0 -> {
                    pay()
                    bk()
                }
                1 -> {
                    pay()
                    ib(status = "RJCT")
                    bk()
                }
                2 -> {
                    pay(status = "REJECTED")
                    ib(status = "RJCT")
                    bk()
                }
                3 -> {
                    ib()
                    bk()
                }
                4 -> {
                    pay(status = "REJECTED")
                    ib()
                    bk()
                }
                5 -> {
                    pay()
                    ib()
                }
                6 -> {
                    pay()
                    ib()
                    bk(status = "REJECTED")
                }
                7 -> {
                    pay()
                    ib(amount = BigDecimal(amount).add(BigDecimal("0.01")).toPlainString())
                    bk()
                }
                8 -> {
                    pay()
                    ib(currency = "USD")
                    bk()
                }
                9 -> {
                    pay()
                    ib()
                    bk(amount = "2.34")
                }
            }
        }
    }
}
