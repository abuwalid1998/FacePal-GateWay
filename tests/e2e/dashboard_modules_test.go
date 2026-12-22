//go:build e2e

package e2e

import (
	"fmt"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"
)

// The dashboard modules stage U added after its first end-to-end test: the Fraud centre and
// Customers against the cell's own risk engine and FPID vault, Integrations against the engine,
// and Administration, maintenance and Notifications in the BFF's own store.

func staff(t *testing.T, bff, signinURL, name, role string) *browser {
	t.Helper()
	addUser(t, signinURL, name, []string{role}, []string{"pwd", "otp"})
	b, status, me := signIn(t, bff, name)
	if status != http.StatusOK {
		t.Fatalf("%s: %d %v", name, status, me)
	}
	return b
}

// act proposes an action and, when the bank's rules ask for a second person, has checker approve it.
func act(t *testing.T, maker, checker *browser, action, target string, params map[string]any) {
	t.Helper()
	done := maker.json("POST", "/api/actions", map[string]any{
		"action": action, "target": target, "reason": "e2e: " + action, "params": params,
	}, http.StatusCreated)
	if checker != nil {
		if done["status"] != "PENDING" {
			t.Fatalf("%s did not wait for a second person: %v", action, done)
		}
		done = checker.json("POST", "/api/actions/"+done["id"].(string)+"/approve", nil, http.StatusOK)
	}
	if done["status"] != "DONE" {
		t.Fatalf("%s: %v", action, done)
	}
}

func TestDashboardFraudCentreAndCustomers(t *testing.T) {
	bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL")
	if bff == "" || signinURL == "" {
		t.Skip("the dashboard is not running (E2E_BFF_URL, E2E_SIGNIN_URL)")
	}
	fra := staff(t, bff, signinURL, "fra.modules", "FRA")
	frm := staff(t, bff, signinURL, "frm.modules", "FRM")

	// FD-07 (ADR-0079): the analyst watches an account by the bank's reference. The list shows a
	// fingerprint only, and the next payment from that account raises an alert.
	ph := newPhone(t)
	ph.enrol()
	act(t, fra, nil, "update_watchlists", "watchlists", map[string]any{
		"entries": []any{map[string]any{"kind": "account", "value": ph.accountToken()}},
	})
	entries, _ := fra.json("GET", "/api/fraud/watchlists", nil, http.StatusOK)["entries"].([]any)
	if len(entries) != 1 || !strings.HasPrefix(entries[0].(map[string]any)["value"].(string), "acf_") {
		t.Fatalf("watchlist: %v", entries)
	}
	requestID, paymentID := posRequest(t, "12.40")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)
	watched := false
	for _, a := range items(t, fra.json("GET", "/api/fraud/alerts?type=WATCHLIST_HIT", nil, http.StatusOK)) {
		watched = watched || (a["payment_id"] == paymentID && a["watchlist_kind"] == "account")
	}
	if !watched {
		t.Fatalf("the payment %s from a watched account raised no alert", paymentID)
	}
	act(t, fra, nil, "update_watchlists", "watchlists", map[string]any{"entries": []any{}})

	// CU-02: the device shows its last use, which the vault wrote when the approval was checked.
	profile := fra.json("GET", "/api/customers/"+ph.fpid, nil, http.StatusOK)
	devices, _ := profile["devices"].([]any)
	if len(devices) == 0 || devices[0].(map[string]any)["last_used_at"] == nil {
		t.Fatalf("customer devices: %v", devices)
	}

	// FD-08 to CU-04 (ADR-0079): a limit the fraud manager lowers is the vault's ceiling at once.
	// JOD, which no other e2e payment uses.
	act(t, fra, frm, "propose_rule_change", "limits.JOD.max_payment", map[string]any{"proposed_value": "90.00", "currency": "JOD"})
	over := fra.json("POST", "/api/actions", map[string]any{
		"action": "change_customer_limits", "target": ph.fpid, "reason": "e2e: above the new ceiling",
		"params": map[string]any{"per_payment": "95.00", "per_day": "100.00", "currency": "JOD"},
	}, http.StatusCreated)
	answer := frm.json("POST", "/api/actions/"+over["id"].(string)+"/approve", nil, http.StatusOK)
	if answer["status"] != "FAILED" {
		t.Fatalf("limits above the lowered ceiling: %v", answer)
	}
}

