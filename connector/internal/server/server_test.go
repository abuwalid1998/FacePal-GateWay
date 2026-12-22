package server

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/store"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/verify"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
)

type fakeAdapter struct {
	mu    sync.Mutex
	calls []string
	err   error
}

func (f *fakeAdapter) record(s string) (adapter.Answer, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, s)
	return adapter.Answer{Status: "SENT"}, f.err
}
func (f *fakeAdapter) Instruct(_ context.Context, in adapter.Instruction) (adapter.Answer, error) {
	return f.record("instruct " + in.IdempotencyKey + " " + in.DebtorRef + " " + in.Amount)
}
func (f *fakeAdapter) Inquire(_ context.Context, id, key string) (adapter.Answer, error) {
	return f.record("inquire " + key)
}
func (f *fakeAdapter) Cancel(_ context.Context, id, key string) (adapter.Answer, error) {
	return f.record("cancel " + key)
}

// recallingAdapter also implements adapter.Recaller.
type recallingAdapter struct{ fakeAdapter }

func (f *recallingAdapter) Recall(_ context.Context, id, e2e, reason, key string) (adapter.Answer, error) {
	return f.record("recall " + key + " " + e2e + " " + reason)
}

// listingAdapter also implements adapter.Messages.
type listingAdapter struct {
	fakeAdapter
	raw string
}

func (f *listingAdapter) Messages(_ context.Context, id string) ([]adapter.Message, error) {
	_, err := f.record("messages " + id)
	return []adapter.Message{{Type: "pacs.008", Direction: "sent", Timestamp: "2026-12-09T10:00:00.000Z", RawXML: f.raw}}, err
}

type gateway struct {
	mu     sync.Mutex
	got    []string
	bodies []string
	status []int
}

