package example.facepal.reconciliation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.time.ZoneOffset

/** Files are read strictly and refused whole (ADR-0034). */
class ParsersTest {
    private val day = LocalDate.parse("2026-12-09")
    private val ib = "end_to_end_id,tx_id,debtor_bic,creditor_bic,amount,currency,status,reason,settled_at\n"
    private val bk = "end_to_end_id,amount,currency,status,booked_at\n"

    private fun iburaq(body: String) = Parsers.iburaq((ib + body).byteInputStream(), day, ZoneOffset.UTC, "SBKBPS22").toList()

    private fun bank(body: String) = Parsers.bank((bk + body).byteInputStream(), day, ZoneOffset.UTC).toList()

    @Test
    fun `keeps only FacePal transfers the bank paid, and counts the rest`() {
        val p =
            Parsers.iburaq(
                (
                    ib +
                        "FPL20261209AAAA,TX1,SBKBPS22,SBKAPS22,23.40,ILS,ACSC,,2026-12-09T10:00:00Z\n" +
                        "FPL20261209BBBB,TX2,SBKAPS22,SBKBPS22,5.00,ILS,ACSC,,2026-12-09T10:00:01Z\n" +
                        "BANKOWN0001,TX3,SBKBPS22,SBKCPS22,9.99,ILS,ACSC,,2026-12-09T10:00:02Z\n" +
                        "FPL20261209CCCC,TX4,SBKBPS22,SBKAPS22,1.00,ILS,RJCT,AC04,2026-12-09T11:00:00Z\n"
                    ).byteInputStream(),
                day,
                ZoneOffset.UTC,
                "SBKBPS22",
            )
        val rows = p.toList()
        assertEquals(listOf("FPL20261209AAAA", "FPL20261209CCCC"), rows.map { it.endToEndId })
        assertEquals("AC04", rows[1].reason)
        assertEquals(4, p.total)
    }

    @Test
    fun `a wrong header, amount, currency, status, time or date is refused with its line`() {
        assertEquals(
            "line 1: header",
            assertThrows<FileProblem> {
                Parsers.iburaq("a,b\n".byteInputStream(), day, ZoneOffset.UTC, "X").toList()
            }.detail,
        )
        val bad =
            mapOf(
                "FPL1,T,SBKBPS22,SBKAPS22,23.4,ILS,ACSC,,2026-12-09T10:00:00Z" to "amount",
                "FPL1,T,SBKBPS22,SBKAPS22,1e3,ILS,ACSC,,2026-12-09T10:00:00Z" to "amount",
                "FPL1,T,SBKBPS22,SBKAPS22,23.40,ils,ACSC,,2026-12-09T10:00:00Z" to "currency",
                "FPL1,T,SBKBPS22,SBKAPS22,23.40,ILS,PDNG,,2026-12-09T10:00:00Z" to "status",
                "FPL1,T,SBKBPS22,SBKAPS22,23.40,ILS,ACSC,,yesterday" to "settled_at",
                "FPL1,T,SBKBPS22,SBKAPS22,23.40,ILS,ACSC,,2026-12-08T23:59:59Z" to "settled_at is not on 2026-12-09",
                "FPL1,T,SBKBPS22,SBKAPS22,23.40,ILS,ACSC,,2026-12-09T10:00:00Z,extra" to "columns",
                "FPL 1,T,SBKBPS22,SBKAPS22,23.40,ILS,ACSC,,2026-12-09T10:00:00Z" to "end_to_end_id",
            )
        for ((line, detail) in bad) {
            val e = assertThrows<FileProblem>(line) { iburaq("FPL0,T,SBKBPS22,SBKAPS22,1.00,ILS,ACSC,,2026-12-09T09:00:00Z\n$line\n") }
            assertEquals("line 3: $detail", e.detail, line)
        }
    }

    @Test
    fun `the same transfer twice is refused`() {
        val line = "FPL1,T,SBKBPS22,SBKAPS22,1.00,ILS,ACSC,,2026-12-09T09:00:00Z\n"
        assertEquals("line 3: end_to_end_id repeated", assertThrows<FileProblem> { iburaq(line + line) }.detail)
        assertEquals(
            "line 3: end_to_end_id repeated",
            assertThrows<FileProblem> {
                bank("FPL1,1.00,ILS,BOOKED,2026-12-09T09:00:00Z\n".repeat(2))
            }.detail,
        )
    }

    @Test
    fun `the bank's own records, booked or rejected`() {
        val rows = bank("FPL1,1.00,ILS,BOOKED,2026-12-09T09:00:00Z\nFPL2,2.50,USD,REJECTED,2026-12-09T09:30:00+02:00\n")
        assertEquals(listOf("BOOKED", "REJECTED"), rows.map { it.status })
        assertEquals("USD", rows[1].currency)
        assertEquals("line 2: status", assertThrows<FileProblem> { bank("FPL1,1.00,ILS,PAID,2026-12-09T09:00:00Z\n") }.detail)
    }

    @Test
    fun `FacePal's export from the engine`() {
        val rows =
            Parsers
                .facepal(
                    (
                        "kind,payment_id,end_to_end_id,amount,currency,status,settled_at\n" +
                            "payment,pay_1,FPL1,1.00,ILS,CREDITED,2026-12-09T09:00:00Z\n" +
                            "refund,pay_2,FPL2,2.00,ILS,SENT,\n"
                        ).byteInputStream(),
                ).toList()
        assertEquals(2, rows.size)
        assertEquals(null, rows[1].record.settledAt)
        assertTrue(rows.all { it.endToEndId.startsWith("FPL") })
        assertThrows<FileProblem> { Parsers.facepal("kind,payment_id\n".byteInputStream()).toList() }
    }
}