func TestDashboardIntegrationsAdministrationAndNotifications(t *testing.T) {
	bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL")
	if bff == "" || signinURL == "" {
		t.Skip("the dashboard is not running (E2E_BFF_URL, E2E_SIGNIN_URL)")
	}
	eng := staff(t, bff, signinURL, "eng.modules", "ENG")
	eng2 := staff(t, bff, signinURL, "eng2.modules", "ENG")
	adm := staff(t, bff, signinURL, "adm.modules", "ADM")
	adm2 := staff(t, bff, signinURL, "adm2.modules", "ADM")
	ops := staff(t, bff, signinURL, "ops.modules", "OPS")

	// IN-04, IN-05 (ADR-0077): settings change with a second engineer, keep their versions, and
	// the connection test asks the bank's real connector.
	before := eng.json("GET", "/api/integrations/settings/iburaq", nil, http.StatusOK)
	version, _ := before["version"].(float64)
	act(t, eng, eng2, "change_integration", "iburaq", map[string]any{
		"version":  int(version),
		"settings": map[string]any{"participant_id": "PS-0077", "bank_bic": "SBKBPS22", "slow_after_seconds": "20"},
	})
	after := eng.json("GET", "/api/integrations/settings/iburaq", nil, http.StatusOK)
	if after["version"].(float64) != version+1 || after["settings"].(map[string]any)["slow_after_seconds"] != "20" {
		t.Fatalf("settings: %v", after)
	}
	if history := items(t, eng.json("GET", "/api/integrations/settings/iburaq/history", nil, http.StatusOK)); len(history) == 0 {
		t.Fatal("no settings history")
	}
	if tested := eng.json("GET", "/api/integrations/settings/iburaq/connection", nil, http.StatusOK); tested["ok"] != true {
		t.Fatalf("connection test: %v", tested)
	}

	// IN-08: planned maintenance shows to everyone while it is declared.
	start := time.Now().UTC().Add(time.Hour).Truncate(time.Second)
	act(t, eng, eng2, "schedule_maintenance", "connector", map[string]any{
		"starts_at": start.Format(time.RFC3339), "ends_at": start.Add(time.Hour).Format(time.RFC3339),
	})
	windows := items(t, ops.json("GET", "/api/integrations/maintenance", nil, http.StatusOK))
	if len(windows) != 1 || windows[0]["service"] != "connector" {
		t.Fatalf("maintenance: %v", windows)
	}

	// AD-07: the bank's settings, with a second administrator; the cell takes the calendar.
	act(t, adm, adm2, "change_bank_settings", "settings", map[string]any{
		"name": "Sandbox Bank B", "time_zone": "Asia/Hebron", "currencies": []string{"ILS", "JOD", "USD"},
		"business_days": []string{"SUN", "MON", "TUE", "WED", "THU"}, "holidays": []any{}, "work_start": "08:00", "work_end": "16:00",
	})
	if current, _ := adm.json("GET", "/api/admin/settings", nil, http.StatusOK)["current"].(map[string]any); current["version"].(float64) != 1 {
		t.Fatalf("bank settings: %v", current)
	}
	// AD-03, AD-05: the roles, and what was just done, in the audit log with its values.
	if roles := adm.json("GET", "/api/admin/roles", nil, http.StatusOK); len(roles) == 0 {
		t.Fatal("no roles")
	}
	if found := items(t, adm.json("GET", "/api/audit?user=u-eng-modules", nil, http.StatusOK)); len(found) == 0 {
		t.Fatal("the engineer's changes are not in the audit log")
	}
	ops.json("GET", "/api/audit", nil, http.StatusForbidden)

	// NT-01: a change that waits for a second person is a notification to those who may approve it.
	waiting := eng.json("POST", "/api/actions", map[string]any{
		"action": "schedule_maintenance", "target": "iburaq", "reason": "e2e: waits",
		"params": map[string]any{"starts_at": start.Format(time.RFC3339), "ends_at": start.Add(time.Hour).Format(time.RFC3339)},
	}, http.StatusCreated)
	note := map[string]any{}
	for deadline := time.Now().Add(20 * time.Second); note["id"] == nil; time.Sleep(500 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("no notification of %v", waiting["id"])
		}
		for _, n := range items(t, eng2.json("GET", "/api/notifications", nil, http.StatusOK)) {
			if n["object"] == waiting["id"] || strings.Contains(fmt.Sprint(n), waiting["id"].(string)) {
				note = n
			}
		}
	}
	eng2.json("POST", "/api/notifications/"+note["id"].(string)+"/acknowledge", nil, http.StatusOK)
	eng.json("POST", "/api/actions/"+waiting["id"].(string)+"/cancel", nil, http.StatusOK)
}
