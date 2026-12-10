package shop

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
)

const rq = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"

type fakeMerchant struct {
	mu    sync.Mutex
	calls []*http.Request
	keys  []string
	body  []map[string]any
}

func (f *fakeMerchant) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	f.calls = append(f.calls, r)
	f.keys = append(f.keys, r.Header.Get("Idempotency-Key"))
	var b map[string]any
	_ = json.NewDecoder(r.Body).Decode(&b)
	f.body = append(f.body, b)
	f.mu.Unlock()
	w.Header().Set("Content-Type", "application/json")
	switch {
	case r.Method == "POST" && r.URL.Path == "/v1/payment-requests":
		w.WriteHeader(201)
		_, _ = io.WriteString(w, `{"id":"`+rq+`","payment_id":"pay_01JF8Q2K9D4X7M5N3P2R6S8T0A","amount":"120.00","currency":"ILS"}`)
	case strings.HasSuffix(r.URL.Path, "/result"):
		_, _ = io.WriteString(w, `{"request_id":"`+rq+`","pos_result":"WAITING"}`)
	case strings.HasSuffix(r.URL.Path, "/cancellations"):
		_, _ = io.WriteString(w, `{"request_id":"`+rq+`","pos_result":"CANCELLED"}`)
	}
}

func setup(t *testing.T) (*Shop, *httptest.Server, *fakeMerchant) {
	t.Helper()
	fm := &fakeMerchant{}
	api := httptest.NewServer(fm)
	t.Cleanup(api.Close)
	s := New(Config{
		Merchant:   &Merchant{Base: api.URL, Auth: LocalCell{Tenant: "sbka", Client: "mer.sbka.mer_004"}},
		TerminalID: "term_004_02", CheckoutJS: []byte("/*js*/"), Integrity: "sha384-abc", Version: "1.0.0",
		Environment: "sandbox", Price: "120.00", Currency: "ILS",
	})
	srv := httptest.NewServer(s.Handler())
	t.Cleanup(srv.Close)
	return s, srv, fm
}

func post(t *testing.T, url, key, body string) *http.Response {
	t.Helper()
	req, _ := http.NewRequest("POST", url, strings.NewReader(body))
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	return resp
}

func newOrder(t *testing.T, srv *httptest.Server) Order {
	resp := post(t, srv.URL+"/orders", "", "")
	defer resp.Body.Close()
	var o Order
	_ = json.NewDecoder(resp.Body).Decode(&o)
	return o
}

func TestThePagePinsCheckoutJSAndRunsUnderAStrictCSP(t *testing.T) {
	_, srv, _ := setup(t)
	resp, _ := http.Get(srv.URL + "/")
	body, _ := io.ReadAll(resp.Body)
	if !strings.Contains(string(body), `src="/checkout/1.0.0/checkout.js" integrity="sha384-abc" crossorigin="anonymous"`) {
		t.Fatalf("page: %s", body)
	}
	if csp := resp.Header.Get("Content-Security-Policy"); !strings.Contains(csp, "script-src 'self'") || strings.Contains(csp, "unsafe") {
		t.Fatalf("CSP %q", csp)
	}
	if strings.Contains(string(body), "<script>") {
		t.Fatal("no inline script")
	}
	js, _ := http.Get(srv.URL + "/checkout/1.0.0/checkout.js")
	if js.StatusCode != 200 || !strings.Contains(js.Header.Get("Cache-Control"), "immutable") {
		t.Fatalf("checkout.js: %d %q", js.StatusCode, js.Header.Get("Cache-Control"))
	}
	if r, _ := http.Get(srv.URL + "/checkout/0.9.0/checkout.js"); r.StatusCode != 404 {
		t.Fatalf("another version: %d", r.StatusCode)
	}
}

func TestTheServerChargesTheOrdersAmountWithANamespacedKey(t *testing.T) {
	_, srv, fm := setup(t)
	o := newOrder(t, srv)
	resp := post(t, srv.URL+"/api/facepal/requests", "fp-0123456789abcdef", `{"order_id":"`+o.ID+`","amount":"120.00","currency":"ILS"}`)
	if resp.StatusCode != 201 {
		t.Fatalf("create: %d", resp.StatusCode)
	}
	if fm.keys[0] != "shop-"+o.ID+"-fp-0123456789abcdef" {
		t.Fatalf("key %q", fm.keys[0])
	}
	b := fm.body[0]
	if b["terminal_id"] != "term_004_02" || b["amount"] != "120.00" || b["order_reference"] != o.ID || b["channel"] != "online" {
		t.Fatalf("body %v", b)
	}
	if fm.calls[0].Header.Get("X-FacePal-Caller") != "merchant" {
		t.Fatal("no identity")
	}
	// The browser cannot change the price, and needs a key.
	if r := post(t, srv.URL+"/api/facepal/requests", "fp-0123456789abcdef", `{"order_id":"`+o.ID+`","amount":"1.00","currency":"ILS"}`); r.StatusCode != 409 {
		t.Fatalf("cheaper: %d", r.StatusCode)
	}
	if r := post(t, srv.URL+"/api/facepal/requests", "", `{"order_id":"`+o.ID+`","amount":"120.00","currency":"ILS"}`); r.StatusCode != 400 {
		t.Fatalf("no key: %d", r.StatusCode)
	}
	if r := post(t, srv.URL+"/api/facepal/requests", "fp-0123456789abcdef", `{"order_id":"ord_0000000000000000","amount":"120.00","currency":"ILS"}`); r.StatusCode != 404 {
		t.Fatalf("unknown order: %d", r.StatusCode)
	}
}

