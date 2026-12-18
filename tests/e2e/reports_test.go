//go:build e2e

package e2e

import (
	"net/http"
	"os"
	"strconv"
	"testing"
	"time"
)

// lakehouse are the reports dbt builds each morning (ADR-0039, ADR-0050). The local run has no
// lakehouse, so the reconciliation service answers LAKEHOUSE_NOT_CONFIGURED and the BFF says the
// report is not built yet: that answer could only come from the reconciliation service.
var lakehouse = map[string]bool{"RP-08": true, "RP-19": true, "RP-21": true, "RP-22": true, "RP-23": true, "RP-24": true}

// RP-F1 (ADR-0050): every report the catalogue offers runs through the edge, gateway-api and the
// service that owns it (transaction engine, risk engine, FPID vault, reconciliation, or the BFF
// itself), and each answer has exactly the columns the BFF allows, or the BFF would refuse it
// as UNEXPECTED_REPORT. A payment made here shows in the engine's, the risk engine's and the
// vault's figures.
func TestDashboardReportsReachEveryOwner(t *testing.T) {
	bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL")
	if bff == "" || signinURL == "" {
		t.Skip("the dashboard is not running (E2E_BFF_URL, E2E_SIGNIN_URL)")
	}
	addUser(t, signinURL, "aud.reports", []string{"AUD"}, []string{"pwd", "otp"})

	// A customer enrols today and pays: RP-02, RP-12 and RP-28 must count them.
	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "12.30")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	auditor, status, _ := signIn(t, bff, "aud.reports")
	if status != http.StatusOK {
		t.Fatalf("sign-in: %d", status)
	}
	today := time.Now().UTC()
	period := func(id string) map[string]any {
		return map[string]any{
			"report_id": id, "from": today.AddDate(0, 0, -1).Format("2006-01-02"), "to": today.Format("2006-01-02"), "time_zone": "UTC",
		}
	}

	ran, notBuilt := 0, 0
	results := map[string]map[string]any{}
	for _, r := range items(t, auditor.json("GET", "/api/reports", nil, http.StatusOK)) {
		id, _ := r["id"].(string)
		if r["available"] != true {
			continue
		}
		if lakehouse[id] {
			out := auditor.json("POST", "/api/reports/runs", period(id), http.StatusServiceUnavailable)
			if out["code"] != "REPORT_NOT_READY" {
				t.Fatalf("%s: %v", id, out)
			}
			notBuilt++
			continue
		}
		results[id] = auditor.json("POST", "/api/reports/runs", period(id), http.StatusCreated)
		ran++
	}
	for _, id := range []string{"RP-02", "RP-12", "RP-14", "RP-15", "RP-28"} {
		if results[id] == nil {
			t.Fatalf("%s did not run; ran %d", id, ran)
		}
	}
	if notBuilt != len(lakehouse) {
		t.Fatalf("lakehouse reports answered: %d of %d", notBuilt, len(lakehouse))
	}

	// RP-02 from the transaction engine, RP-12 from the FPID vault, RP-28 from the risk engine.
	if n := sum(t, results["RP-02"], "payments"); n < 1 {
		t.Fatalf("RP-02 counts %d payments", n)
	}
	if n := sum(t, results["RP-12"], "new_fpids"); n < 1 {
		t.Fatalf("RP-12 counts %d new FPIDs", n)
	}
	if n := sum(t, results["RP-28"], "payments_checked"); n < 1 {
		t.Fatalf("RP-28 counts %d payments checked", n)
	}
	t.Logf("reports: %d ran through their owners, %d lakehouse reports not built locally", ran, notBuilt)
}

// sum adds up one count column of a run's rows (cells are strings).
func sum(t *testing.T, run map[string]any, column string) int {
	t.Helper()
	cols, _ := run["columns"].([]any)
	at := -1
	for i, c := range cols {
		if c == column {
			at = i
		}
	}
	if at < 0 {
		t.Fatalf("no column %s in %v", column, cols)
	}
	total := 0
	rows, _ := run["rows"].([]any)
	for _, row := range rows {
		cell, _ := row.([]any)[at].(string)
		n, err := strconv.Atoi(cell)
		if err != nil {
			t.Fatalf("%s cell %q", column, cell)
		}
		total += n
	}
	return total
}
