//go:build e2e

package e2e

import (
	"crypto/rand"
	"encoding/hex"
	"net/http"
	"strings"
	"testing"
	"time"
)

var (
	notificationsURL = env("NOTIFICATIONS_URL", "http://localhost:8094")
	pushSimURL       = env("PUSH_SIM_URL", "http://localhost:8089")
)

// crockford returns a random ID body in the ULID alphabet, for IDs the gateway would mint.
func crockford(n int) string {
	const alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
	b := make([]byte, n)
	_, _ = rand.Read(b)
	for i := range b {
		b[i] = alphabet[int(b[i])%len(alphabet)]
	}
	return string(b)
}

// TestApprovalPushReachesThePhone is stage N's proof for push (docs/stages/N.md, N.2): an
// approval request reaches an Android (FCM) and an iPhone (APNs) test phone within two seconds,
// carrying only the request ID and the display line; amounts never travel in a push.
func TestApprovalPushReachesThePhone(t *testing.T) {
	random := func(n int) string {
		b := make([]byte, n)
		_, _ = rand.Read(b)
		return hex.EncodeToString(b)
	}
	phones := []struct{ platform, device, token string }{
		{"fcm", "dev_" + crockford(26), "e2e-fcm:" + random(40)},
		{"apns", "dev_" + crockford(26), random(32)},
	}
	for _, p := range phones {
		call(t, "PUT", notificationsURL+"/internal/v1/push-targets/"+p.device, "",
			map[string]any{"tenant_id": merchantBank, "platform": p.platform, "token": p.token}, 200, nil)
	}
	for _, p := range phones {
		rq := "rq_" + crockford(26)
		display := "Coffee Corner asks you to approve a payment"
		started := time.Now()
		var accepted struct {
			DeliveryID string `json:"delivery_id"`
		}
		call(t, "POST", notificationsURL+"/internal/v1/pushes", "",
			map[string]any{"id": "psh_" + crockford(26), "device_id": p.device, "request_id": rq, "display": display}, 202, &accepted)

		var inbox []map[string]any
		call(t, "GET", pushSimURL+"/admin/inbox/"+p.token+"?wait=2", "", nil, 200, &inbox)
		took := time.Since(started)
		if len(inbox) != 1 || took > 2*time.Second {
			t.Fatalf("%s: %d pushes after %s, want one within 2 s", p.platform, len(inbox), took)
		}
		got := inbox[0]
		if got["platform"] != p.platform || got["request_id"] != rq || got["display"] != display {
			t.Fatalf("%s: received %v", p.platform, got)
		}

		var d struct {
			Status   string `json:"status"`
			Attempts int    `json:"attempts"`
		}
		for end := time.Now().Add(2 * time.Second); d.Status != "DELIVERED" && time.Now().Before(end); {
			call(t, "GET", notificationsURL+"/internal/v1/deliveries/"+accepted.DeliveryID, "", nil, 200, &d)
			time.Sleep(50 * time.Millisecond)
		}
		if d.Status != "DELIVERED" || d.Attempts != 1 {
			t.Fatalf("%s: delivery %+v", p.platform, d)
		}
		t.Logf("stage N: %s push for %s on the phone in %s", p.platform, rq, took.Round(time.Millisecond))
	}

	// A display line that carries an amount is refused before anything is sent.
	req, _ := http.NewRequest("POST", notificationsURL+"/internal/v1/pushes", strings.NewReader(
		`{"id":"psh_`+crockford(26)+`","device_id":"`+phones[0].device+`","request_id":"rq_`+crockford(26)+`","display":"Pay 87.50 ILS"}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", "e2e-amount-"+random(8))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("a display with an amount: %d, want 400", resp.StatusCode)
	}
}
