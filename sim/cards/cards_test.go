package cards

import (
	"bytes"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
)

type world struct {
	t      *testing.T
	sim    *Sim
	srv    *httptest.Server
	secret []byte
	mdes   schemeauth.OAuth1
	seen   chan map[string]any // notifications the token requestor received
}

func newWorld(t *testing.T) *world {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048) // generated at test time
	if err != nil {
		t.Fatal(err)
	}
	w := &world{t: t, secret: []byte("vts-shared-secret"), seen: make(chan map[string]any, 10)}
	requestor := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if strings.Contains(r.URL.Path, "visa") {
			if schemeauth.VerifyXPayToken(w.secret, r.Header.Get("x-pay-token"), time.Now(), time.Minute, r.URL.Path, r.URL.RawQuery, body) != nil {
				rw.WriteHeader(401)
				return
			}
		}
		var m map[string]any
		_ = json.Unmarshal(body, &m)
		w.seen <- m
		rw.WriteHeader(200)
	}))
	t.Cleanup(requestor.Close)
	w.sim = New(Config{VTSAPIKey: "vts-key", VTSSecret: w.secret, MDESConsumerKey: "mdes-consumer", MDESKey: &key.PublicKey,
		NotifyVTS: requestor.URL + "/v1/schemes/visa/notifications", NotifyMDES: requestor.URL + "/v1/schemes/mastercard/notifications"})
	w.srv = httptest.NewServer(w.sim.Routes())
	t.Cleanup(w.srv.Close)
	w.mdes = schemeauth.OAuth1{ConsumerKey: "mdes-consumer", Key: key}
	return w
}

func (w *world) do(method, path string, body any, header map[string]string) (int, map[string]any) {
	w.t.Helper()
	var b []byte
	if body != nil {
		b, _ = json.Marshal(body)
	}
	req, _ := http.NewRequest(method, w.srv.URL+path, bytes.NewReader(b))
	req.Header.Set("Content-Type", "application/json")
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	var out map[string]any
	_ = json.Unmarshal(raw, &out)
	if out == nil && len(raw) > 0 && raw[0] == '[' {
		var list []any
		_ = json.Unmarshal(raw, &list)
		out = map[string]any{"list": list}
	}
	return resp.StatusCode, out
}

// vts calls VTS as the token service does: apiKey query, x-pay-token over path, query and body.
func (w *world) vts(path string, body any) (int, map[string]any) {
	b, _ := json.Marshal(body)
	q := "apiKey=vts-key"
	tok := schemeauth.XPayToken(w.secret, time.Now(), path, q, b)
	req, _ := http.NewRequest("POST", w.srv.URL+path+"?"+q, bytes.NewReader(b))
	req.Header.Set("x-pay-token", tok)
	return w.send(req)
}

func (w *world) mdesCall(path string, body any) (int, map[string]any) {
	b, _ := json.Marshal(body)
	u := w.srv.URL + path
	h, err := w.mdes.Header("POST", u, b)
	if err != nil {
		w.t.Fatal(err)
	}
	req, _ := http.NewRequest("POST", u, bytes.NewReader(b))
	req.Header.Set("Authorization", h)
	return w.send(req)
}

