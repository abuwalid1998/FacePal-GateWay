package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
	"github.com/abuwalid1998/facepal-gateway/libs/go/pgtest"
	"github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

func TestMain(m *testing.M) {
	code := m.Run()
	pgtest.Stop()
	os.Exit(code)
}

type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) Now() time.Time         { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *clock) Add(d time.Duration)    { c.mu.Lock(); defer c.mu.Unlock(); c.t = c.t.Add(d) }
func newClock() *clock                  { return &clock{t: time.Date(2026, 12, 9, 10, 0, 0, 0, time.UTC)} }
func ctxb() context.Context             { return context.Background() }
func mustJSON(v any) json.RawMessage    { b, _ := json.Marshal(v); return b }
func strp(s string) *string             { return &s }
func (c *clock) Since(t time.Time) bool { return !c.Now().Before(t) }

// fakeCipher binds ciphertext to its context and never contains the plaintext.
type fakeCipher struct{ fail bool }

func (f *fakeCipher) Encrypt(_ context.Context, p, c string) (string, error) {
	if f.fail {
		return "", errors.New("vault down")
	}
	b := []byte(p)
	for i := range b {
		b[i] ^= 0x5a
	}
	return "fake:" + base64.StdEncoding.EncodeToString([]byte(c)) + ":" + base64.StdEncoding.EncodeToString(b), nil
}

func (f *fakeCipher) Decrypt(_ context.Context, enc, c string) (string, error) {
	parts := strings.Split(enc, ":")
	if f.fail || len(parts) != 3 || parts[1] != base64.StdEncoding.EncodeToString([]byte(c)) {
		return "", errors.New("wrong context")
	}
	b, _ := base64.StdEncoding.DecodeString(parts[2])
	for i := range b {
		b[i] ^= 0x5a
	}
	return string(b), nil
}

type sent struct {
	URL, Signature string
	Body           []byte
	At             time.Time
}

type recordingWebhooks struct {
	mu     sync.Mutex
	status int
	err    error
	clock  *clock
	sent   []sent
}

func (r *recordingWebhooks) Send(_ context.Context, url string, body []byte, sig string) (int, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.sent = append(r.sent, sent{url, sig, append([]byte(nil), body...), r.clock.Now()})
	return r.status, r.err
}

type fakePush struct {
	mu       sync.Mutex
	outcomes []PushOutcome // consumed in order; the last one repeats
	got      []PushMessage
	tokens   []string
}

func (f *fakePush) Push(_ context.Context, token string, m PushMessage, _ time.Time) (PushOutcome, int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.got = append(f.got, m)
	f.tokens = append(f.tokens, token)
	o := f.outcomes[0]
	if len(f.outcomes) > 1 {
		f.outcomes = f.outcomes[1:]
	}
	switch o {
	case PushDelivered:
		return o, 200, nil
	case PushUnregistered:
		return o, 410, errors.New("status 410 Unregistered")
	case PushRetry:
		return o, 503, errors.New("status 503")
	}
	return o, 400, errors.New("status 400")
}

type world struct {
	t     *testing.T
	s     *Service
	clock *clock
	hooks *recordingWebhooks
	fcm   *fakePush
	apns  *fakePush
}

func newWorld(t *testing.T, db string) *world {
	t.Helper()
	pool, err := pgxpool.New(ctxb(), pgtest.URL(t, db))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	if err := Migrate(ctxb(), pool); err != nil {
		t.Fatal(err)
	}
	if err := Migrate(ctxb(), pool); err != nil { // a second replica starting must change nothing
		t.Fatal(err)
	}
	c := newClock()
	w := &world{t: t, clock: c, hooks: &recordingWebhooks{status: 200, clock: c},
		fcm: &fakePush{outcomes: []PushOutcome{PushDelivered}}, apns: &fakePush{outcomes: []PushOutcome{PushDelivered}}}
	w.s = &Service{DB: pool, Log: slog.New(slog.NewTextHandler(io.Discard, nil)), Now: c.Now, Cipher: &fakeCipher{},
		Webhooks: w.hooks, Push: map[string]PushSender{"fcm": w.fcm, "apns": w.apns}}
	return w
}

const (
	pay1   = "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	rq1    = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	dev1   = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	dev2   = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B"
	hookTo = "https://203.0.113.10/hooks" // TEST-NET-3: public, so the URL check passes without DNS
)

