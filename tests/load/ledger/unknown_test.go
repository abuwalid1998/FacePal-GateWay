package main

import (
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

var t0 = time.Date(2026, 12, 19, 10, 0, 0, 0, time.UTC)

func waited(waits ...time.Duration) []Unknown {
	var u []Unknown
	for i, w := range waits {
		at := t0.Add(time.Duration(i) * time.Second)
		u = append(u, Unknown{Entered: at, Left: at.Add(w)})
	}
	return u
}

// 4.12: an unknown iBURAQ status is resolved within 60 s for 99% of payments. The check reports
// how many payments went UNKNOWN during the run, the share resolved within 60 s and the slowest.
func TestSD412LedgerReportsHowFastUnknownStatusesWereResolved(t *testing.T) {
	s := balanced()
	s.Unknowns = waited(11*time.Second, 12*time.Second, 59*time.Second)
	r := ok(t, s)
	if r.Unknown != 3 || r.UnknownWithin60s != "100.00" || r.UnknownSlowest != "59" {
		t.Fatalf("unknown %d within %q slowest %q", r.Unknown, r.UnknownWithin60s, r.UnknownSlowest)
	}
	if len(r.Problems) != 0 {
		t.Fatalf("problems: %v", r.Problems)
	}
}

func TestSD412LedgerFailsARunBelowTheUnknownTarget(t *testing.T) {
	s := balanced()
	waits := make([]time.Duration, 0, 100)
	for i := 0; i < 98; i++ {
		waits = append(waits, 10*time.Second)
	}
	waits = append(waits, 61*time.Second, 95*time.Second) // 98% within 60 s
	s.Unknowns = waited(waits...)
	r := ok(t, s)
	if r.UnknownWithin60s != "98.00" || r.UnknownSlowest != "95" {
		t.Fatalf("within %q slowest %q", r.UnknownWithin60s, r.UnknownSlowest)
	}
	if !strings.Contains(strings.Join(r.Problems, ";"), "unknown statuses resolved within 60 s: 98.00%") {
		t.Fatalf("problems: %v", r.Problems)
	}
}

func TestSD412LedgerReportsNoShareWhenNothingWentUnknown(t *testing.T) {
	r := ok(t, balanced())
	if r.Unknown != 0 || r.UnknownWithin60s != "" || r.UnknownSlowest != "" {
		t.Fatalf("unknown %d within %q slowest %q", r.Unknown, r.UnknownWithin60s, r.UnknownSlowest)
	}
}

// The drill arms an iBURAQ fault for every n-th load payer of the run; the IBANs stay inside the
// command (no account reference is printed or written).
func TestW2ArmPicksEveryNthPayerOfTheRun(t *testing.T) {
	people := []seed.Customer{}
	for i := 1; i <= 30; i++ {
		people = append(people, seed.Customer{ID: "cus_load_" + string(rune('a'+i%26))})
	}
	got := every(people, 11, 10, 5) // customers 11..20, every 5th
	if len(got) != 2 || got[0].ID != people[10].ID || got[1].ID != people[15].ID {
		t.Fatalf("picked %v", got)
	}
	if n := len(every(people, 1, 30, 1)); n != 30 {
		t.Fatalf("every payer: %d", n)
	}
}
