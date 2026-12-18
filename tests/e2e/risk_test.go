//go:build e2e

package e2e

import (
	"testing"
	"time"
)

// Stage S: every risk band triggers its action through the real services (ADR-0023, ADR-0024).
// The payer's bank is Sandbox Bank B, whose bands are Medium from 35, High from 65, Critical
// from 85, whose ILS limit per payment is 3000.00 and which holds a new device's payment from
// 1000.00 (tenants/sbkb.yaml, ADR-0048). Each case uses a new phone, so its device is new, and its
// own customer, so its FPID has no history from the others. The customers enrol at the iBURAQ
// cap, 1000.00 a payment and 4000.00 a day (CU-04): no customer may pay more in one payment.
//
// The model is the fixed e2e model (tests/e2e/risk_model.py), not the synthetic baseline, whose
// night feature moves a score by up to 50 points: here the model's share follows the deepfake
// score the phone reports (below 0.04: 5 points, 0.04 to 0.07: 20, from 0.07: 60), so each band
// below comes from the rules plus a known share, by day and by night.

var riskEngineURL = env("RISK_ENGINE_URL", "http://localhost:8100")

// riskPhone enrols a customer of Sandbox Bank B other than the milestone payer (sim/seed), so
// these payments neither spend the milestone payer's money nor add to its FPID's history.
func riskPhone(t *testing.T, customer string, deepfake float64) *phone {
	p := newPhone(t)
	p.customer, p.token, p.deepfake = customer, "acct_tok_"+customer+"_1", deepfake
	p.perPayment, p.perDay = "1000.00", "4000.00"
	p.enrol()
	return p
}

func assessment(t *testing.T, paymentID string) map[string]any {
	var a map[string]any
	call(t, "GET", riskEngineURL+"/internal/v1/risk/assessments/"+paymentID, "", nil, 200, &a)
	return a
}

// failedChecks is three looks that do not match: the trust engine refuses each one and names the
// device, and the payment request service reports them to the risk engine (FF-08).
func failedChecks(p *phone, requestID string) {
	for i := 0; i < 3; i++ {
		if out := p.look(requestID, 0.50, 403); out["code"] != "EVIDENCE_MATCH_LOW" {
			p.t.Fatalf("a weak match answered %v", out["code"])
		}
	}
}

func payment(t *testing.T, paymentID string) map[string]any {
	var p map[string]any
	call(t, "GET", engineURL+"/v1/payments/"+paymentID, merchantBank, nil, 200, &p)
	return p
}

func TestRiskLowApproves(t *testing.T) {
	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "10.00")
	if out := ph.approve(requestID, 202); out["status"] != "AUTHORISED" {
		t.Fatalf("a low score answered %v", out)
	}
	waitFor(t, paymentID, "CREDITED", 30*time.Second)
	a := assessment(t, paymentID)
	if a["band"] != "LOW" || a["action"] != "APPROVE" || a["model_version"] != "lgbm-e2e" {
		t.Fatalf("assessment %v", a)
	}
	if reasons, _ := a["reasons"].([]any); len(reasons) > 5 {
		t.Fatalf("%d reasons, at most five", len(reasons))
	}
}

func TestRiskMediumAsksForASecondLook(t *testing.T) {
	// Three failed checks in the hour (+25, FF-08) and a model share of 20: 45, Medium.
	ph := riskPhone(t, "cus_008", 0.05)
	requestID, paymentID := posRequest(t, "87.50")
	failedChecks(ph, requestID)
	if out := ph.approve(requestID, 403); out["code"] != "STEP_UP_REQUIRED" {
		t.Fatalf("a medium score answered %v", out)
	}
	// The phone reads the request again: step_up_required and a new nonce; it signs step_up.
	if out := ph.approve(requestID, 202); out["status"] != "AUTHORISED" {
		t.Fatalf("the step-up answered %v", out)
	}
	waitFor(t, paymentID, "CREDITED", 30*time.Second)
	if a := assessment(t, paymentID); a["band"] != "MEDIUM" || a["action"] != "APPROVE" {
		t.Fatalf("assessment after the step-up %v", a)
	}
}

