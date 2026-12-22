package example.facepal.reconciliation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

/** The three-way rules of ADR-0034, one case per row of its table. */
class MatcherTest {
    private val carryFrom = Instant.parse("2026-12-09T23:50:00Z")
    private val noon = Instant.parse("2026-12-09T12:00:00Z")

    private fun pay(status: String = "CREDITED", amount: String = "10.00", currency: String = "ILS", settled: Instant? = noon) =
        FacePalRecord("payment", "pay_1", amount, currency, status, settled)

    private fun ib(status: String = "ACSC", amount: String = "10.00", currency: String = "ILS", at: Instant = noon) =
        FileRecord(amount, currency, status, at)

    private fun bk(status: String = "BOOKED", amount: String = "10.00", currency: String = "ILS", at: Instant = noon) =
        FileRecord(amount, currency, status, at)

    private fun decide(f: FacePalRecord?, i: FileRecord?, b: FileRecord?, matchedBefore: Boolean = false, brokenBefore: Boolean = false) =
        Matcher.decide(Joined("FPL1", f, i, b, matchedBefore, brokenBefore), carryFrom)

    @Test
    fun `money moved nowhere, then nothing to do`() {
        assertEquals(Decision.Skip, decide(pay("REJECTED"), ib("RJCT"), bk("REJECTED")))
        assertEquals(Decision.Skip, decide(null, ib("RJCT"), null))
        assertEquals(Decision.Skip, decide(pay("DECLINED"), null, null))
    }

    @Test
    fun `moved in all three with the same amount, then matched, and a CREDITED payment is finalised`() {
        assertEquals(Decision.Match(finalise = true), decide(pay(), ib(), bk()))
        assertEquals(Decision.Match(finalise = false), decide(pay("FINAL"), ib(), bk()), "a rerun of the day")
        assertEquals(Decision.Match(finalise = false), decide(pay("REFUNDED"), ib(), bk()))
        assertEquals(
            Decision.Match(finalise = false),
            decide(FacePalRecord("refund", "pay_1", "10.00", "ILS", "COMPLETED", noon), ib(), bk()),
        )
        assertEquals(Decision.Match(finalise = true), decide(pay(amount = "10.00"), ib(amount = "10.00"), bk(amount = "10.00")))
    }

    @Test
    fun `moved in all three with different amounts or currencies, then amount_differs`() {
        assertEquals(Decision.Break("amount_differs", "amount"), decide(pay(), ib(amount = "10.01"), bk()))
        assertEquals(Decision.Break("amount_differs", "amount"), decide(pay(), ib(), bk(amount = "1.00")))
        assertEquals(Decision.Break("amount_differs", "currency"), decide(pay(), ib(currency = "USD"), bk()))
    }

    @Test
    fun `moved in FacePal and at the bank but not in iBURAQ, then missing_in_iburaq, unless late enough to carry`() {
        assertEquals(Decision.Break("missing_in_iburaq", "iburaq=none bank=BOOKED"), decide(pay(), null, bk()))
        assertEquals(Decision.Break("missing_in_iburaq", "iburaq=RJCT bank=BOOKED"), decide(pay(), ib("RJCT"), bk()))
        assertEquals(Decision.Break("missing_in_iburaq", "iburaq=none bank=none"), decide(pay(), null, null))
        assertEquals(Decision.Carry, decide(pay(settled = Instant.parse("2026-12-09T23:55:00Z")), null, bk()))
        assertEquals(Decision.Carry, decide(pay(settled = Instant.parse("2026-12-10T00:03:00Z")), null, null))
    }

    @Test
    fun `reconciled or broken on an earlier day and not in this file, then left alone`() {
        assertEquals(Decision.Skip, decide(pay("FINAL"), null, null, matchedBefore = true))
        assertEquals(Decision.Skip, decide(pay(), null, null, brokenBefore = true))
        assertEquals(Decision.Skip, decide(null, null, bk(), brokenBefore = true), "yesterday's bank record, already a break")
        assertEquals(Decision.Skip, decide(pay(), null, bk(amount = "1.00"), brokenBefore = true))
    }

    @Test
    fun `moved in iBURAQ but not in FacePal, then missing_in_facepal with FacePal's status`() {
        assertEquals(Decision.Break("missing_in_facepal", "facepal=none"), decide(null, ib(), bk()))
        assertEquals(Decision.Break("missing_in_facepal", "facepal=REJECTED"), decide(pay("REJECTED"), ib(), null))
        assertEquals(Decision.Break("missing_in_facepal", "facepal=UNKNOWN"), decide(pay("UNKNOWN", settled = null), ib(), bk()))
        // Settled by iBURAQ just before midnight; FacePal is still asking (pacs.028): next day.
        assertEquals(Decision.Carry, decide(pay("UNKNOWN", settled = null), ib(at = Instant.parse("2026-12-09T23:58:00Z")), bk()))
    }

    @Test
    fun `moved in FacePal and iBURAQ but not at the bank, then missing_in_bank`() {
        assertEquals(Decision.Break("missing_in_bank", "bank=none"), decide(pay(), ib(), null))
        assertEquals(Decision.Break("missing_in_bank", "bank=REJECTED"), decide(pay(), ib(), bk("REJECTED")))
    }

    @Test
    fun `moved only at the bank, then missing_in_iburaq`() {
        assertEquals(Decision.Break("missing_in_iburaq", "iburaq=none bank=BOOKED"), decide(null, null, bk()))
        assertEquals(Decision.Break("missing_in_iburaq", "iburaq=RJCT bank=BOOKED"), decide(pay("REJECTED"), ib("RJCT"), bk()))
        assertEquals(Decision.Carry, decide(pay("SENT", settled = null), null, bk(at = Instant.parse("2026-12-09T23:59:00Z"))))
    }

    private fun card(f: FacePalRecord?, a: FileRecord?, matchedBefore: Boolean = false, brokenBefore: Boolean = false) =
        Matcher.decideCard(Joined("FPL1", f, a, null, matchedBefore, brokenBefore), lateFrom = Instant.parse("2026-12-09T00:00:00Z"))

    @Test
    fun `EX-07 a card payment the acquirer settled is matched, whatever day it was made`() {
        assertEquals(Decision.Match(finalise = true), card(pay(settled = noon.minusSeconds(3 * 86_400)), ib("SETTLED")))
        assertEquals(Decision.Match(finalise = false), card(pay("FINAL"), ib("SETTLED")), "a rerun of the day")
        assertEquals(Decision.Break("amount_differs", "amount"), card(pay(), ib("SETTLED", amount = "9.99")))
        assertEquals(Decision.Break("missing_in_facepal", "facepal=DECLINED"), card(pay("DECLINED"), ib("SETTLED")))
        assertEquals(Decision.Break("missing_in_facepal", "facepal=none"), card(null, ib("SETTLED")))
    }

    @Test
    fun `EX-07 a card payment not settled yet waits, and is a break once it is late`() {
        assertEquals(Decision.Carry, card(pay(), null))
        assertEquals(Decision.Break("missing_in_acquirer", "acquirer=none"), card(pay(settled = noon.minusSeconds(86_400)), null))
        assertEquals(Decision.Skip, card(pay(settled = noon.minusSeconds(86_400)), null, brokenBefore = true))
        assertEquals(Decision.Skip, card(pay(settled = noon.minusSeconds(86_400)), null, matchedBefore = true))
        assertEquals(Decision.Skip, card(pay("FINAL"), null))
        assertEquals(Decision.Skip, card(pay("UNKNOWN"), null), "the engine is still asking")
    }
}