func TestThePageFollowsOnlyItsOwnRequests(t *testing.T) {
	_, srv, _ := setup(t)
	if r, _ := http.Get(srv.URL + "/api/facepal/result?request_id=" + rq); r.StatusCode != 404 {
		t.Fatalf("someone else's request: %d", r.StatusCode)
	}
	o := newOrder(t, srv)
	post(t, srv.URL+"/api/facepal/requests", "fp-0123456789abcdef", `{"order_id":"`+o.ID+`","amount":"120.00","currency":"ILS"}`)
	r, _ := http.Get(srv.URL + "/api/facepal/result?request_id=" + rq)
	if r.StatusCode != 200 || r.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("own request: %d", r.StatusCode)
	}
	if c := post(t, srv.URL+"/api/facepal/cancellations", "fp-aaaaaaaaaaaaaaaa", `{"request_id":"`+rq+`"}`); c.StatusCode != 200 {
		t.Fatalf("cancel: %d", c.StatusCode)
	}
}

func TestOnlyASignedWebhookForTheRightAmountPaysTheOrder(t *testing.T) {
	s, srv, _ := setup(t)
	o := newOrder(t, srv)
	send := func(secret string, e webhook.Event) int {
		raw, _ := json.Marshal(e)
		req, _ := http.NewRequest("POST", srv.URL+"/hooks", strings.NewReader(string(raw)))
		req.Header.Set("FacePal-Signature", webhook.Sign(secret, time.Now(), raw))
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		return resp.StatusCode
	}
	status := func() string {
		r, _ := http.Get(srv.URL + "/orders/" + o.ID)
		var got Order
		_ = json.NewDecoder(r.Body).Decode(&got)
		return got.Status
	}
	e := webhook.Event{ID: "evt_1", Type: "merchant.credited", PaymentID: "pay_1", OrderReference: o.ID, Status: "CREDITED", Amount: "120.00", Currency: "ILS"}
	if code := send("whsec_x", e); code != 503 {
		t.Fatalf("before the secret: %d", code)
	}
	s.SetWebhookSecret("whsec_right")
	if code := send("whsec_wrong", e); code != 401 || status() != "NEW" {
		t.Fatalf("forged: %d %s", code, status())
	}
	cheap := e
	cheap.ID, cheap.Amount = "evt_2", "1.00"
	if send("whsec_right", cheap); status() != "NEW" {
		t.Fatal("paid for the wrong amount")
	}
	if code := send("whsec_right", e); code != 200 || status() != "PAID" {
		t.Fatalf("signed: %d %s", code, status())
	}
	if r := post(t, srv.URL+"/api/facepal/requests", "fp-0123456789abcdef", `{"order_id":"`+o.ID+`","amount":"120.00","currency":"ILS"}`); r.StatusCode != 409 {
		t.Fatalf("paid twice: %d", r.StatusCode)
	}
}

func TestRouterHeadersAreForALocalStackOnly(t *testing.T) {
	req := httptest.NewRequest("GET", "https://merchant.api.facepal.example/v1/terminals", nil)
	if err := (LocalCell{Tenant: "sbka", Client: "x"}).Apply(req); err == nil {
		t.Fatal("headers sent to a remote API")
	}
}

func TestOAuthTokenIsFetchedOnceAndSent(t *testing.T) {
	var calls int
	tok := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if id, secret, ok := r.BasicAuth(); !ok || id != "mer.sbka.mer_004" || secret != "s3cret" || r.FormValue("grant_type") != "client_credentials" {
			w.WriteHeader(401)
			return
		}
		_, _ = io.WriteString(w, `{"access_token":"tok","expires_in":300}`)
	}))
	defer tok.Close()
	o := &OAuth{TokenURL: tok.URL, ClientID: "mer.sbka.mer_004", ClientSecret: "s3cret"}
	for i := 0; i < 2; i++ {
		req := httptest.NewRequest("GET", "https://merchant.api.facepal.example/v1/terminals", nil)
		if err := o.Apply(req); err != nil || req.Header.Get("Authorization") != "Bearer tok" {
			t.Fatalf("apply: %v %q", err, req.Header.Get("Authorization"))
		}
	}
	if calls != 1 {
		t.Fatalf("token fetched %d times", calls)
	}
}