func (w *world) send(req *http.Request) (int, map[string]any) {
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

func (w *world) push(scheme, number string) string {
	w.t.Helper()
	st, out := w.do("POST", "/issuer/v1/push-provisioning", map[string]string{"scheme": scheme, "card_number": number,
		"expiry_month": "12", "expiry_year": "2030"}, nil)
	if st != 200 {
		w.t.Fatalf("push provisioning %d %v", st, out)
	}
	return out["provisioning_payload"].(string)
}

func (w *world) visaToken(number string) string {
	w.t.Helper()
	st, out := w.vts("/vts/provisionedTokens", map[string]any{"clientAppID": "facepal", "clientWalletAccountID": "fp_1",
		"encPaymentInstrument": w.push("visa", number), "protectionType": "SOFTWARE", "presentationType": []string{"IN_APP"}})
	if st != 200 {
		w.t.Fatalf("provision %d %v", st, out)
	}
	return out["vProvisionedTokenID"].(string)
}

type paymentToken struct{ value, month, year, cryptogram, eci string }

func (w *world) visaPaymentData(ref string) paymentToken {
	w.t.Helper()
	st, out := w.vts("/vts/provisionedTokens/"+ref+"/payment", map[string]string{"clientPaymentDataID": "pay_1"})
	if st != 200 {
		w.t.Fatalf("payment data %d %v", st, out)
	}
	ti := out["tokenInfo"].(map[string]any)
	ex := ti["expirationDate"].(map[string]any)
	ci := out["cryptogramInfo"].(map[string]any)
	return paymentToken{ti["token"].(string), ex["month"].(string), ex["year"].(string), ci["cryptogram"].(string), ci["eci"].(string)}
}

func (w *world) authorise(id, amount, scheme string, p paymentToken) (int, map[string]any) {
	return w.do("POST", "/acquirer/v1/authorisations", map[string]any{
		"authorisation_id": id, "merchant": map[string]string{"id": "mer_001", "name": "Sandbox Supermarket"},
		"amount": amount, "currency": "ILS",
		"payment_token": map[string]string{"scheme": scheme, "value": p.value, "expiry_month": p.month, "expiry_year": p.year,
			"cryptogram": p.cryptogram, "eci": p.eci},
	}, map[string]string{"Idempotency-Key": "k-" + id + "-" + amount})
}

func TestTestCardsAreLuhnValid(t *testing.T) {
	for _, c := range TestCards() {
		if !Luhn(c.Number) {
			t.Errorf("%s card ending %s fails Luhn", c.Scheme, c.Number[len(c.Number)-4:])
		}
	}
	if Luhn("4111111111111112") || !Luhn(luhnComplete("489537123456789")) {
		t.Error("Luhn")
	}
}

func TestVisaTokenPaysThroughTheAcquirerOnce(t *testing.T) {
	w := newWorld(t)
	ref := w.visaToken("4111111111111111")
	p := w.visaPaymentData(ref)
	if !Luhn(p.value) || p.value == "4111111111111111" || !strings.HasPrefix(p.value, "489537") {
		t.Fatal("a token is a different, Luhn-valid number from the token range")
	}
	st, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "87.50", "visa", p)
	if st != 200 || a["status"] != "APPROVED" || a["response_code"] != "00" || len(a["authorisation_code"].(string)) != 6 {
		t.Fatalf("authorise %d %v", st, a)
	}
	// The same request again is the same answer; the money moves once.
	st, again := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "87.50", "visa", p)
	if st != 200 || again["authorisation_code"] != a["authorisation_code"] {
		t.Fatalf("repeat %d %v", st, again)
	}
	// Another body for the same authorisation is refused.
	if st, _ := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "99.00", "visa", p); st != 409 {
		t.Fatalf("other body %d", st)
	}
	// A cryptogram is good for one authorisation.
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0B", "1.00", "visa", p); a["response_code"] != "63" {
		t.Fatalf("reused cryptogram %v", a)
	}
	// Over the balance: 51.
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0C", "6000.00", "visa", w.visaPaymentData(ref)); a["response_code"] != "51" {
		t.Fatalf("over balance %v", a)
	}
	// GET finds it; a reversal gives the money back.
	if st, got := w.do("GET", "/acquirer/v1/authorisations/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", nil, nil); st != 200 || got["status"] != "APPROVED" {
		t.Fatalf("get %d %v", st, got)
	}
	if _, rv := w.do("POST", "/acquirer/v1/authorisations/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A/reversals", nil, map[string]string{"Idempotency-Key": "r1"}); rv["status"] != "REVERSED" {
		t.Fatalf("reversal %v", rv)
	}
}