func (g *gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	defer g.mu.Unlock()
	b, _ := io.ReadAll(r.Body)
	g.got = append(g.got, r.Method+" "+r.URL.Path+" key="+r.Header.Get("Idempotency-Key"))
	g.bodies = append(g.bodies, string(b))
	st := 201
	if len(g.status) > 0 {
		st, g.status = g.status[0], g.status[1:]
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(st)
	_, _ = w.Write([]byte(`{"ok":true}`))
}

type world struct {
	s    *Server
	ad   *fakeAdapter
	gw   *gateway
	key  *ecdsa.PrivateKey
	now  time.Time
	logs *bytes.Buffer
}

type staticKey struct{ k *ecdsa.PublicKey }

func (s staticKey) Key(context.Context, string) (*ecdsa.PublicKey, error) { return s.k, nil }

func newWorld(t *testing.T) *world {
	dir := filepath.Join(t.TempDir(), "data")
	_ = os.Mkdir(dir, 0o700)
	st, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	w := &world{ad: &fakeAdapter{}, gw: &gateway{}, key: k, now: time.Now().Truncate(time.Second), logs: &bytes.Buffer{}}
	gws := httptest.NewServer(w.gw)
	t.Cleanup(gws.Close)
	w.s = &Server{
		Verifier: &verify.Verifier{Keys: staticKey{&k.PublicKey}, Issuer: "facepal", Audience: "sbkb",
			Now: func() time.Time { return w.now }, MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second},
		Store: st, Adapter: w.ad, Gateway: gws.Client(), GatewayURL: gws.URL,
		Log: logging.New(w.logs, "connector"), Now: func() time.Time { return w.now },
	}
	return w
}

var seq int

func (w *world) token(act string, extra map[string]any) string {
	seq++
	c := map[string]any{"iss": "facepal", "aud": "sbkb", "iat": w.now.Unix(), "exp": w.now.Add(time.Minute).Unix(),
		"jti": "jti_" + strings.Repeat("0", 20) + string(rune('A'+seq%26)) + time.Now().Format("150405.000000")[7:],
		"act": act, "idempotency_key": "ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"}
	for k, v := range extra {
		c[k] = v
	}
	p, _ := json.Marshal(c)
	in := base64.RawURLEncoding.EncodeToString([]byte(`{"alg":"ES256","kid":"k1","typ":"facepal-instruction+jwt"}`)) + "." +
		base64.RawURLEncoding.EncodeToString(p)
	d := sha256.Sum256([]byte(in))
	r, s, _ := ecdsa.Sign(rand.Reader, w.key, d[:])
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return in + "." + base64.RawURLEncoding.EncodeToString(sig)
}

func instructClaims() map[string]any {
	return map[string]any{"end_to_end_id": "FPL20261209100000ABCDEFGHJKMNPQRS", "amount": "87.50", "currency": "ILS",
		"fpid_bank_ref": "acct_tok_cus_002_1", "merchant_iban": "PS92SBKA000000000000000000101", "merchant_bic": "SBKAPS22",
		"merchant_name": "Coffee Corner"}
}

// post sends a write. Without headers it adds the Idempotency-Key the contract requires: for an
// instruction the key signed inside it, as FacePal's engine does.
func post(h http.Handler, path, body string, headers ...string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, path, strings.NewReader(body))
	if len(headers) == 0 {
		req.Header.Set("Idempotency-Key", "key-1")
		if parts := strings.Split(body, "."); (path == "/v1/instructions" || path == "/v1/messages") && len(parts) == 3 {
			var c struct {
				Key string `json:"idempotency_key"`
			}
			if raw, err := base64.RawURLEncoding.DecodeString(parts[1]); err == nil && json.Unmarshal(raw, &c) == nil {
				req.Header.Set("Idempotency-Key", c.Key)
			}
		}
	}
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestIN08FacePalsHeartbeatIsAnsweredOnTheInstructionPortToFacePalOnly(t *testing.T) {
	w := newWorld(t)
	w.s.FacePalClients = map[string]bool{"transaction-engine.facepal": true}
	ask := func(cn string) int {
		req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
		req.TLS = &tls.ConnectionState{VerifiedChains: [][]*x509.Certificate{{{Subject: pkix.Name{CommonName: cn}}}}}
		rec := httptest.NewRecorder()
		w.s.InstructionRoutes().ServeHTTP(rec, req)
		return rec.Code
	}
	if got := ask("transaction-engine.facepal"); got != http.StatusOK {
		t.Fatalf("FacePal's heartbeat: %d", got)
	}
	if got := ask("someone.else"); got != http.StatusForbidden {
		t.Fatalf("another certificate: %d", got)
	}
}

// O done-when: a replayed instruction is refused, and the bank sees it once.
func TestAReplayedInstructionIsRefusedAndNeverReachesTheBankTwice(t *testing.T) {
	w := newWorld(t)
	h := w.s.InstructionRoutes()
	tok := w.token("instruct", instructClaims())
	if rec := post(h, "/v1/instructions", tok); rec.Code != 200 || !strings.Contains(rec.Body.String(), `"status":"SENT"`) {
		t.Fatalf("first: %d %s", rec.Code, rec.Body)
	}
	rec := post(h, "/v1/instructions", tok)
	if rec.Code != http.StatusConflict || !strings.Contains(rec.Body.String(), "INSTRUCTION_REPLAYED") {
		t.Fatalf("replay: %d %s", rec.Code, rec.Body)
	}
	// FacePal's own retry is a new instruction (new jti) with the same idempotency key: the bank
	// answers it from its idempotency record.
	if rec := post(h, "/v1/instructions", w.token("instruct", instructClaims())); rec.Code != 200 {
		t.Fatalf("a retry: %d", rec.Code)
	}
	if len(w.ad.calls) != 2 || w.ad.calls[0] != "instruct ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A acct_tok_cus_002_1 87.50" || w.ad.calls[0] != w.ad.calls[1] {
		t.Fatalf("adapter calls %v", w.ad.calls)
	}
	if rec := post(h, "/v1/instructions", w.token("inquire", map[string]any{"idempotency_key": "inq-1"})); rec.Code != 200 {
		t.Fatalf("inquiry %d", rec.Code)
	}
	for _, secret := range []string{tok, "acct_tok_cus_002_1", "PS92SBKA000000000000000000101"} {
		if strings.Contains(w.logs.String(), secret) {
			t.Fatalf("logs contain %q", secret)
		}
	}
}

func TestBadInstructionsAndBankFailuresMapToTheirAnswers(t *testing.T) {
	w := newWorld(t)
	h := w.s.InstructionRoutes()
	if rec := post(h, "/v1/instructions", "not.a.jwt"); rec.Code != 401 {
		t.Fatalf("garbage: %d", rec.Code)
	}
	if rec := post(h, "/v1/instructions", w.token("instruct", map[string]any{"aud": "sbka"})); rec.Code != 401 {
		t.Fatalf("another bank: %d", rec.Code)
	}
	mismatched := w.token("instruct", instructClaims())
	if rec := post(h, "/v1/instructions", mismatched, "Idempotency-Key", "ins-other"); rec.Code != 400 ||
		!strings.Contains(rec.Body.String(), "IDEMPOTENCY_KEY_MISMATCH") {
		t.Fatalf("a header that is not the signed key: %d %s", rec.Code, rec.Body)
	}
	if len(w.ad.calls) != 0 {
		t.Fatal("the adapter saw a refused instruction")
	}
	if rec := post(h, "/v1/instructions", mismatched); rec.Code != 200 {
		t.Fatalf("a refused request must not spend the jti: %d", rec.Code)
	}
	w.ad.calls = nil
	for err, code := range map[error]int{adapter.ErrUnknownInstruction: 404, adapter.ErrUnavailable: 503, adapter.ErrRefused: 502} {
		w.ad.err = err
		if rec := post(h, "/v1/instructions", w.token("cancel", map[string]any{"idempotency_key": "cxl-1"})); rec.Code != code {
			t.Errorf("%v: %d, want %d", err, rec.Code, code)
		}
	}
	w.s.FacePalClients = map[string]bool{"transaction-engine.facepal.internal": true}
	if rec := post(h, "/v1/instructions", w.token("inquire", nil)); rec.Code != 403 {
		t.Fatalf("without a client certificate: %d", rec.Code)
	}
}

func TestResultsReachFacePalOnceAndAreRetriedUntilTaken(t *testing.T) {
	w := newWorld(t)
	h := w.s.LocalRoutes()
	res := `{"payment_id":"pay_01JF8Q2K9D4X7M5N3P2R6S8T0A","end_to_end_id":"FPL20261209100000ABCDEFGHJKMNPQRS","status":"CREDITED"}`
	for range 2 {
		if rec := post(h, "/local/v1/results", res); rec.Code != 202 {
			t.Fatalf("result: %d", rec.Code)
		}
	}
	if rec := post(h, "/local/v1/results", res, "Idempotency-Key", ""); rec.Code != 400 {
		t.Fatalf("a result without an Idempotency-Key: %d", rec.Code)
	}
	if rec := post(h, "/local/v1/results", `{"payment_id":"pay_x","status":"PAID"}`); rec.Code != 400 {
		t.Fatalf("a bad result: %d", rec.Code)
	}
	clock := time.Now()
	w.s.Store.Now = func() time.Time { return clock }
	w.gw.status = []int{503, 204}
	ctx := context.Background()
	_ = w.s.Forward(ctx)
	_ = w.s.Forward(ctx) // not due yet
	clock = clock.Add(2 * time.Second)
	_ = w.s.Forward(ctx)
	_ = w.s.Forward(ctx)
	if len(w.gw.got) != 2 || w.gw.got[0] != w.gw.got[1] || !strings.HasPrefix(w.gw.got[0], "POST /v1/bank-results key=res-") {
		t.Fatalf("gateway saw %v", w.gw.got)
	}
	var got map[string]any
	_ = json.Unmarshal([]byte(w.gw.bodies[1]), &got)
	if got["status"] != "CREDITED" || got["end_to_end_id"] != "FPL20261209100000ABCDEFGHJKMNPQRS" {
		t.Fatalf("body %v", got)
	}
	if n, _ := w.s.Store.Pending(ctx); n != 0 {
		t.Fatalf("%d pending", n)
	}
}

func TestEnrolmentsAreForwardedButFaceDataNeverLeavesTheBank(t *testing.T) {
	w := newWorld(t)
	h := w.s.LocalRoutes()
	body := `{"customer_ref":"c-1","device":{"platform":"android"},"liveness_evidence":"abc"}`
	rec := post(h, "/local/v1/enrolments", body, "Idempotency-Key", "enrol-1")
	if rec.Code != 201 || w.gw.got[0] != "POST /v1/enrolments key=enrol-1" || w.gw.bodies[0] != body {
		t.Fatalf("forward: %d %v", rec.Code, w.gw.got)
	}
	for _, bad := range []string{`{"customer_ref":"c-1","face_template":"AAAA"}`, `{"accounts":[{"card_number":"4111"}]}`, `{"device":{"selfie":"x"}}`} {
		if rec := post(h, "/local/v1/enrolments", bad, "Idempotency-Key", "enrol-2"); rec.Code != 400 {
			t.Errorf("%s: %d", bad, rec.Code)
		}
	}
	if rec := post(h, "/local/v1/enrolments", body, "Idempotency-Key", ""); rec.Code != 400 {
		t.Fatalf("without an Idempotency-Key: %d", rec.Code)
	}
	if rec := post(h, "/local/v1/devices/dev_01JF8Q2K9D4X7M5N3P2R6S8T0A/revocations", `{"reason":"lost_or_stolen"}`, "Idempotency-Key", "rv-1"); rec.Code != 201 {
		t.Fatalf("revocation: %d", rec.Code)
	}
	if rec := post(h, "/local/v1/devices/../../admin/revocations", `{}`, "Idempotency-Key", "rv-2"); rec.Code == 201 {
		t.Fatal("a path outside the contract was forwarded")
	}
	if len(w.gw.got) != 2 {
		t.Fatalf("gateway saw %v", w.gw.got)
	}
}

func TestCardLinksAreForwardedButCardNumbersNeverLeaveTheBank(t *testing.T) {
	w := newWorld(t)
	h := w.s.LocalRoutes()
	const fpid = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	body := `{"scheme":"visa","provisioning_payload":"eyJhbGciOiJSU0EtT0FFUC0yNTYifQ.opaque","label":"Visa"}`
	if rec := post(h, "/local/v1/fpids/"+fpid+"/cards", body, "Idempotency-Key", "link-1"); rec.Code != 201 ||
		w.gw.got[0] != "POST /v1/fpids/"+fpid+"/cards key=link-1" || w.gw.bodies[0] != body {
		t.Fatalf("forward: %d %v", rec.Code, w.gw.got)
	}
	for _, bad := range []string{
		`{"scheme":"visa","provisioning_payload":"4111 1111 1111 1111"}`,
		`{"scheme":"visa","provisioning_payload":"x","label":"4111-1111-1111-1111"}`,
		`{"scheme":"visa","pan":"x"}`,
	} {
		if rec := post(h, "/local/v1/fpids/"+fpid+"/cards", bad, "Idempotency-Key", "link-2"); rec.Code != 400 {
			t.Errorf("%s: %d", bad, rec.Code)
		}
	}
	if rec := post(h, "/local/v1/fpids/fp_bad/cards", body, "Idempotency-Key", "link-3"); rec.Code != 404 {
		t.Fatalf("bad fpid: %d", rec.Code)
	}
	del := func(path, key string) int {
		req := httptest.NewRequest("DELETE", path, nil)
		if key != "" {
			req.Header.Set("Idempotency-Key", key)
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code
	}
	card := "/local/v1/fpids/" + fpid + "/cards/ctr_01JF8Q2K9D4X7M5N3P2R6S8T0B"
	if c := del(card, ""); c != 400 {
		t.Fatalf("unlink without a key: %d", c)
	}
	if c := del("/local/v1/fpids/"+fpid+"/cards/acc_1", "u-1"); c != 404 {
		t.Fatalf("not a card reference: %d", c)
	}
	if c := del(card, "u-1"); c/100 != 2 || w.gw.got[len(w.gw.got)-1] != "DELETE /v1/fpids/"+fpid+"/cards/ctr_01JF8Q2K9D4X7M5N3P2R6S8T0B key=u-1" {
		t.Fatalf("unlink: %d %v", c, w.gw.got)
	}
	if len(w.gw.got) != 2 {
		t.Fatalf("gateway saw %v", w.gw.got)
	}
}

// RS-06 (ADR-0047): a recall reaches an adapter that can recall; any other answers DECLINED NARR
// without asking the bank.
func TestRS06RecallsReachOnlyAnAdapterThatCanRecall(t *testing.T) {
	recall := map[string]any{"act": "recall", "idempotency_key": "rcl-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A-1",
		"original_end_to_end_id": "FPL20261209100000ABCDEFGHJKMNPQRS", "reason_code": "DUPL"}
	w := newWorld(t)
	rec := post(w.s.InstructionRoutes(), "/v1/instructions", w.token("recall", recall))
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"status":"DECLINED"`) || !strings.Contains(rec.Body.String(), `"reason_code":"NARR"`) {
		t.Fatalf("an adapter without recalls: %d %s", rec.Code, rec.Body)
	}
	if len(w.ad.calls) != 0 {
		t.Fatalf("the bank was asked: %v", w.ad.calls)
	}

	w = newWorld(t)
	ra := &recallingAdapter{}
	w.s.Adapter = ra
	rec = post(w.s.InstructionRoutes(), "/v1/instructions", w.token("recall", recall))
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"status":"SENT"`) {
		t.Fatalf("a recall: %d %s", rec.Code, rec.Body)
	}
	if len(ra.calls) != 1 || ra.calls[0] != "recall rcl-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A-1 FPL20261209100000ABCDEFGHJKMNPQRS DUPL" {
		t.Fatalf("adapter calls %v", ra.calls)
	}
}

// TX-05 (ADR-0075): the bank's messages pass through byte for byte, are never logged, and an
// adapter that cannot list them says so.
func TestTX05MessagesPassThroughUnchangedAndUnlogged(t *testing.T) {
	ask := map[string]any{"idempotency_key": "msg-1"}
	w := newWorld(t)
	send := func() *httptest.ResponseRecorder {
		return post(w.s.InstructionRoutes(), "/v1/messages", w.token("messages", ask))
	}
	if rec := send(); rec.Code != 501 || !strings.Contains(rec.Body.String(), "MESSAGES_NOT_OFFERED") {
		t.Fatalf("an adapter without messages: %d %s", rec.Code, rec.Body)
	}
	var logged bytes.Buffer
	w = newWorld(t)
	w.s.Log = logging.New(&logged, "connector")
	raw := "<?xml version=\"1.0\"?>\r\n<Document>\t<IBAN>PS92SBKA000000000000000000101</IBAN> &amp; متجر</Document>\n"
	la := &listingAdapter{raw: raw}
	w.s.Adapter = la
	rec := send()
	var out struct {
		Messages []adapter.Message `json:"messages"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil || rec.Code != 200 || len(out.Messages) != 1 || out.Messages[0].RawXML != raw {
		t.Fatalf("messages: %d %v %q", rec.Code, err, rec.Body)
	}
	if strings.Contains(logged.String(), "PS92SBKA") || !strings.Contains(logged.String(), "messages listed") {
		t.Fatalf("log: %s", logged.String())
	}
	la.err = adapter.ErrUnknownInstruction
	if rec := send(); rec.Code != 404 {
		t.Fatalf("an unknown payment: %d", rec.Code)
	}
	la.err = adapter.ErrUnavailable
	if rec := send(); rec.Code != 503 {
		t.Fatalf("no answer: %d", rec.Code)
	}
	calls := len(la.calls)
	if rec := post(w.s.InstructionRoutes(), "/v1/instructions", w.token("messages", ask)); rec.Code != 401 {
		t.Fatalf("messages asked where money moves: %d", rec.Code)
	}
	if rec := post(w.s.InstructionRoutes(), "/v1/messages", w.token("cancel", ask)); rec.Code != 401 || len(la.calls) != calls {
		t.Fatalf("a cancellation sent to messages: %d %v", rec.Code, la.calls)
	}
}