var secret1 = "whsec_" + strings.Repeat("ab", 32)

func (w *world) endpoint(id string) {
	w.t.Helper()
	if _, err := w.s.PutEndpoint(ctxb(), id, EndpointIn{TenantID: "sbka", URL: hookTo, Secret: secret1}); err != nil {
		w.t.Fatal(err)
	}
}

func event(id, typ string) WebhookIn {
	return WebhookIn{ID: id, Endpoint: "merchant:mer_001", Type: typ, PaymentID: pay1, Body: mustJSON(map[string]any{
		"id": id, "type": typ, "occurred_at": "2026-12-09T10:00:00Z", "payment_id": pay1, "status": "CREDITED",
		"amount": "87.50", "currency": "ILS",
	})}
}

func (w *world) tick(channel string) int {
	w.t.Helper()
	n, err := w.s.Tick(ctxb(), channel, 50)
	if err != nil {
		w.t.Fatal(err)
	}
	return n
}

func (w *world) delivery(id string) DeliveryView {
	w.t.Helper()
	v, err := w.s.Delivery(ctxb(), id)
	if err != nil {
		w.t.Fatal(err)
	}
	return v
}

type outboxRow struct{ Topic, Type, Aggregate string }

func (w *world) outbox() ([]outboxRow, []map[string]any) {
	w.t.Helper()
	rows, err := w.s.DB.Query(ctxb(), `SELECT topic, event_type, aggregate_id, payload FROM outbox ORDER BY created_at, topic, id`) // one transaction's rows share created_at
	if err != nil {
		w.t.Fatal(err)
	}
	defer rows.Close()
	var out []outboxRow
	var payloads []map[string]any
	for rows.Next() {
		var r outboxRow
		var p string
		_ = rows.Scan(&r.Topic, &r.Type, &r.Aggregate, &p)
		m := map[string]any{}
		_ = json.Unmarshal([]byte(p), &m)
		out, payloads = append(out, r), append(payloads, m)
	}
	return out, payloads
}

func problemCode(err error) string {
	var p *Problem
	if errors.As(err, &p) {
		return p.Code
	}
	return ""
}

// N.4 done-when: a failed webhook retries on the schedule and lands in the dead-letter topic
// after the last attempt.
func TestAFailingWebhookIsRetriedThenDeadLettered(t *testing.T) {
	w := newWorld(t, "notifications_dlq")
	w.endpoint("merchant:mer_001")
	w.hooks.status = 500
	a, err := w.s.EnqueueWebhook(ctxb(), event("evt_1", "merchant.credited"))
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i <= len(WebhookBackoff); i++ {
		if n := w.tick(ChannelWebhook); n != 1 {
			t.Fatalf("attempt %d: %d sent", i+1, n)
		}
		if i < len(WebhookBackoff) {
			w.clock.Add(WebhookBackoff[i] - time.Second)
			if n := w.tick(ChannelWebhook); n != 0 {
				t.Fatalf("attempt %d came %s early", i+2, time.Second)
			}
			w.clock.Add(time.Second)
		}
	}
	w.clock.Add(24 * time.Hour)
	if n := w.tick(ChannelWebhook); n != 0 {
		t.Fatal("a failed delivery was sent again")
	}
	d := w.delivery(a.DeliveryID)
	if d.Status != "FAILED" || d.Attempts != 9 || d.LastStatus == nil || *d.LastStatus != 500 || *d.LastError != "HTTP_500" {
		t.Fatalf("record %+v", d)
	}
	if len(w.hooks.sent) != 9 {
		t.Fatalf("%d attempts", len(w.hooks.sent))
	}
	for i, s := range w.hooks.sent {
		if string(s.Body) != string(w.hooks.sent[0].Body) || s.URL != hookTo {
			t.Fatalf("attempt %d sent other bytes or elsewhere", i+1)
		}
		// Signed at send time: each attempt verifies at its own time, even hours after the first.
		if err := webhook.Verify(secret1, s.Signature, s.Body, s.At); err != nil {
			t.Fatalf("attempt %d: %v", i+1, err)
		}
	}
	rows, payloads := w.outbox()
	if len(rows) != 2 || rows[0].Type != "MERCHANT_NOTIFIED" || rows[1].Topic != TopicDLQ || rows[1].Type != "WEBHOOK_FAILED" {
		t.Fatalf("outbox %+v", rows)
	}
	notified, dlq := payloads[0], payloads[1]
	if dlq["delivery_id"] != a.DeliveryID || dlq["event_id"] != "evt_1" || dlq["attempts"] != float64(9) ||
		dlq["target"] != "merchant:mer_001" || dlq["payment_id"] != pay1 || dlq["tenant_id"] != "sbka" {
		t.Fatalf("dead letter %v", dlq)
	}
	if notified["station"] != nil || notified["webhook_attempts"] != float64(9) || notified["merchant_id"] != "mer_001" {
		t.Fatalf("merchant notified %v", notified)
	}
	for _, p := range payloads {
		if _, ok := p["body"]; ok {
			t.Fatal("an event carries the webhook body")
		}
	}
	matchesSchema(t, "notification_dlq.avsc", dlq)
	matchesSchema(t, "merchant.avsc", notified)
}