func TestVisaRequestsMustBeSigned(t *testing.T) {
	w := newWorld(t)
	b, _ := json.Marshal(map[string]string{"encPaymentInstrument": "x"})
	req, _ := http.NewRequest("POST", w.srv.URL+"/vts/provisionedTokens?apiKey=vts-key", bytes.NewReader(b))
	req.Header.Set("x-pay-token", schemeauth.XPayToken([]byte("wrong"), time.Now(), "/vts/provisionedTokens", "apiKey=vts-key", b))
	if st, _ := w.send(req); st != 401 {
		t.Fatalf("wrong secret %d", st)
	}
	req, _ = http.NewRequest("POST", w.srv.URL+"/vts/provisionedTokens?apiKey=other", bytes.NewReader(b))
	req.Header.Set("x-pay-token", schemeauth.XPayToken(w.secret, time.Now(), "/vts/provisionedTokens", "apiKey=other", b))
	if st, _ := w.send(req); st != 401 {
		t.Fatalf("wrong api key %d", st)
	}
}

func TestIssuerAndNetworkDeclines(t *testing.T) {
	w := newWorld(t)
	if st, out := w.vts("/vts/provisionedTokens", map[string]any{"encPaymentInstrument": w.push("visa", "4000000000000069")}); st != 403 {
		t.Fatalf("not eligible %d %v", st, out)
	}
	ref := w.visaToken("4000000000000002")
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0D", "5.00", "visa", w.visaPaymentData(ref)); a["status"] != "DECLINED" || a["response_code"] != "05" {
		t.Fatalf("do not honour %v", a)
	}
	// A token number nobody issued, or a wrong expiry, never reaches the issuer.
	good := w.visaPaymentData(w.visaToken("4111111111111111"))
	bad := good
	bad.value = luhnComplete("489537000000000")
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0E", "5.00", "visa", bad); a["response_code"] != "14" {
		t.Fatalf("unknown token %v", a)
	}
	bad = good
	bad.month = "01"
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0F", "5.00", "visa", bad); a["response_code"] != "54" {
		t.Fatalf("wrong expiry %v", a)
	}
}

func TestMastercardTokenizeTransactAndOAuth(t *testing.T) {
	w := newWorld(t)
	st, out := w.mdesCall("/mdes/digitization/static/1/0/tokenize", map[string]any{"requestId": "r1", "tokenType": "CLOUD",
		"tokenRequestorId": "50123456789", "fundingAccountInfo": map[string]string{"pushAccountReceipt": w.push("mastercard", "5555555555554444")}})
	if st != 200 || out["decision"] != "APPROVED" {
		t.Fatalf("tokenize %d %v", st, out)
	}
	tur := out["tokenUniqueReference"].(string)
	info := out["tokenInfo"].(map[string]any)
	if info["accountPanSuffix"] != "4444" || len(info["tokenExpiry"].(string)) != 4 {
		t.Fatalf("token info %v", info)
	}
	st, tx := w.mdesCall("/mdes/remotetransaction/static/1/0/transact", map[string]string{"requestId": "r2", "tokenUniqueReference": tur,
		"dsrpType": "UCAF", "unpredictableNumber": "1A2B3C4D"})
	if st != 200 {
		t.Fatalf("transact %d %v", st, tx)
	}
	d := tx["transactionData"].(map[string]any)
	exp := d["applicationExpiryDate"].(string) // YYMMDD
	p := paymentToken{d["accountNumber"].(string), exp[2:4], "20" + exp[:2], d["de48se43Data"].(string), d["eci"].(string)}
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0G", "20.00", "mastercard", p); a["status"] != "APPROVED" {
		t.Fatalf("authorise %v", a)
	}
	// The same OAuth header twice is a replay.
	b, _ := json.Marshal(map[string]any{"requestId": "r3", "tokenUniqueReferences": []string{tur}})
	u := w.srv.URL + "/mdes/digitization/static/1/0/suspend"
	h, _ := w.mdes.Header("POST", u, b)
	for i, want := range []int{200, 401} {
		req, _ := http.NewRequest("POST", u, bytes.NewReader(b))
		req.Header.Set("Authorization", h)
		if st, _ := w.send(req); st != want {
			t.Fatalf("call %d: %d, want %d", i, st, want)
		}
	}
	// Not eligible: DECLINED, no token.
	if _, out := w.mdesCall("/mdes/digitization/static/1/0/tokenize", map[string]any{"requestId": "r4", "fundingAccountInfo": map[string]string{
		"pushAccountReceipt": w.push("mastercard", "5555555555554444")}}); out["decision"] != "APPROVED" {
		t.Fatalf("second token for the same card %v", out)
	}
	w.sim.book.Arm("4444", "not-eligible", 1)
	if _, out := w.mdesCall("/mdes/digitization/static/1/0/tokenize", map[string]any{"requestId": "r5", "fundingAccountInfo": map[string]string{
		"pushAccountReceipt": w.push("mastercard", "5555555555554444")}}); out["decision"] != "DECLINED" || out["tokenUniqueReference"] != nil {
		t.Fatalf("not eligible %v", out)
	}
}

