package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func (w *world) settlement(tenant, day string) (int, string) {
	w.t.Helper()
	req := httptest.NewRequest("GET", "/internal/v1/card-settlements/"+day, nil)
	req.Header.Set(tenantHeader, tenant)
	rec := httptest.NewRecorder()
	w.api.ServeHTTP(rec, req)
	return rec.Code, rec.Body.String()
}

// EX-07 (ADR-0078): a bank sees the settled payments of its own cards, once every acquirer has
// published the day, and never anything of a card.
func TestEX07SettlementIsCutToTheCardHoldersBank(t *testing.T) {
	w := newWorld(t, "token_settlement")
	today := time.Now().UTC().Format(time.DateOnly)
	if code, _ := w.settlement(issuer, today); code != 204 {
		t.Fatalf("a bank whose cards paid nobody: %d", code)
	}
	card := w.link("4111111111111111", "visa")
	paid, altered, missing := newPaymentID(), newPaymentID(), newPaymentID()
	w.arm(altered, "settle-amount:9.00")
	w.arm(missing, "settle-missing")
	for _, p := range []string{paid, altered, missing} {
		expect(t, w.instruct(instr(p, card, "10.00")), 202, "status", "SENT")
	}
	reversed := newPaymentID()
	expect(t, w.instruct(instr(reversed, card, "10.00")), 202, "status", "SENT")
	rev, _ := http.NewRequest("POST", w.sim+"/acquirer/v1/authorisations/"+reversed+"/reversals", strings.NewReader("{}"))
	rev.Header.Set("Idempotency-Key", "rev-"+reversed)
	if res, err := http.DefaultClient.Do(rev); err != nil || res.StatusCode != 200 {
		t.Fatalf("reversal: %v", err)
	}

	w.arm(today, "settlement-not-ready")
	if code, body := w.settlement(issuer, today); code != 409 || !strings.Contains(body, "SETTLEMENT_NOT_READY") {
		t.Fatalf("before the acquirer publishes: %d %s", code, body)
	}
	code, body := w.settlement(issuer, today)
	lines := strings.Split(strings.TrimSpace(body), "\n")
	if code != 200 || lines[0] != bankSettlementHeader || len(lines) != 3 {
		t.Fatalf("%d %s", code, body)
	}
	if !strings.Contains(body, "E2E"+paid[4:20]+","+paid+",10.00,ILS,") || !strings.Contains(body, altered+",9.00,ILS,") {
		t.Fatalf("lines: %s", body)
	}
	if strings.Contains(body, card) || strings.Contains(body, reversed) {
		t.Fatalf("a card reference or a reversed payment: %s", body)
	}
	// Another bank asks about the same day: not its cards.
	if code, body := w.settlement("sbkb", today); code != 204 || body != "" {
		t.Fatalf("another bank: %d %q", code, body)
	}
	if code, _ := w.settlement(issuer, "2027-13-45"); code != 400 {
		t.Fatalf("not a date: %d", code)
	}
	w.noCardNumbers()
}

func TestEX07AFileThatBreaksTheContractIsRefusedWhole(t *testing.T) {
	id := newPaymentID()
	ok := id + ",10.00,ILS,2027-03-02T01:15:00Z"
	for name, body := range map[string]string{
		"header":   "id,amount\n" + ok,
		"money":    settlementHeader + "\n" + strings.Replace(ok, "10.00", "10.0", 1),
		"time":     settlementHeader + "\n" + strings.Replace(ok, "T01:15:00Z", "", 1),
		"twice":    settlementHeader + "\n" + ok + "\n" + ok,
		"not ours": settlementHeader + "\n" + strings.Replace(ok, "pay_", "txn_", 1),
		"empty":    "",
	} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(body)) }))
		a := &Acquirer{HTTP: srv.Client()}
		if err := a.Settlement(t.Context(), srv.URL, "2027-03-02", func([]settledLine) error { return nil }); err != errSettlementInvalid {
			t.Errorf("%s: %v", name, err)
		}
		srv.Close()
	}
}