// matchesSchema checks an outbox payload against its Avro schema in contracts/events: every key
// is a field, every field without a default is present, and enum values are symbols.
func matchesSchema(t *testing.T, file string, payload map[string]any) {
	t.Helper()
	b, err := os.ReadFile("../../contracts/events/" + file)
	if err != nil {
		t.Fatal(err)
	}
	var schema struct {
		Fields []struct {
			Name    string          `json:"name"`
			Type    json.RawMessage `json:"type"`
			Default json.RawMessage `json:"default"`
		} `json:"fields"`
	}
	if err := json.Unmarshal(b, &schema); err != nil {
		t.Fatal(err)
	}
	known := map[string]bool{}
	for _, f := range schema.Fields {
		known[f.Name] = true
		v, ok := payload[f.Name]
		if !ok && f.Default == nil {
			t.Errorf("%s: %s missing", file, f.Name)
		}
		var enum struct {
			Type    string   `json:"type"`
			Symbols []string `json:"symbols"`
		}
		if json.Unmarshal(f.Type, &enum) == nil && enum.Type == "enum" {
			found := false
			for _, s := range enum.Symbols {
				found = found || s == v
			}
			if !found {
				t.Errorf("%s: %s = %v is not one of %v", file, f.Name, v, enum.Symbols)
			}
		}
	}
	for k := range payload {
		if !known[k] {
			t.Errorf("%s: %s is not in the schema", file, k)
		}
	}
}

func TestAWebhookIsAcceptedOnceAndDeliveredOnce(t *testing.T) {
	w := newWorld(t, "notifications_once")
	if _, err := w.s.EnqueueWebhook(ctxb(), event("evt_1", "merchant.credited")); problemCode(err) != "ENDPOINT_UNKNOWN" {
		t.Fatalf("unknown endpoint: %v", err)
	}
	w.endpoint("merchant:mer_001")
	a, err := w.s.EnqueueWebhook(ctxb(), event("evt_1", "merchant.credited"))
	if err != nil {
		t.Fatal(err)
	}
	again, err := w.s.EnqueueWebhook(ctxb(), event("evt_1", "merchant.credited"))
	if err != nil || again.DeliveryID != a.DeliveryID {
		t.Fatalf("repeat: %+v %v", again, err)
	}
	other := event("evt_1", "merchant.credited")
	other.Body = mustJSON(map[string]any{"id": "evt_1", "type": "merchant.credited", "amount": "1.00"})
	if _, err := w.s.EnqueueWebhook(ctxb(), other); problemCode(err) != "EVENT_CONFLICT" {
		t.Fatalf("same id, other body: %v", err)
	}
	bad := event("evt_2", "merchant.credited")
	bad.Body = mustJSON(map[string]any{"id": "evt_3", "type": "merchant.credited"})
	if _, err := w.s.EnqueueWebhook(ctxb(), bad); problemCode(err) != "INVALID_REQUEST" {
		t.Fatalf("body id differs: %v", err)
	}
	if _, err := w.s.EnqueueWebhook(ctxb(), event("evt_4", "merchant.paid_twice")); problemCode(err) != "INVALID_REQUEST" {
		t.Fatalf("unknown type: %v", err)
	}
	if n := w.tick(ChannelWebhook); n != 1 {
		t.Fatalf("%d sent", n)
	}
	w.clock.Add(time.Hour)
	if n := w.tick(ChannelWebhook); n != 0 {
		t.Fatal("delivered twice")
	}
	if d := w.delivery(a.DeliveryID); d.Status != "DELIVERED" || d.Attempts != 1 {
		t.Fatalf("record %+v", d)
	}
	_, payloads := w.outbox()
	if len(payloads) != 1 || payloads[0]["type"] != "MERCHANT_NOTIFIED" || payloads[0]["station"] != "merchant" {
		t.Fatalf("events %v", payloads)
	}
}

