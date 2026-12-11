package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/pgtest"
	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
	"github.com/abuwalid1998/facepal-gateway/libs/go/vaulttest"
	"github.com/abuwalid1998/facepal-gateway/services/token-service/crypto"
	"github.com/abuwalid1998/facepal-gateway/sim/cards"
)

func TestMain(m *testing.M) {
	code := m.Run()
	pgtest.Stop()
	vaulttest.Stop()
	os.Exit(code)
}

type clock struct {
	mu  sync.Mutex
	off time.Duration
}

func (c *clock) Now() time.Time      { c.mu.Lock(); defer c.mu.Unlock(); return time.Now().Add(c.off) }
func (c *clock) Add(d time.Duration) { c.mu.Lock(); defer c.mu.Unlock(); c.off += d }

var (
	mdesKeyOnce sync.Once
	mdesKey     *rsa.PrivateKey
)

// testMDESKey is generated at test time (never committed), once per test binary.
func testMDESKey(t *testing.T) *rsa.PrivateKey {
	mdesKeyOnce.Do(func() {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			t.Fatal(err)
		}
		mdesKey = k
	})
	return mdesKey
}

// flakyScheme fails Delete a set number of times, as a scheme outage would.
type flakyScheme struct {
	Scheme
	fails atomic.Int32
}

func (f *flakyScheme) Delete(ctx context.Context, ref string) error {
	if f.fails.Add(-1) >= 0 {
		return errUnavailable
	}
	return f.Scheme.Delete(ctx, ref)
}

// logBuffer collects the service's logs for the DLP scan.
type logBuffer struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (l *logBuffer) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.Write(p)
}
func (l *logBuffer) String() string { l.mu.Lock(); defer l.mu.Unlock(); return l.b.String() }

type world struct {
	t       *testing.T
	logs    *logBuffer
	s       *Service
	db      *pgxpool.Pool
	clock   *clock
	sim     string
	api     http.Handler
	visa    *flakyScheme
	results chan map[string]string
	engine  atomic.Int32 // status the fake engine answers
}

const (
	issuer   = "sbka" // the card's bank
	acquirer = "sbkc" // the merchant's bank, which acquires cards
	fpid     = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0A"
)

func newWorld(t *testing.T, db string) *world {
	t.Helper()
	pool, err := pgxpool.New(context.Background(), pgtest.URL(t, db))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	for i := 0; i < 2; i++ { // a second replica starting must change nothing
		if err := Migrate(context.Background(), pool); err != nil {
			t.Fatal(err)
		}
	}
	v := vaulttest.TransitKey(t, "token-service")
	w := &world{t: t, db: pool, clock: &clock{}, results: make(chan map[string]string, 20), logs: &logBuffer{}}
	w.engine.Store(204)

	secret := make([]byte, 32)
	_, _ = rand.Read(secret)
	apiKey := hex.EncodeToString(secret[:8])
	key := testMDESKey(t)

	var api http.Handler
	tokenSrv := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) { api.ServeHTTP(rw, r) }))
	t.Cleanup(tokenSrv.Close)
	sim := cards.New(cards.Config{VTSAPIKey: apiKey, VTSSecret: secret, MDESConsumerKey: "facepal-sandbox", MDESKey: &key.PublicKey,
		NotifyVTS: tokenSrv.URL + "/v1/schemes/visa/notifications", NotifyMDES: tokenSrv.URL + "/v1/schemes/mastercard/notifications"})
	simSrv := httptest.NewServer(sim.Routes())
	t.Cleanup(simSrv.Close)
	w.sim = simSrv.URL

	engine := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		var m map[string]string
		_ = json.NewDecoder(r.Body).Decode(&m)
		if r.Header.Get("Idempotency-Key") != "crd-"+m["payment_id"] {
			rw.WriteHeader(400)
			return
		}
		code := int(w.engine.Load())
		if code/100 == 2 {
			w.results <- m
		}
		rw.WriteHeader(code)
	}))
	t.Cleanup(engine.Close)

	client := &http.Client{Timeout: 2 * time.Second}
	w.visa = &flakyScheme{Scheme: &VTS{BaseURL: simSrv.URL, APIKey: apiKey, Secret: secret, ClientID: "facepal", HTTP: client, Now: time.Now}}
	w.s = &Service{
		DB: pool, Log: logging.New(w.logs, serviceName), Now: w.clock.Now, Lease: 30 * time.Second,
		Cipher: &crypto.Transit{Address: v.Address, TokenFile: v.TokenFile, Key: "token-service"},
		Schemes: map[string]Scheme{
			"visa": w.visa,
			"mastercard": &MDES{BaseURL: simSrv.URL, TokenRequestorID: "50123456789", HTTP: client,
				Signer: schemeauth.OAuth1{ConsumerKey: "facepal-sandbox", Key: key, Now: time.Now}},
		},
		Acquirer: &Acquirer{HTTP: &http.Client{Timeout: 500 * time.Millisecond}},
		AcquirerURL: func(tenant string) string {
			if tenant == acquirer {
				return simSrv.URL + "/acquirer"
			}
			return ""
		},
		Results: engine.URL + "/internal/v1/card-results", ResultsHTTP: client,
		VTSSecret: secret,
	}
	api = w.s.Routes()
	w.api = api
	return w
}

