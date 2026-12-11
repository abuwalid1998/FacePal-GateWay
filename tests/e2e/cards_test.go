//go:build e2e

package e2e

import (
	"testing"
	"time"
)

// Stage T (ADR-0025): a card linked through the bank's connector pays through the token service
// and the merchant's acquirer. The test plays the issuer: only it, and the card simulator that
// plays the scheme, ever see the sandbox card number.

var (
	cardsSimURL     = env("CARDS_SIM_URL", "http://localhost:8102")
	tokenServiceURL = env("TOKEN_SERVICE_URL", "http://localhost:8103")
)

// pushProvisioning is the issuer asking the scheme for the opaque payload it hands to FacePal.
func pushProvisioning(t *testing.T, scheme, number string) string {
	var out struct {
		Payload string `json:"provisioning_payload"`
	}
	call(t, "POST", cardsSimURL+"/issuer/v1/push-provisioning", "",
		map[string]string{"scheme": scheme, "card_number": number, "expiry_month": "12", "expiry_year": "2030"}, 200, &out)
	return out.Payload
}

type linkedCard struct {
	CardRef string `json:"card_ref"`
	Scheme  string `json:"scheme"`
	Last4   string `json:"last4"`
	Status  string `json:"status"`
}

func (p *phone) linkCard(scheme, number string) linkedCard {
	var c linkedCard
	url, tenant := toFPIDVault("/v1/fpids/" + p.fpid + "/cards")
	call(p.t, "POST", url, tenant, map[string]string{"scheme": scheme, "provisioning_payload": pushProvisioning(p.t, scheme, number)}, 201, &c)
	return c
}

func schemeTokens(t *testing.T, last4 string) []map[string]string {
	var out []map[string]string
	call(t, "GET", cardsSimURL+"/admin/cards/"+last4+"/tokens", "", nil, 200, &out)
	return out
}

func TestALinkedCardPaysThroughTheAcquirer(t *testing.T) {
	ph := riskPhone(t, "cus_017", 0)

	for _, tc := range []struct{ scheme, number, last4, amount string }{
		{"visa", "4111111111111111", "1111", "42.00"},
		{"mastercard", "5555555555554444", "4444", "17.25"},
	} {
		card := ph.linkCard(tc.scheme, tc.number)
		if len(card.CardRef) != 30 || card.CardRef[:4] != "ctr_" || card.Scheme != tc.scheme || card.Last4 != tc.last4 || card.Status != "ACTIVE" {
			t.Fatalf("linked %s card: %+v", tc.scheme, card)
		}

		// The phone pays with the card: its reference is the source account it signs.
		ph.token = card.CardRef
		requestID, paymentID := posRequest(t, tc.amount)
		ph.approve(requestID, 202)
		p := waitFor(t, paymentID, "CREDITED", 30*time.Second)
		if p["pos_result"] != "APPROVED" || p["amount"] != tc.amount {
			t.Fatalf("%s payment: %v", tc.scheme, p)
		}
		t.Logf("%s card %s paid %s ILS: %s credited", tc.scheme, card.CardRef, tc.amount, paymentID)

		// The token service knows the instruction by the payment ID; its answer is the outcome.
		var status map[string]any
		call(t, "POST", tokenServiceURL+"/internal/v1/card-instructions/"+paymentID+"/status-requests", "", map[string]any{}, 200, &status)
		if status["status"] != "CREDITED" {
			t.Fatalf("token service says %v", status)
		}

		// Unlinking deletes the token at the scheme, and the card can no longer pay.
		url, tenant := toFPIDVault("/v1/fpids/" + ph.fpid + "/cards/" + card.CardRef)
		call(t, "DELETE", url, tenant, nil, 204, nil)
		deadline := time.Now().Add(15 * time.Second)
		for {
			tokens := schemeTokens(t, tc.last4)
			deleted := len(tokens) > 0
			for _, tok := range tokens {
				if tok["status"] != "DEACTIVATED" {
					deleted = false
				}
			}
			if deleted {
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("%s tokens after unlink: %v", tc.scheme, tokens)
			}
			time.Sleep(200 * time.Millisecond)
		}
		next, _ := posRequest(t, "5.00")
		if out := ph.approve(next, 403); out["code"] != "FIELD_MISMATCH:source_account_ref" {
			t.Fatalf("an unlinked card answered %v", out)
		}
	}
}