func TestRiskHighIsHeldForTheBank(t *testing.T) {
	decide := func(paymentID, decision string, want int) map[string]any {
		var out map[string]any
		call(t, "POST", engineURL+"/internal/v1/payments/"+paymentID+"/hold-decisions", payerBank,
			map[string]any{"decision": decision}, want, &out)
		return out
	}
	// A device seen for less than a day paying 1000.00 or more is held at least (new-device floor
	// 65); its own score (takeover +30, model 5, +10 at night) stays below the floor.
	ph := riskPhone(t, "cus_005", 0)
	requestID, paymentID := posRequest(t, "1000.00")
	if out := ph.approve(requestID, 202); out["status"] != "HELD" {
		t.Fatalf("a high score answered %v", out)
	}
	if p := payment(t, paymentID); p["status"] != "HELD" || p["pos_result"] != "PENDING" {
		t.Fatalf("held payment %v", p)
	}
	if a := assessment(t, paymentID); a["band"] != "HIGH" || a["action"] != "HOLD" || a["hold_until"] == nil ||
		!hasReason(a, "NEW_DEVICE_HIGH_VALUE") {
		t.Fatalf("assessment %v", a)
	}
	call(t, "POST", engineURL+"/internal/v1/payments/"+paymentID+"/hold-decisions", merchantBank,
		map[string]any{"decision": "release"}, 404, nil) // only the payer's bank decides
	if out := decide(paymentID, "decline", 200); out["status"] != "DECLINED" || out["reason_code"] != "RISK_HOLD_DECLINED" {
		t.Fatalf("analyst's decline %v", out)
	}

	// Released: the payment goes on to the bank, which still makes its own checks (cus_005's
	// daily limit is 100.00, so the bank refuses it; the money never moves on risk alone).
	other := riskPhone(t, "cus_005", 0)
	requestID, paymentID = posRequest(t, "1000.00")
	other.approve(requestID, 202)
	if out := decide(paymentID, "release", 200); out["status"] != "AUTHORISED" {
		t.Fatalf("analyst's release %v", out)
	}
	p := waitFor(t, paymentID, "DECLINED", 30*time.Second)
	if p["reason_code"] == "RISK_HOLD_DECLINED" || p["reason_code"] == "HOLD_EXPIRED" {
		t.Fatalf("a released payment was declined by risk: %v", p)
	}
	decide(paymentID, "decline", 409)
}

func TestRiskCriticalDeclinesAndBlocksTheDevice(t *testing.T) {
	// Three failed checks (+25), then a new device paying a new payee 1000.00 (takeover, +30,
	// FF-09) with a scan the model scores high (60): over 85, Critical.
	ph := riskPhone(t, "cus_011", 0.08)
	requestID, paymentID := posRequest(t, "1000.00")
	failedChecks(ph, requestID)
	if out := ph.approve(requestID, 403); out["code"] != "RISK_CRITICAL" {
		t.Fatalf("a critical score answered %v", out)
	}
	p := payment(t, paymentID)
	if p["status"] != "DECLINED" || p["reason_code"] != "RISK_CRITICAL" || p["pos_result"] != "DECLINED" {
		t.Fatalf("critical payment %v", p)
	}
	a := assessment(t, paymentID)
	if a["band"] != "CRITICAL" || a["device_blocked_until"] == nil ||
		!hasReason(a, "FAILED_CHECKS_1H") || !hasReason(a, "deepfake_score") {
		t.Fatalf("assessment %v", a)
	}
	// The device is blocked for 24 hours: even a small payment is declined.
	requestID, paymentID = posRequest(t, "5.00")
	if out := ph.approve(requestID, 403); out["code"] != "DEVICE_BLOCKED" {
		t.Fatalf("a blocked device answered %v", out)
	}
	if p := payment(t, paymentID); p["reason_code"] != "DEVICE_BLOCKED" {
		t.Fatalf("blocked device payment %v", p)
	}
}

func TestRiskLimitDeclines(t *testing.T) {
	ph := riskPhone(t, "cus_014", 0)
	requestID, paymentID := posRequest(t, "3500.00")
	if out := ph.approve(requestID, 403); out["code"] != "LIMIT_EXCEEDED" {
		t.Fatalf("over the bank's limit answered %v", out)
	}
	if p := payment(t, paymentID); p["status"] != "DECLINED" || p["reason_code"] != "LIMIT_EXCEEDED" {
		t.Fatalf("payment over the limit %v", p)
	}
}

// hasReason reports whether an assessment lists the rule or feature code among its reasons.
func hasReason(a map[string]any, code string) bool {
	reasons, _ := a["reasons"].([]any)
	for _, r := range reasons {
		if m, ok := r.(map[string]any); ok && m["code"] == code {
			return true
		}
	}
	return false
}