type resp struct {
	code int
	body map[string]any
}

func (w *world) call(method, path string, headers map[string]string, body any) resp {
	w.t.Helper()
	var rdr io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rdr = bytes.NewReader(b)
	}
	req := httptest.NewRequest(method, path, rdr)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	w.api.ServeHTTP(rec, req)
	out := resp{code: rec.Code}
	_ = json.Unmarshal(rec.Body.Bytes(), &out.body)
	return out
}

func (w *world) simCall(method, path string, body any) *http.Response {
	w.t.Helper()
	b, _ := json.Marshal(body)
	r, err := http.NewRequest(method, w.sim+path, bytes.NewReader(b))
	if err != nil {
		w.t.Fatal(err)
	}
	r.Header.Set("Content-Type", "application/json")
	res, err := http.DefaultClient.Do(r)
	if err != nil {
		w.t.Fatal(err)
	}
	w.t.Cleanup(func() { _ = res.Body.Close() })
	return res
}

// provision plays the issuer: it asks the scheme for a push-provisioning payload. The card
// number exists only in this call and the simulator.
func (w *world) provision(number, scheme string) string {
	w.t.Helper()
	res := w.simCall("POST", "/issuer/v1/push-provisioning", map[string]string{"scheme": scheme, "card_number": number,
		"expiry_month": "12", "expiry_year": "2030"})
	var out map[string]string
	_ = json.NewDecoder(res.Body).Decode(&out)
	if res.StatusCode != 200 || out["provisioning_payload"] == "" {
		w.t.Fatalf("push provisioning: %d", res.StatusCode)
	}
	return out["provisioning_payload"]
}

func (w *world) arm(key, scenario string) {
	w.t.Helper()
	if res := w.simCall("POST", "/admin/scenarios", map[string]any{"key": key, "scenario": scenario, "times": 1}); res.StatusCode/100 != 2 {
		w.t.Fatalf("arming %s: %d", scenario, res.StatusCode)
	}
}

func (w *world) tokenise(key, scheme, payload string) resp {
	return w.call("POST", "/internal/v1/cards", map[string]string{"Idempotency-Key": key},
		map[string]string{"tenant_id": issuer, "fpid": fpid, "scheme": scheme, "provisioning_payload": payload})
}

func (w *world) link(number, scheme string) string {
	w.t.Helper()
	r := w.tokenise("link-"+hex.EncodeToString(randBytes(8)), scheme, w.provision(number, scheme))
	if r.code != 201 {
		w.t.Fatalf("tokenise %s: %d %v", scheme, r.code, r.body)
	}
	return r.body["card_ref"].(string)
}

func randBytes(n int) []byte { b := make([]byte, n); _, _ = rand.Read(b); return b }

var payN atomic.Int64

func newPaymentID() string {
	return NewID("pay", time.Now().Add(time.Duration(payN.Add(1))*time.Millisecond))
}

func instr(payment, card, amount string) map[string]any {
	return map[string]any{"payment_id": payment, "end_to_end_id": "E2E" + payment[4:20], "card_ref": card,
		"payer_tenant_id": issuer, "amount": amount, "currency": "ILS",
		"merchant": map[string]string{"id": "mer_coffee", "name": "Coffee Corner", "acquirer_tenant_id": acquirer, "terminal_id": "T-01"}}
}

