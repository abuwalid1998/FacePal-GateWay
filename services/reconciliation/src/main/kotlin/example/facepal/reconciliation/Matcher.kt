package example.facepal.reconciliation

import example.facepal.common.Money
import java.time.Instant

/** A row of an iBURAQ or bank file: ACSC or RJCT (iBURAQ), BOOKED or REJECTED (the bank). */
data class FileRecord(val amount: String, val currency: String, val status: String, val at: Instant)

/** FacePal's record from the engine: a payment the bank sent, or a refund it sent (ADR-0034). */
data class FacePalRecord(
    val kind: String,
    val paymentId: String,
    val amount: String,
    val currency: String,
    val status: String,
    val settledAt: Instant?,
)

/** One end-to-end ID across the three sets, and what earlier runs of other dates did with it. */
data class Joined(
    val endToEndId: String,
    val facepal: FacePalRecord?,
    val iburaq: FileRecord?,
    val bank: FileRecord?,
    val matchedBefore: Boolean = false,
    val brokenBefore: Boolean = false,
)

sealed interface Decision {
    data object Skip : Decision

    data object Carry : Decision

    data class Match(val finalise: Boolean) : Decision

    /** [kind]: gateway-v1 `ReconciliationBreak.kind`; [reason]: codes only. */
    data class Break(val kind: String, val reason: String) : Decision
}

/** The three-way rules (ADR-0034, design 4.4). Pure, so every case is a unit test. */
object Matcher {
    val BREAK_KINDS = listOf("missing_in_iburaq", "missing_in_facepal", "missing_in_bank", "missing_in_acquirer", "amount_differs")
    private val PAYMENT_MOVED = setOf("CREDITED", "FINAL", "REFUNDED")
    private val STILL_ASKING = setOf("SUBMITTED", "SENT", "UNKNOWN")

    private fun moved(f: FacePalRecord?) = f != null && if (f.kind == "refund") f.status == "COMPLETED" else f.status in PAYMENT_MOVED

    /**
     * [carryFrom]: the end of the business day less the carry window (10 minutes). A break an
     * earlier day already reported is not reported again: it is being worked as that day's EX-07.
     */
    fun decide(j: Joined, carryFrom: Instant): Decision {
        val d = rules(j, carryFrom)
        return if (d is Decision.Break && j.brokenBefore) Decision.Skip else d
    }

    private fun rules(j: Joined, carryFrom: Instant): Decision {
        val f = j.facepal
        val fm = moved(f)
        val im = j.iburaq?.status == "ACSC"
        val bm = j.bank?.status == "BOOKED"
        return when {
            !fm && !im && !bm -> Decision.Skip
            fm && im && bm -> compare(f!!, j.iburaq!!, j.bank!!)
            fm && !im ->
                when {
                    j.matchedBefore -> Decision.Skip
                    f!!.settledAt == null || !f.settledAt.isBefore(carryFrom) -> Decision.Carry
                    else -> Decision.Break("missing_in_iburaq", "iburaq=${j.iburaq?.status ?: "none"} bank=${j.bank?.status ?: "none"}")
                }
            im && !fm ->
                if (f != null && f.status in STILL_ASKING && !j.iburaq!!.at.isBefore(carryFrom)) {
                    Decision.Carry
                } else {
                    Decision.Break("missing_in_facepal", "facepal=${f?.status ?: "none"}")
                }
            fm && im -> Decision.Break("missing_in_bank", "bank=${j.bank?.status ?: "none"}")
            // Booked by the bank just before midnight: iBURAQ settles it in tomorrow's file.
            !j.bank!!.at.isBefore(carryFrom) -> Decision.Carry
            else -> Decision.Break("missing_in_iburaq", "iburaq=${j.iburaq?.status ?: "none"} bank=BOOKED")
        }
    }

    /**
     * The two-way rules of a card payment (ADR-0078): FacePal against the acquirer, whose row is
     * in [Joined.iburaq]'s place. Schemes settle one to three days after the authorisation, so a
     * payment is missing only when it was credited before [lateFrom].
     */
    fun decideCard(j: Joined, lateFrom: Instant): Decision {
        val f = j.facepal
        val settled = j.iburaq
        val d =
            when {
                settled != null && moved(f) -> compare(f!!, settled, settled)
                // The money moved although FacePal says the payment did not, or never sent it.
                settled != null -> Decision.Break("missing_in_facepal", "facepal=${f?.status ?: "none"}")
                f == null || f.status != "CREDITED" || j.matchedBefore -> Decision.Skip
                f.settledAt == null || !f.settledAt.isBefore(lateFrom) -> Decision.Carry
                else -> Decision.Break("missing_in_acquirer", "acquirer=none")
            }
        return if (d is Decision.Break && j.brokenBefore) Decision.Skip else d
    }

    private fun compare(f: FacePalRecord, i: FileRecord, b: FileRecord): Decision {
        if (f.currency != i.currency || f.currency != b.currency) return Decision.Break("amount_differs", "currency")
        val a = Money.of(f.amount, f.currency)
        if (a.compareTo(Money.of(i.amount, i.currency)) != 0 || a.compareTo(Money.of(b.amount, b.currency)) != 0) {
            return Decision.Break("amount_differs", "amount")
        }
        return Decision.Match(finalise = f.kind == "payment" && f.status == "CREDITED")
    }
}