func TestEndpointsAreCheckedAndTheirSecretsNeverStoredReadable(t *testing.T) {
	w := newWorld(t, "notifications_endpoints")
	cases := map[string]EndpointIn{
		"plain http":     {TenantID: "sbka", URL: "http://203.0.113.10/hooks", Secret: secret1},
		"private":        {TenantID: "sbka", URL: "https://10.1.2.3/hooks", Secret: secret1},
		"metadata":       {TenantID: "sbka", URL: "https://169.254.169.254/latest", Secret: secret1},
		"loopback v6":    {TenantID: "sbka", URL: "https://[::1]/hooks", Secret: secret1},
		"credentials":    {TenantID: "sbka", URL: "https://user:pw@203.0.113.10/hooks", Secret: secret1},
		"weak secret":    {TenantID: "sbka", URL: hookTo, Secret: "whsec_short"},
		"no such bank":   {TenantID: "Not A Bank", URL: hookTo, Secret: secret1},
		"unresolvable":   {TenantID: "sbka", URL: "https://no-such-host.invalid/hooks", Secret: secret1},
		"cgnat":          {TenantID: "sbka", URL: "https://100.64.0.7/hooks", Secret: secret1},
		"mapped private": {TenantID: "sbka", URL: "https://[::ffff:10.0.0.1]/hooks", Secret: secret1},
	}
	for name, in := range cases {
		if _, err := w.s.PutEndpoint(ctxb(), "merchant:mer_001", in); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	w.endpoint("merchant:mer_001")
	if _, err := w.s.PutEndpoint(ctxb(), "merchant:mer_001", EndpointIn{TenantID: "sbkb", URL: hookTo, Secret: secret1}); problemCode(err) != "ENDPOINT_OF_ANOTHER_BANK" {
		t.Fatalf("another bank took the endpoint: %v", err)
	}
	var enc string
	_ = w.s.DB.QueryRow(ctxb(), `SELECT secret_enc FROM endpoints WHERE id = 'merchant:mer_001'`).Scan(&enc)
	if strings.Contains(enc, "whsec") || strings.Contains(enc, "abab") {
		t.Fatal("secret stored readable")
	}
	w.s.Cipher = &fakeCipher{fail: true}
	if _, err := w.s.PutEndpoint(ctxb(), "merchant:mer_002", EndpointIn{TenantID: "sbka", URL: hookTo, Secret: secret1}); problemCode(err) != "VAULT_UNAVAILABLE" {
		t.Fatalf("vault down: %v", err)
	}
	// Vault down at send time costs the merchant no attempt.
	w.s.Cipher = &fakeCipher{}
	a, _ := w.s.EnqueueWebhook(ctxb(), event("evt_9", "payment.final"))
	w.s.Cipher = &fakeCipher{fail: true}
	w.tick(ChannelWebhook)
	if d := w.delivery(a.DeliveryID); d.Attempts != 0 || d.Status != "PENDING" || len(w.hooks.sent) != 0 {
		t.Fatalf("record %+v", d)
	}
}

func (w *world) target(device, platform string) {
	w.t.Helper()
	if err := w.s.PutPushTarget(ctxb(), device, PushTargetIn{TenantID: "sbkb", Platform: platform, Token: "tok-" + platform + "-0123456789"}); err != nil {
		w.t.Fatal(err)
	}
}

// N.1: a push carries the request ID and a display line, nothing else.
func TestAPushCarriesOnlyTheRequestAndALine(t *testing.T) {
	w := newWorld(t, "notifications_push")
	in := PushIn{ID: "psh_1", DeviceID: dev1, RequestID: rq1, Display: "Corner Grocery asks you to pay"}
	if _, err := w.s.EnqueuePush(ctxb(), in); problemCode(err) != "PUSH_TARGET_UNKNOWN" {
		t.Fatalf("no target: %v", err)
	}
	w.target(dev1, "fcm")
	w.target(dev2, "apns")
	for _, display := range []string{"Pay 87.50 ILS", "Pay ٨٧٫٥٠", "Account 0123", ""} {
		bad := in
		bad.Display = display
		if _, err := w.s.EnqueuePush(ctxb(), bad); err == nil {
			t.Errorf("display %q accepted", display)
		}
	}
	a, err := w.s.EnqueuePush(ctxb(), in)
	if err != nil {
		t.Fatal(err)
	}
	b, err := w.s.EnqueuePush(ctxb(), PushIn{ID: "psh_2", DeviceID: dev2, RequestID: rq1, Display: "7-Eleven asks you to pay"})
	if err != nil {
		t.Fatal(err)
	}
	if n := w.tick(ChannelPush); n != 2 {
		t.Fatalf("%d pushed", n)
	}
	if len(w.fcm.got) != 1 || w.fcm.got[0] != (PushMessage{rq1, "Corner Grocery asks you to pay"}) || w.fcm.tokens[0] != "tok-fcm-0123456789" {
		t.Fatalf("fcm got %+v %v", w.fcm.got, w.fcm.tokens)
	}
	if len(w.apns.got) != 1 || w.apns.tokens[0] != "tok-apns-0123456789" {
		t.Fatalf("apns got %+v", w.apns.got)
	}
	for _, id := range []string{a.DeliveryID, b.DeliveryID} {
		if d := w.delivery(id); d.Status != "DELIVERED" || d.Channel != "push" {
			t.Fatalf("record %+v", d)
		}
	}
	var enc string
	_ = w.s.DB.QueryRow(ctxb(), `SELECT token_enc FROM push_targets WHERE device_id = $1`, dev1).Scan(&enc)
	if strings.Contains(enc, "tok-") {
		t.Fatal("push token stored readable")
	}
}

func TestAPushIsRetriedOnlyWhileTheCashierWaits(t *testing.T) {
	w := newWorld(t, "notifications_push_retry")
	w.target(dev1, "fcm")
	w.target(dev2, "apns")

	// Two provider errors, then through: rings within the window.
	w.fcm.outcomes = []PushOutcome{PushRetry, PushRetry, PushDelivered}
	a, _ := w.s.EnqueuePush(ctxb(), PushIn{ID: "psh_1", DeviceID: dev1, RequestID: rq1, Display: "Corner Grocery"})
	for i := 0; i < 3; i++ {
		w.tick(ChannelPush)
		w.clock.Add(PushBackoff[min(i, len(PushBackoff)-1)])
	}
	if d := w.delivery(a.DeliveryID); d.Status != "DELIVERED" || d.Attempts != 3 {
		t.Fatalf("record %+v", d)
	}

	// A provider that keeps failing: given up before the 15-second window ends.
	w.fcm.outcomes = []PushOutcome{PushRetry}
	b, _ := w.s.EnqueuePush(ctxb(), PushIn{ID: "psh_2", DeviceID: dev1, RequestID: rq1, Display: "Corner Grocery"})
	for i := 0; i < 20; i++ {
		w.tick(ChannelPush)
		w.clock.Add(time.Second)
	}
	d := w.delivery(b.DeliveryID)
	if d.Status != "FAILED" || *d.LastError != "NO_ANSWER_IN_TIME" || d.Attempts > 6 {
		t.Fatalf("record %+v", d)
	}

	// A dead token: no retry, and the device is forgotten.
	w.apns.outcomes = []PushOutcome{PushUnregistered}
	c, _ := w.s.EnqueuePush(ctxb(), PushIn{ID: "psh_3", DeviceID: dev2, RequestID: rq1, Display: "Corner Grocery"})
	w.tick(ChannelPush)
	if d := w.delivery(c.DeliveryID); d.Status != "FAILED" || *d.LastError != "UNREGISTERED" || d.Attempts != 1 {
		t.Fatalf("record %+v", d)
	}
	if _, err := w.s.EnqueuePush(ctxb(), PushIn{ID: "psh_4", DeviceID: dev2, RequestID: rq1, Display: "x"}); problemCode(err) != "PUSH_TARGET_UNKNOWN" {
		t.Fatalf("dead token kept: %v", err)
	}
	rows, payloads := w.outbox()
	if len(rows) != 2 || rows[0].Type != "PUSH_FAILED" || rows[1].Type != "PUSH_FAILED" || rows[0].Topic != TopicDLQ {
		t.Fatalf("outbox %+v", rows)
	}
	for _, p := range payloads {
		matchesSchema(t, "notification_dlq.avsc", p)
	}
}

func call(t *testing.T, h http.Handler, method, path string, headers map[string]string, body any) *httptest.ResponseRecorder {
	t.Helper()
	var rdr io.Reader
	if body != nil {
		rdr = strings.NewReader(string(mustJSON(body)))
	}
	req := httptest.NewRequest(method, path, rdr)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestTheAPIAndResendingAMerchantWebhook(t *testing.T) {
	w := newWorld(t, "notifications_api")
	h := w.s.Routes(&Stream{Hub: NewHub(10), StreamFor: time.Second, Heartbeat: time.Second})
	key := func(k string) map[string]string {
		return map[string]string{"Idempotency-Key": k, "X-FacePal-Tenant": "sbka"}
	}

	if rec := call(t, h, "PUT", "/internal/v1/endpoints/merchant:mer_001", nil, EndpointIn{TenantID: "sbka", URL: hookTo, Secret: secret1}); rec.Code != 400 {
		t.Fatalf("write without Idempotency-Key: %d", rec.Code)
	}
	rec := call(t, h, "PUT", "/internal/v1/endpoints/merchant:mer_001", key("k1"), EndpointIn{TenantID: "sbka", URL: hookTo, Secret: secret1})
	if rec.Code != 200 || strings.Contains(rec.Body.String(), "whsec") {
		t.Fatalf("endpoint: %d %s", rec.Code, rec.Body)
	}
	if rec := call(t, h, "POST", "/v1/payments/"+pay1+"/merchant-notifications", key("r0"), nil); rec.Code != 404 {
		t.Fatalf("resend before any webhook: %d", rec.Code)
	}
	rec = call(t, h, "POST", "/internal/v1/webhooks", key("evt_1"), event("evt_1", "merchant.credited"))
	if rec.Code != 202 {
		t.Fatalf("webhook: %d %s", rec.Code, rec.Body)
	}
	var acc Accepted
	_ = json.Unmarshal(rec.Body.Bytes(), &acc)
	if rec := call(t, h, "POST", "/v1/payments/"+pay1+"/merchant-notifications", key("r1"), nil); rec.Code != 409 {
		t.Fatalf("resend while pending: %d %s", rec.Code, rec.Body)
	}
	w.tick(ChannelWebhook)

	rec = call(t, h, "POST", "/v1/payments/"+pay1+"/merchant-notifications", key("r2"), nil)
	var n Notification
	_ = json.Unmarshal(rec.Body.Bytes(), &n)
	if rec.Code != 200 || n.PaymentID != pay1 || n.Delivered || n.ID == acc.DeliveryID {
		t.Fatalf("resend: %d %s", rec.Code, rec.Body)
	}
	if again := call(t, h, "POST", "/v1/payments/"+pay1+"/merchant-notifications", key("r2"), nil); again.Body.String() != rec.Body.String() {
		t.Fatal("the same Idempotency-Key gave another answer")
	}
	other := map[string]string{"Idempotency-Key": "r3", "X-FacePal-Tenant": "sbkc"}
	if rec := call(t, h, "POST", "/v1/payments/"+pay1+"/merchant-notifications", other, nil); rec.Code != 404 {
		t.Fatalf("another bank resent: %d", rec.Code)
	}
	w.tick(ChannelWebhook)
	if len(w.hooks.sent) != 2 || string(w.hooks.sent[0].Body) != string(w.hooks.sent[1].Body) {
		t.Fatal("the resend did not send the same event")
	}
	rec = call(t, h, "GET", "/internal/v1/deliveries/"+n.ID, nil, nil)
	var d DeliveryView
	_ = json.Unmarshal(rec.Body.Bytes(), &d)
	if d.Status != "DELIVERED" || d.ResendOf == nil || *d.ResendOf != acc.DeliveryID || strings.Contains(rec.Body.String(), "87.50") {
		t.Fatalf("record: %s", rec.Body)
	}
	if rec := call(t, h, "GET", "/internal/v1/deliveries/dlv_nope", nil, nil); rec.Code != 404 {
		t.Fatalf("unknown delivery: %d", rec.Code)
	}
}

func TestNewIDsAreULIDs(t *testing.T) {
	a, b := NewID("dlv", time.Now()), NewID("dlv", time.Now().Add(time.Millisecond))
	if !requestID.MatchString("rq_"+strings.TrimPrefix(a, "dlv_")) || a >= b {
		t.Fatalf("%s %s", a, b)
	}
	_ = strp
}

var _ = crypto.SignWebhook