func (w *world) instruct(in map[string]any) resp {
	return w.call("POST", "/internal/v1/card-instructions", map[string]string{"Idempotency-Key": "ins-" + in["payment_id"].(string)}, in)
}

func (w *world) status(payment string) resp {
	return w.call("POST", "/internal/v1/card-instructions/"+payment+"/status-requests", map[string]string{"Idempotency-Key": "inq-1-" + payment}, nil)
}

func (w *world) cancel(payment string) resp {
	return w.call("POST", "/internal/v1/card-instructions/"+payment+"/cancellations", map[string]string{"Idempotency-Key": "cxl-" + payment}, nil)
}

// simTokens lists the scheme tokens of a sandbox card (by its last four digits).
func (w *world) simTokens(last4 string) []map[string]string {
	w.t.Helper()
	res, err := http.Get(w.sim + "/admin/cards/" + last4 + "/tokens")
	if err != nil {
		w.t.Fatal(err)
	}
	defer func() { _ = res.Body.Close() }()
	var out []map[string]string
	_ = json.NewDecoder(res.Body).Decode(&out)
	return out
}

func (w *world) schemeStatus(ref, status string) {
	w.t.Helper()
	if res := w.simCall("POST", "/admin/tokens/"+ref+"/status", map[string]string{"status": status}); res.StatusCode != 204 {
		w.t.Fatalf("scheme status %s: %d", status, res.StatusCode)
	}
}

func expect(t *testing.T, r resp, code int, field, want string) {
	t.Helper()
	if r.code != code || (field != "" && r.body[field] != want) {
		t.Fatalf("got %d %v, want %d %s=%s", r.code, r.body, code, field, want)
	}
}

var digitRun = regexp.MustCompile(`[0-9]{13,19}`)

// noCardNumbers is the DLP rule (ADR-0025, 7(b)) applied to this service's own database and
// logs: no Luhn-valid 13 to 19 digit run in any row of any table, or in any log line.
func (w *world) noCardNumbers() {
	w.t.Helper()
	logs := w.logs.String()
	if !strings.Contains(logs, "card tokenised") {
		w.t.Fatal("no logs to scan")
	}
	for _, run := range digitRun.FindAllString(logs, -1) {
		if cards.Luhn(run) {
			w.t.Fatal("the logs hold a card-like number")
		}
	}
	for _, table := range []string{"cards", "instructions", "idempotency_keys"} {
		rows, err := w.db.Query(context.Background(), "SELECT t::text FROM "+table+" t")
		if err != nil {
			w.t.Fatal(err)
		}
		n := 0
		var hits []string
		for rows.Next() {
			var s string
			if err := rows.Scan(&s); err != nil {
				rows.Close()
				w.t.Fatal(err)
			}
			n++
			for _, loc := range digitRun.FindAllStringIndex(s, -1) {
				if cards.Luhn(s[loc[0]:loc[1]]) { // report where, never the digits
					from, to := max(0, loc[0]-30), min(len(s), loc[1]+10)
					hits = append(hits, s[from:loc[0]]+"<"+strings.Repeat("#", loc[1]-loc[0])+">"+s[loc[1]:to])
				}
			}
		}
		rows.Close()
		if len(hits) > 0 {
			w.t.Fatalf("%s holds card-like numbers: %v", table, hits)
		}
		if n == 0 && table != "idempotency_keys" {
			w.t.Fatalf("%s is empty: the scan proves nothing", table)
		}
	}
}

