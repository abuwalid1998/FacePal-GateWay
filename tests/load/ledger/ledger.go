package main

import (
	"fmt"
	"sort"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
)

// Payment and Refund are the engine's rows made during the run (amounts as decimal strings).
type Payment struct{ ID, Status, Amount, Currency string }
type Refund struct{ PaymentID, Status, Amount, Currency string }

// Snapshot is everything the check reads after a run: the engine's rows, what the bank
// simulator's accounts show and what k6 counted.
type Snapshot struct {
	Payments     []Payment
	Refunds      []Refund
	PayerDebit   string // the load payers' accounts: opening balances less balances now
	PayerHeld    string // still held on the load payers' accounts
	MerchantGain string // the merchant's balance now less before the run
	K6Approved   int    // payments k6 saw APPROVED (POS poll or merchant long-poll)
	K6Refunds    int    // refunds the merchant API accepted (201)
	Unknowns     []Unknown
}

// Unknown is one payment that went UNKNOWN during the run: when it first did and when it left
// UNKNOWN (zero if it has not; the in-flight check reports that).
type Unknown struct{ Entered, Left time.Time }

// Result is the check's verdict and its counts, written next to the k6 summary.
type Result struct {
	Payments         int      `json:"payments"`
	Credited         int      `json:"credited"`
	Declined         int      `json:"declined_or_ended_without_money"`
	Late             int      `json:"credited_after_k6_stopped_waiting"`
	RefundsCompleted int      `json:"refunds_completed"`
	Moved            string   `json:"moved_net_of_refunds"`
	Unknown          int      `json:"went_unknown"`
	UnknownWithin60s string   `json:"unknown_resolved_within_60s_pct,omitempty"`
	UnknownSlowest   string   `json:"unknown_slowest_seconds,omitempty"`
	Problems         []string `json:"problems"`
}

// Money left the payer once the payment is CREDITED; FINAL and REFUNDED come after it.
var credited = map[string]bool{"CREDITED": true, "FINAL": true, "REFUNDED": true}

// States in which a payment's money may still move (design 4.5); a settled run has none.
var inFlight = map[string]bool{"CREATED": true, "AUTHORISED": true, "HELD": true, "SUBMITTED": true, "SENT": true, "UNKNOWN": true}

// Check proves no payment was lost or doubled: every payment ended, each credited one moved its
// amount exactly once from a payer to the merchant (less completed refunds), nothing is held, and
// k6 saw no approval the engine does not have.
func Check(s Snapshot) (Result, error) {
	var r Result
	var moved int64
	stuck := map[string]int{}
	for _, p := range s.Payments {
		m, err := money.Parse(p.Amount, p.Currency)
		if err != nil {
			return r, fmt.Errorf("payment %s: %w", p.ID, err)
		}
		r.Payments++
		switch {
		case credited[p.Status]:
			r.Credited++
			moved += m.Minor
		case inFlight[p.Status]:
			stuck[p.Status]++
		default:
			r.Declined++
		}
	}
	refundsInFlight := 0
	for _, f := range s.Refunds {
		m, err := money.Parse(f.Amount, f.Currency)
		if err != nil {
			return r, fmt.Errorf("refund of %s: %w", f.PaymentID, err)
		}
		switch f.Status {
		case "COMPLETED":
			r.RefundsCompleted++
			moved -= m.Minor
		case "PENDING", "SENT":
			refundsInFlight++
		}
	}
	r.Moved = money.Money{Minor: moved, Currency: "ILS"}.String()
	if n := total(stuck); n > 0 {
		r.Problems = append(r.Problems, fmt.Sprintf("%d payments still in flight (%s)", n, describe(stuck)))
	}
	if refundsInFlight > 0 {
		r.Problems = append(r.Problems, fmt.Sprintf("%d refunds still in flight", refundsInFlight))
	}
	debit, err := parse("payer debit", s.PayerDebit)
	if err != nil {
		return r, err
	}
	held, err := parse("payer held", s.PayerHeld)
	if err != nil {
		return r, err
	}
	gain, err := parse("merchant gain", s.MerchantGain)
	if err != nil {
		return r, err
	}
	if debit != moved {
		r.Problems = append(r.Problems, fmt.Sprintf("payers were debited %s but credited payments less refunds come to %s", s.PayerDebit, r.Moved))
	}
	if gain != moved {
		r.Problems = append(r.Problems, fmt.Sprintf("the merchant gained %s but credited payments less refunds come to %s", s.MerchantGain, r.Moved))
	}
	if held != 0 {
		r.Problems = append(r.Problems, fmt.Sprintf("%s still held on payer accounts", s.PayerHeld))
	}
	switch {
	case s.K6Approved > r.Credited:
		r.Problems = append(r.Problems, fmt.Sprintf("%d payments lost: k6 saw %d approved, the engine credited %d", s.K6Approved-r.Credited, s.K6Approved, r.Credited))
	default:
		r.Late = r.Credited - s.K6Approved
	}
	if s.K6Refunds != r.RefundsCompleted {
		r.Problems = append(r.Problems, fmt.Sprintf("the merchant API accepted %d refunds, %d completed", s.K6Refunds, r.RefundsCompleted))
	}
	unknown(&r, s.Unknowns)
	return r, nil
}

// UnknownTarget is design 4.12's share of unknown statuses resolved within 60 s, in hundredths of
// a percent.
const UnknownTarget = 9900

// unknown reports how fast the payments that went UNKNOWN left it. One still unknown counts as
// slower than 60 s here; the in-flight check names it as well.
func unknown(r *Result, us []Unknown) {
	r.Unknown = len(us)
	if len(us) == 0 {
		return
	}
	within := 0
	var slowest time.Duration
	for _, u := range us {
		wait := u.Left.Sub(u.Entered)
		if u.Left.IsZero() {
			continue
		}
		if wait <= 60*time.Second {
			within++
		}
		if wait > slowest {
			slowest = wait
		}
	}
	share := within * 10000 / len(us)
	r.UnknownWithin60s = fmt.Sprintf("%d.%02d", share/100, share%100)
	r.UnknownSlowest = fmt.Sprintf("%d", int(slowest.Round(time.Second)/time.Second))
	if share < UnknownTarget {
		r.Problems = append(r.Problems, fmt.Sprintf("unknown statuses resolved within 60 s: %s%% of %d (target 99%%)", r.UnknownWithin60s, len(us)))
	}
}

func parse(what, amount string) (int64, error) {
	m, err := money.Parse(amount, "ILS")
	if err != nil {
		return 0, fmt.Errorf("%s %q: %w", what, amount, err)
	}
	return m.Minor, nil
}

func total(m map[string]int) (n int) {
	for _, v := range m {
		n += v
	}
	return n
}

func describe(m map[string]int) string {
	var parts []string
	for k, v := range m {
		parts = append(parts, fmt.Sprintf("%s %d", k, v))
	}
	sort.Strings(parts)
	return strings.Join(parts, ", ")
}
