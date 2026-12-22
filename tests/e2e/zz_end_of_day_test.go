//go:build e2e

package e2e

import (
	"os"
	"strings"
	"testing"
	"time"
)

// The end of the e2e day (stage V, ADR-0034, ADR-0035). go test runs files in name order, so this
// file runs last, after every other test's payments. iBURAQ writes its reconciliation file where
// the banks' file transfer leaves it; each bank's connector forwards that file and the bank's own
// records to FacePal through the edge, in parts; reconciliation runs per bank in the cell.
func TestTheEndOfTheDayIsReconciled(t *testing.T) {
	recon, iburaqURL := os.Getenv("E2E_RECONCILIATION_URL"), os.Getenv("E2E_IBURAQ_URL")
	merchantLocal := os.Getenv("E2E_MERCHANT_CONNECTOR_LOCAL")
	if recon == "" || iburaqURL == "" || payerConnectorLocal == "" || merchantLocal == "" {
		t.Skip("reconciliation, iBURAQ or a connector is not running (tests/e2e/run.sh starts them)")
	}
	// A payment of today's to follow through: CREDITED now, FINAL once reconciled.
	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "31.20")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	now := time.Now().UTC()
	day := now.Format("2006-01-02")
	if next := now.Truncate(24 * time.Hour).Add(24 * time.Hour); next.Sub(now) < 12*time.Minute {
		// Settled in the last ten minutes of the day: carried to tomorrow's file (ADR-0034).
		t.Skip("too close to midnight UTC: today's payments would be carried to tomorrow")
	}
	call(t, "POST", iburaqURL+"/admin/reconciliation?date="+day, "", nil, 200, nil)

	for bank, local := range map[string]string{payerBank: payerConnectorLocal, merchantBank: merchantLocal} {
		for _, source := range []string{"iburaq", "bank"} {
			var f map[string]any
			call(t, "POST", local+"/local/v1/reconciliation-files", "", map[string]any{"business_date": day, "source": source}, 200, &f)
			if f["status"] != "LOADED" || !strings.HasPrefix(f["file_id"].(string), "rcf_") {
				t.Fatalf("%s %s: %v", bank, source, f)
			}
			t.Logf("%s forwarded %s: %v of %v lines kept, %v part(s)", bank, source, f["kept"], f["rows"], f["parts"])
		}
	}

	runs := map[string]map[string]any{}
	for _, bank := range []string{payerBank, merchantBank} {
		deadline := time.Now().Add(2 * time.Minute)
		for {
			var page struct {
				Items []map[string]any `json:"items"`
			}
			call(t, "GET", recon+"/internal/v1/reconciliation/runs?limit=1", bank, nil, 200, &page)
			if len(page.Items) == 1 && page.Items[0]["business_date"] == day && page.Items[0]["status"] != "RUNNING" {
				runs[bank] = page.Items[0]
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("%s: no finished run for %s: %v", bank, day, page.Items)
			}
			time.Sleep(250 * time.Millisecond)
		}
		r := runs[bank]
		if r["status"] != "MATCHED" && r["status"] != "BREAKS" {
			t.Fatalf("%s: run %v", bank, r)
		}
		t.Logf("%s %s: %v matched, %v breaks, %v carried of %v FacePal records", bank, r["status"], r["matched"], r["breaks"],
			r["carried"], r["facepal_records"])
		if r["breaks"].(float64) > 0 {
			var page struct {
				Items []map[string]any `json:"items"`
			}
			call(t, "GET", recon+"/internal/v1/reconciliation/breaks?limit=200&run_id="+r["id"].(string), bank, nil, 200, &page)
			for _, b := range page.Items {
				t.Logf("  break %v %v (%v)", b["kind"], b["payment_id"], b["reason"])
			}
		}
	}
	if runs[payerBank]["matched"].(float64) < 1 {
		t.Fatalf("nothing matched for the payer's bank: %v", runs[payerBank])
	}
	// Every payment of the e2e day is explained: the banks, iBURAQ and FacePal agree. (Card
	// payments settle through the acquirer: cardDay.)
	for bank, r := range runs {
		if r["status"] != "MATCHED" || r["breaks"].(float64) != 0 {
			t.Errorf("%s: %v breaks in a day with none seeded", bank, r["breaks"])
		}
	}
	cardDay(t, recon, day)
	p := waitFor(t, paymentID, "FINAL", 30*time.Second)
	t.Logf("%s reconciled: %v", paymentID, p["status"])

	// FINAL is "reconciled and fee billed" (ADR-0036): mer_001 is on the standard plan, 1.00%
	// of 31.20 is 0.312, billed half-even as 0.31. The payer's bank sees it on the dashboard.
	if bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL"); bff != "" && signinURL != "" {
		addUser(t, signinURL, "ops.eod", []string{"OPS"}, []string{"pwd", "otp"})
		ops, status, _ := signIn(t, bff, "ops.eod")
		if status != 200 {
			t.Fatalf("sign-in: %d", status)
		}
		if d := ops.json("GET", "/api/payments/"+paymentID, nil, 200); d["fee"] != "0.31" {
			t.Errorf("fee: %v", d["fee"])
		}
		// ADR-0037: the morning's run on the dashboard, through gateway-api to reconciliation.
		found := false
		for _, r := range items(t, ops.json("GET", "/api/reconciliation/runs", nil, 200)) {
			if r["business_date"] == day {
				found = true
				if r["status"] != "MATCHED" || r["breaks"].(float64) != 0 {
					t.Errorf("dashboard run: %v", r)
				}
				if b := items(t, ops.json("GET", "/api/reconciliation/breaks?run_id="+r["id"].(string), nil, 200)); len(b) != 0 {
					t.Errorf("dashboard breaks: %v", b)
				}
			}
		}
		if !found {
			t.Errorf("the dashboard does not list today's run")
		}
	}

	// The same file again is a repeat; FacePal keeps what it has.
	var again map[string]any
	call(t, "POST", payerConnectorLocal+"/local/v1/reconciliation-files", "", map[string]any{"business_date": day, "source": "bank"}, 200, &again)
	if again["status"] != "LOADED" {
		t.Fatalf("again: %v", again)
	}
}

// cardDay is EX-07 for cards (ADR-0078): reconciliation asks the token service, which asks the
// acquirer, what was settled today, and every card payment of the e2e day is explained by it.
func cardDay(t *testing.T, recon, day string) {
	t.Helper()
	if os.Getenv("TOKEN_SERVICE_URL") == "" {
		return
	}
	var run map[string]any
	call(t, "POST", recon+"/internal/v1/reconciliation/runs", payerBank, map[string]any{"business_date": day, "rail": "card"}, 202, &run)
	id := run["id"].(string)
	for deadline := time.Now().Add(time.Minute); run["status"] == "RUNNING"; time.Sleep(250 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("the card run did not finish: %v", run)
		}
		call(t, "GET", recon+"/internal/v1/reconciliation/runs/"+id, payerBank, nil, 200, &run)
	}
	t.Logf("%s cards %v: %v matched, %v breaks of %v FacePal records", payerBank, run["status"], run["matched"], run["breaks"], run["facepal_records"])
	if run["rail"] != "card" || run["status"] != "MATCHED" || run["matched"].(float64) < 1 {
		t.Errorf("card run: %v", run)
	}
}