func TestVisaCardLifecycle(t *testing.T) {
	w := newWorld(t, "token_visa")
	payload := w.provision("4111111111111111", "visa")
	r := w.tokenise("link-1", "visa", payload)
	expect(t, r, 201, "status", "ACTIVE")
	card := r.body["card_ref"].(string)
	if !cardRe.MatchString(card) || r.body["last4"] != "1111" || r.body["token_expires"] != "2029-11" || r.body["tenant_id"] != issuer {
		t.Fatalf("card %v", r.body)
	}
	expect(t, w.tokenise("link-1", "visa", payload), 201, "card_ref", card) // a repeat
	expect(t, w.tokenise("link-1", "visa", payload+"x"), 409, "code", "IDEMPOTENCY_CONFLICT")
	expect(t, w.call("POST", "/internal/v1/cards", nil, map[string]string{}), 400, "code", "IDEMPOTENCY_KEY_REQUIRED")

	var enc string
	if err := w.db.QueryRow(context.Background(), `SELECT scheme_ref_enc FROM cards WHERE card_ref = $1`, card).Scan(&enc); err != nil || !strings.HasPrefix(enc, "vault:v1:") {
		t.Fatalf("scheme reference not encrypted: %q %v", enc, err)
	}

	expect(t, w.call("GET", "/internal/v1/cards/"+card, map[string]string{tenantHeader: issuer}, nil), 200, "status", "ACTIVE")
	expect(t, w.call("GET", "/internal/v1/cards/"+card, map[string]string{tenantHeader: "sbkb"}, nil), 404, "code", "CARD_NOT_FOUND")

	// Pay: approved by the acquirer, SENT, then CREDITED reported to the engine.
	pay := newPaymentID()
	in := instr(pay, card, "25.00")
	r = w.instruct(in)
	expect(t, r, 202, "status", "SENT")
	if code, _ := r.body["authorisation_code"].(string); len(code) != 6 {
		t.Fatalf("authorisation code %v", r.body)
	}
	expect(t, w.instruct(in), 202, "status", "SENT") // the engine's retry
	in2 := instr(pay, card, "26.00")
	expect(t, w.instruct(in2), 409, "code", "IDEMPOTENCY_CONFLICT")
	expect(t, w.status(pay), 200, "status", "CREDITED")
	w.s.Tick(context.Background())
	select {
	case m := <-w.results:
		if m["payment_id"] != pay || m["status"] != "CREDITED" || m["end_to_end_id"] != in["end_to_end_id"] {
			t.Fatalf("card result %v", m)
		}
	default:
		t.Fatal("no card result reported")
	}
	expect(t, w.instruct(in), 200, "status", "CREDITED")
	expect(t, w.cancel(pay), 200, "status", "CREDITED") // approved: nothing to cancel

	// The issuer suspends the token; Visa tells FacePal; the card stops paying until resumed.
	toks := w.simTokens("1111")
	if len(toks) != 1 || toks[0]["status"] != "ACTIVE" {
		t.Fatalf("scheme tokens %v", toks)
	}
	w.schemeStatus(toks[0]["ref"], "SUSPENDED")
	expect(t, w.call("GET", "/internal/v1/cards/"+card, map[string]string{tenantHeader: issuer}, nil), 200, "status", "SUSPENDED")
	expect(t, w.instruct(instr(newPaymentID(), card, "5.00")), 200, "reason_code", "CARD_SUSPENDED")
	w.schemeStatus(toks[0]["ref"], "ACTIVE")
	expect(t, w.instruct(instr(newPaymentID(), card, "5.00")), 202, "status", "SENT")

	// Unlink: stopped at once, deleted at the scheme.
	del := map[string]string{tenantHeader: issuer, "Idempotency-Key": "del-1"}
	expect(t, w.call("DELETE", "/internal/v1/cards/"+card, map[string]string{tenantHeader: "sbkb", "Idempotency-Key": "del-x"}, nil), 404, "code", "CARD_NOT_FOUND")
	expect(t, w.call("DELETE", "/internal/v1/cards/"+card, map[string]string{tenantHeader: issuer}, nil), 400, "code", "IDEMPOTENCY_KEY_REQUIRED")
	expect(t, w.call("DELETE", "/internal/v1/cards/"+card, del, nil), 204, "", "")
	expect(t, w.call("DELETE", "/internal/v1/cards/"+card, del, nil), 204, "", "")
	if toks := w.simTokens("1111"); toks[0]["status"] != "DEACTIVATED" {
		t.Fatalf("token not deleted at the scheme: %v", toks)
	}
	expect(t, w.call("GET", "/internal/v1/cards/"+card, map[string]string{tenantHeader: issuer}, nil), 200, "status", "DELETED")
	expect(t, w.instruct(instr(newPaymentID(), card, "5.00")), 200, "reason_code", "CARD_DELETED")
	w.noCardNumbers()
}

