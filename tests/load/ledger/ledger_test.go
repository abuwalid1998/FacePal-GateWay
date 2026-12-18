package main

import (
	"strings"
	"testing"
)

func ok(t *testing.T, s Snapshot) Result {
	t.Helper()
	r, err := Check(s)
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func balanced() Snapshot {
	return Snapshot{
		Payments: []Payment{
			{ID: "pay_1", Status: "CREDITED", Amount: "1.00", Currency: "ILS"},
			{ID: "pay_2", Status: "FINAL", Amount: "2.50", Currency: "ILS"},
			{ID: "pay_3", Status: "REFUNDED", Amount: "3.25", Currency: "ILS"},
			{ID: "pay_4", Status: "DECLINED", Amount: "9.99", Currency: "ILS"},
		},
		Refunds:      []Refund{{PaymentID: "pay_3", Status: "COMPLETED", Amount: "3.25", Currency: "ILS"}},
		PayerDebit:   "3.50",
		PayerHeld:    "0.00",
		MerchantGain: "3.50",
		K6Approved:   3,
		K6Refunds:    1,
	}
}

// 4.12 RPO 0 at the level of one run: every payment k6 saw approved is credited once, and the
// money that left the payers is exactly what reached the merchant, less refunds.
func TestLedgerBalancesWhenEveryPaymentEndsOnce(t *testing.T) {
	r := ok(t, balanced())
	if len(r.Problems) != 0 {
		t.Fatalf("problems: %v", r.Problems)
	}
	if r.Moved != "3.50" || r.Credited != 3 || r.Declined != 1 || r.RefundsCompleted != 1 {
		t.Fatalf("result %+v", r)
	}
}

func TestLedgerFindsALostPayment(t *testing.T) {
	s := balanced()
	s.K6Approved = 4 // k6 saw a fourth approval that the engine never credited
	r := ok(t, s)
	if !has(r.Problems, "lost") {
		t.Fatalf("problems: %v", r.Problems)
	}
}

func TestLedgerFindsADoubleDebitAndMoneyStuckInAHold(t *testing.T) {
	s := balanced()
	s.PayerDebit = "4.50"
	s.PayerHeld = "1.00"
	r := ok(t, s)
	if !has(r.Problems, "payers were debited 4.50") || !has(r.Problems, "held") {
		t.Fatalf("problems: %v", r.Problems)
	}
}

func TestLedgerFindsMoneyThatNeverReachedTheMerchant(t *testing.T) {
	s := balanced()
	s.MerchantGain = "2.50"
	if r := ok(t, s); !has(r.Problems, "merchant gained 2.50") {
		t.Fatalf("problems: %v", r.Problems)
	}
}

func TestLedgerFindsPaymentsAndRefundsStillInFlight(t *testing.T) {
	s := balanced()
	s.Payments = append(s.Payments, Payment{ID: "pay_5", Status: "UNKNOWN", Amount: "1.00", Currency: "ILS"})
	s.Refunds = append(s.Refunds, Refund{PaymentID: "pay_2", Status: "SENT", Amount: "1.00", Currency: "ILS"})
	r := ok(t, s)
	if !has(r.Problems, "1 payments still in flight (UNKNOWN 1)") || !has(r.Problems, "1 refunds still in flight") {
		t.Fatalf("problems: %v", r.Problems)
	}
}

// A payment k6 gave up on (its 30 s wait ran out) but that the engine credited later is late, not
// lost: counted, not a problem.
func TestLedgerCountsLatePaymentsSeparately(t *testing.T) {
	s := balanced()
	s.K6Approved = 2
	r := ok(t, s)
	if len(r.Problems) != 0 || r.Late != 1 {
		t.Fatalf("result %+v", r)
	}
}

func TestLedgerRefusesAFloatAmount(t *testing.T) {
	s := balanced()
	s.Payments[0].Amount = "1.5"
	if _, err := Check(s); err == nil {
		t.Fatal("an amount with one decimal place was accepted")
	}
}

func has(list []string, part string) bool {
	for _, s := range list {
		if strings.Contains(s, part) {
			return true
		}
	}
	return false
}
