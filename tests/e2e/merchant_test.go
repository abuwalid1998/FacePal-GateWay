//go:build e2e

package e2e

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
)

var merchantAPIURL = env("MERCHANT_API_URL", "http://localhost:8099")

const merchantClient = "mer.sbka." + merchantID // named by the merchant API (ADR-0017)

// merchantCall calls merchant-v1 as the cell router forwards it for the merchant's OAuth client.
func merchantCall(t *testing.T, method, path string, body any, want int, out any) {
	t.Helper()
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, _ := http.NewRequest(method, merchantAPIURL+path, rdr)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-FacePal-Tenant", merchantBank)
	req.Header.Set("X-FacePal-Caller", "merchant")
	req.Header.Set("X-FacePal-Client", merchantClient)
	if method != "GET" {
		keys++
		req.Header.Set("Idempotency-Key", fmt.Sprintf("e2e-mer-%d-%d", time.Now().UnixNano(), keys))
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != want {
		t.Fatalf("%s %s: %d, want %d: %s", method, path, resp.StatusCode, want, raw)
	}
	if out != nil {
		if err := json.Unmarshal(raw, out); err != nil {
			t.Fatalf("%s %s: %v", method, path, err)
		}
	}
}

// awaitEvent waits for a verified webhook of one type for one payment.
func awaitEvent(t *testing.T, events <-chan webhook.Event, typ, paymentID string, within time.Duration) webhook.Event {
	t.Helper()
	deadline := time.After(within)
	for {
		select {
		case e := <-events:
			if e.Type == typ && e.PaymentID == paymentID {
				return e
			}
		case <-deadline:
			t.Fatalf("no %s webhook for %s within %s", typ, paymentID, within)
		}
	}
}

// TestMerchantCheckout is stage M's proof (docs/stages/M.md): a merchant with sandbox keys
// creates a payment through merchant-v1, learns the result by long-poll and by a signed
// webhook, and refunds it in full through iBURAQ.
func TestMerchantCheckout(t *testing.T) {
	events := make(chan webhook.Event, 64)
	var rc atomic.Pointer[webhook.Receiver] // set once the secret is known; 503 (retried) until then
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if h := rc.Load(); h != nil {
			h.ServeHTTP(w, r)
			return
		}
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer receiver.Close()

	var issued struct {
		ClientID      string `json:"client_id"`
		WebhookSecret string `json:"webhook_secret"`
	}
	call(t, "POST", merchantAPIURL+"/internal/v1/sandbox/merchants/"+merchantID+"/keys", "",
		map[string]any{"webhook_url": receiver.URL + "/hooks"}, 201, &issued)
	if issued.ClientID != merchantClient || len(issued.WebhookSecret) < 32 {
		t.Fatalf("sandbox keys: client %q", issued.ClientID)
	}
	rc.Store(&webhook.Receiver{Secret: issued.WebhookSecret, Handle: func(e webhook.Event) error { events <- e; return nil }})

	payerBefore, _ := balance(t, payerIBAN)
	merchantBefore, _ := balance(t, merchantIBAN)
	ph := newPhone(t)
	ph.enrol()

	var req struct {
		ID        string `json:"id"`
		PaymentID string `json:"payment_id"`
		LinkURL   string `json:"link_url"`
	}
	merchantCall(t, "POST", "/v1/payment-requests", map[string]any{
		"terminal_id": terminalID, "amount": "87.50", "currency": "ILS", "order_reference": "order-e2e-1",
	}, 201, &req)
	if req.LinkURL == "" {
		t.Fatalf("request without a link: %+v", req)
	}
	ph.approve(req.ID, 202)

	var result map[string]any
	start := time.Now()
	for time.Since(start) < 60*time.Second && result["pos_result"] != "APPROVED" {
		result = map[string]any{}
		merchantCall(t, "GET", "/v1/payment-requests/"+req.ID+"/result?wait=30", nil, 200, &result)
		if r := result["pos_result"]; r == "DECLINED" || r == "FAILED" {
			t.Fatalf("result: %v", result)
		}
	}
	if result["status"] != "CREDITED" || result["amount"] != "87.50" || result["order_reference"] != "order-e2e-1" {
		t.Fatalf("long-poll: %v", result)
	}

	credited := awaitEvent(t, events, "merchant.credited", req.PaymentID, 30*time.Second)
	if credited.Amount != "87.50" || credited.Currency != "ILS" || credited.OrderReference != "order-e2e-1" ||
		credited.RequestID != req.ID || credited.EndToEndID == "" {
		t.Fatalf("merchant.credited: %+v", credited)
	}
	t.Logf("stage M: %s credited, long-poll and signed webhook agree", req.PaymentID)

	var refund struct {
		ID     string `json:"id"`
		Status string `json:"status"`
	}
	merchantCall(t, "POST", "/v1/refunds", map[string]any{
		"payment_id": req.PaymentID, "amount": "87.50", "currency": "ILS", "reason": "customer returned the goods",
	}, 201, &refund)
	if refund.Status != "PENDING" {
		t.Fatalf("refund: %+v", refund)
	}
	created := awaitEvent(t, events, "refund.created", req.PaymentID, 30*time.Second)
	if created.RefundID != refund.ID || created.Amount != "87.50" {
		t.Fatalf("refund.created: %+v", created)
	}
	waitFor(t, req.PaymentID, "REFUNDED", 60*time.Second)

	payerAfter, held := balance(t, payerIBAN)
	merchantAfter, _ := balance(t, merchantIBAN)
	if payerAfter != payerBefore || merchantAfter != merchantBefore || held != "0.00" {
		t.Fatalf("after the refund: payer %s -> %s (held %s), merchant %s -> %s",
			payerBefore, payerAfter, held, merchantBefore, merchantAfter)
	}

	// More than the payment is refused; the money has all gone back.
	merchantCall(t, "POST", "/v1/refunds", map[string]any{"payment_id": req.PaymentID, "amount": "0.01", "currency": "ILS"}, 409, nil)
}