func TestMastercardAndDeclines(t *testing.T) {
	w := newWorld(t, "token_declines")
	mc := w.link("5105105105105100", "mastercard") // 10.00 available
	r := w.call("GET", "/internal/v1/cards/"+mc, map[string]string{tenantHeader: issuer}, nil)
	if r.body["last4"] != "5100" || r.body["token_expires"] != "2029-11" || r.body["scheme"] != "mastercard" {
		t.Fatalf("mastercard card %v", r.body)
	}
	expect(t, w.instruct(instr(newPaymentID(), mc, "20.00")), 200, "reason_code", "CARD_DECLINED:51")
	expect(t, w.instruct(instr(newPaymentID(), mc, "5.00")), 202, "status", "SENT")

	// Declines before the acquirer.
	refund := instr(newPaymentID(), mc, "5.00")
	refund["original_end_to_end_id"] = "E2EORIGINAL"
	expect(t, w.instruct(refund), 200, "reason_code", "CARD_REFUND_NOT_SUPPORTED")
	other := instr(newPaymentID(), mc, "5.00")
	other["payer_tenant_id"] = "sbkb"
	expect(t, w.instruct(other), 200, "reason_code", "CARD_DECLINED:14")
	noCards := instr(newPaymentID(), mc, "5.00")
	noCards["merchant"] = map[string]string{"id": "mer_x", "name": "No Cards Ltd", "acquirer_tenant_id": "sbkb"}
	expect(t, w.instruct(noCards), 200, "reason_code", "CARD_NOT_ACCEPTED")
	expect(t, w.instruct(map[string]any{"payment_id": newPaymentID(), "amount": "1.5"}), 400, "code", "INVALID_REQUEST")

	// The issuer always declines this card (05).
	expect(t, w.instruct(instr(newPaymentID(), w.link("4000000000000002", "visa"), "5.00")), 200, "reason_code", "CARD_DECLINED:05")

	// Not eligible; the scheme down, then back (the same key succeeds).
	expect(t, w.tokenise("k-ne", "visa", w.provision("4000000000000069", "visa")), 422, "code", "CARD_NOT_ELIGIBLE")
	payload := w.provision("4111111111111111", "visa")
	w.arm("1111", "scheme-unavailable")
	expect(t, w.tokenise("k-503", "visa", payload), 503, "code", "SCHEME_UNAVAILABLE")
	expect(t, w.tokenise("k-503", "visa", payload), 201, "status", "ACTIVE")
	expect(t, w.tokenise("k-bad", "visa", "not-a-payload"), 400, "code", "INVALID_PROVISIONING_PAYLOAD")
	expect(t, w.tokenise("k-mc-bad", "mastercard", "PAR00"), 400, "code", "INVALID_PROVISIONING_PAYLOAD")

	// Mastercard deletes the token on its side (lost card): the card is deleted here too.
	toks := w.simTokens("5100")
	w.schemeStatus(toks[0]["ref"], "DEACTIVATED")
	expect(t, w.call("GET", "/internal/v1/cards/"+mc, map[string]string{tenantHeader: issuer}, nil), 200, "status", "DELETED")
	w.schemeStatus(toks[0]["ref"], "ACTIVE") // a deleted card stays deleted
	expect(t, w.call("GET", "/internal/v1/cards/"+mc, map[string]string{tenantHeader: issuer}, nil), 200, "status", "DELETED")
	w.noCardNumbers()
}