func TestLifecycleChangesWhatPays(t *testing.T) {
	w := newWorld(t)
	ref := w.visaToken("4111111111111111")
	if st, out := w.vts("/vts/provisionedTokens/"+ref+"/suspend", map[string]any{"updateReason": map[string]string{"reasonCode": "CUSTOMER_CONFIRMED"}}); st != 200 || out["tokenStatus"] != "SUSPENDED" {
		t.Fatalf("suspend %d %v", st, out)
	}
	if st, _ := w.vts("/vts/provisionedTokens/"+ref+"/payment", map[string]string{"clientPaymentDataID": "x"}); st != 403 {
		t.Fatalf("payment data for a suspended token %d", st)
	}
	w.vts("/vts/provisionedTokens/"+ref+"/resume", map[string]any{})
	p := w.visaPaymentData(ref)
	w.vts("/vts/provisionedTokens/"+ref+"/delete", map[string]any{})
	if _, out := w.vts("/vts/provisionedTokens/"+ref+"/resume", map[string]any{}); out["tokenStatus"] != "DEACTIVATED" {
		t.Fatalf("a deleted token came back: %v", out)
	}
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0H", "5.00", "visa", p); a["response_code"] != "14" {
		t.Fatalf("deleted token paid %v", a)
	}
	_, list := w.do("GET", "/admin/cards/1111/tokens", nil, nil)
	if l := list["list"].([]any); len(l) != 1 || l[0].(map[string]any)["status"] != "DEACTIVATED" {
		t.Fatalf("admin tokens %v", list)
	}
}

func TestSchemeNotifiesTheTokenRequestor(t *testing.T) {
	w := newWorld(t)
	ref := w.visaToken("4111111111111111")
	if st, out := w.do("POST", "/admin/tokens/"+ref+"/status", map[string]string{"status": "SUSPENDED"}, nil); st != 204 {
		t.Fatalf("admin status %d %v", st, out)
	}
	got := <-w.seen // signed with x-pay-token, checked by the fake requestor
	if got["vProvisionedTokenID"] != ref || got["tokenStatus"] != "SUSPENDED" {
		t.Fatalf("notification %v", got)
	}
}

func TestReversalBeforeTheAuthorisationWins(t *testing.T) {
	w := newWorld(t)
	w.do("POST", "/acquirer/v1/authorisations/pay_01JF8Q2K9D4X7M5N3P2R6S8T0J/reversals", nil, map[string]string{"Idempotency-Key": "r"})
	if _, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0J", "5.00", "visa", w.visaPaymentData(w.visaToken("4111111111111111"))); a["status"] != "REVERSED" {
		t.Fatalf("late authorisation %v", a)
	}
}

func TestConcurrentAuthorisationsMoveMoneyOnce(t *testing.T) {
	w := newWorld(t)
	p := w.visaPaymentData(w.visaToken("4111111111111111"))
	var wg sync.WaitGroup
	codes := make(chan any, 8)
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, a := w.authorise("pay_01JF8Q2K9D4X7M5N3P2R6S8T0K", "100.00", "visa", p)
			codes <- a["authorisation_code"]
		}()
	}
	wg.Wait()
	close(codes)
	first := <-codes
	for c := range codes {
		if c != first {
			t.Fatal("two different authorisations for one ID")
		}
	}
	if bal := w.sim.cards["4111111111111111"].Balance.String(); bal != "4900.00" {
		t.Fatalf("balance %s, want 4900.00", bal)
	}
}