func TestUnknownOutcomes(t *testing.T) {
	w := newWorld(t, "token_unknown")
	card := w.link("4111111111111111", "visa")

	// The acquirer is down: nothing known. A status request finds nothing there; the engine
	// cancels, the reversal is recorded, and a late retry cannot authorise.
	p1 := newPaymentID()
	w.arm(p1, "acquirer-unavailable")
	expect(t, w.instruct(instr(p1, card, "10.00")), 503, "code", "ACQUIRER_UNAVAILABLE")
	expect(t, w.status(p1), 200, "status", "SENT")
	expect(t, w.cancel(p1), 200, "status", "CANCELLED")
	expect(t, w.instruct(instr(p1, card, "10.00")), 200, "status", "CANCELLED")
	expect(t, w.status(newPaymentID()), 404, "code", "INSTRUCTION_NOT_FOUND")

	// The acquirer approves too late for the client: a status request finds the approval.
	p2 := newPaymentID()
	w.arm(p2, "acquirer-slow:1s")
	expect(t, w.instruct(instr(p2, card, "10.00")), 503, "code", "ACQUIRER_UNAVAILABLE")
	time.Sleep(700 * time.Millisecond)
	expect(t, w.status(p2), 200, "status", "CREDITED")

	// The acquirer is down once; the engine's retry asks first, then authorises.
	p3 := newPaymentID()
	w.arm(p3, "acquirer-unavailable")
	expect(t, w.instruct(instr(p3, card, "10.00")), 503, "code", "ACQUIRER_UNAVAILABLE")
	expect(t, w.instruct(instr(p3, card, "10.00")), 202, "status", "SENT")

	// The scheme is down: no cryptogram, nothing sent; the retry goes through.
	p4 := newPaymentID()
	toks := w.simTokens("1111")
	w.arm(toks[0]["ref"], "scheme-unavailable")
	expect(t, w.instruct(instr(p4, card, "10.00")), 503, "code", "SCHEME_UNAVAILABLE")
	expect(t, w.cancel(p4), 200, "status", "CANCELLED") // never reached the acquirer

	// The engine is down: the result is reported again later.
	w.engine.Store(503)
	w.s.Tick(context.Background())
	var pending int
	_ = w.db.QueryRow(context.Background(), `SELECT count(*) FROM instructions WHERE status = 'SENT'`).Scan(&pending)
	if pending != 2 {
		t.Fatalf("SENT instructions %d", pending)
	}
	w.engine.Store(204)
	w.s.Tick(context.Background()) // not due yet
	if len(w.results) != 0 {
		t.Fatal("reported before the backoff")
	}
	w.clock.Add(2 * time.Minute)
	w.s.Tick(context.Background())
	if len(w.results) != 2 {
		t.Fatalf("reported %d", len(w.results))
	}
}

func TestSchemeDeletionIsRetried(t *testing.T) {
	w := newWorld(t, "token_delete")
	card := w.link("4111111111111111", "visa")
	w.visa.fails.Store(2)
	expect(t, w.call("DELETE", "/internal/v1/cards/"+card, map[string]string{tenantHeader: issuer, "Idempotency-Key": "d"}, nil), 204, "", "")
	expect(t, w.instruct(instr(newPaymentID(), card, "5.00")), 200, "reason_code", "CARD_DELETED")
	if toks := w.simTokens("1111"); toks[0]["status"] != "ACTIVE" {
		t.Fatalf("scheme %v", toks)
	}
	w.clock.Add(2 * time.Minute)
	w.s.Tick(context.Background()) // fails again
	w.clock.Add(2 * time.Minute)
	w.s.Tick(context.Background())
	if toks := w.simTokens("1111"); toks[0]["status"] != "DEACTIVATED" {
		t.Fatalf("scheme %v", toks)
	}
	var due *time.Time
	_ = w.db.QueryRow(context.Background(), `SELECT scheme_delete_due FROM cards WHERE card_ref = $1`, card).Scan(&due)
	if due != nil {
		t.Fatal("deletion still due")
	}
}

func TestSchemeNotificationsAreChecked(t *testing.T) {
	w := newWorld(t, "token_notify")
	body := []byte(`{"vProvisionedTokenID":"vpt_x","eventType":"TOKEN_STATUS_UPDATED","tokenStatus":"SUSPENDED"}`)
	post := func(path, sig string, b []byte) int {
		req := httptest.NewRequest("POST", path, bytes.NewReader(b))
		if sig != "" {
			req.Header.Set("x-pay-token", sig)
		}
		rec := httptest.NewRecorder()
		w.api.ServeHTTP(rec, req)
		return rec.Code
	}
	const visa = "/v1/schemes/visa/notifications"
	if c := post(visa, "", body); c != 401 {
		t.Fatalf("unsigned: %d", c)
	}
	if c := post(visa, schemeauth.XPayToken([]byte("wrong secret"), time.Now(), visa, "", body), body); c != 401 {
		t.Fatalf("wrong secret: %d", c)
	}
	if c := post(visa, schemeauth.XPayToken(w.s.VTSSecret, time.Now(), visa, "", body), body); c != 200 { // unknown token: ignored
		t.Fatalf("signed: %d", c)
	}
	if c := post("/v1/schemes/mastercard/notifications", "", []byte(`{"requestId":"r1","tokens":[]}`)); c != 400 {
		t.Fatalf("empty mdes: %d", c)
	}
	if err := w.s.SchemeStatus(context.Background(), "visa", "vpt_x", "LOST"); err == nil || !errors.As(err, new(*Problem)) {
		t.Fatalf("bad status: %v", err)
	}
}
