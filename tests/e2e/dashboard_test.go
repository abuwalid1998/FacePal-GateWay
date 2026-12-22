//go:build e2e

package e2e

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

// The bank dashboard end to end (stage U): Sandbox Bank B's staff sign in through the bank's
// realm (the sign-in simulator) with a second factor; their BFF reads the bank's payments
// through the edge, the cell router (OAuth) and gateway-api; a refund proposed by one person and
// approved by another reaches gateway-api with both signed headers, made with the bank's own
// Vault key and checked against the public half that actor-keys put in the tenant file.

var noFollow = &http.Client{
	Timeout:       15 * time.Second,
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// browser keeps the BFF's cookies, as a browser does for its origin.
type browser struct {
	t       *testing.T
	bff     string
	cookies map[string]string
	csrf    string
}

func (b *browser) do(method, path string, body any, headers map[string]string) (*http.Response, []byte) {
	b.t.Helper()
	target := path
	if !strings.HasPrefix(path, "http") {
		target = b.bff + path
	}
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, _ := http.NewRequest(method, target, rdr)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if strings.HasPrefix(target, b.bff) {
		for k, v := range b.cookies {
			req.AddCookie(&http.Cookie{Name: k, Value: v})
		}
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := noFollow.Do(req)
	if err != nil {
		b.t.Fatalf("%s %s: %v", method, target, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if strings.HasPrefix(target, b.bff) {
		for _, c := range resp.Cookies() {
			if c.MaxAge < 0 || c.Value == "" {
				delete(b.cookies, c.Name)
			} else {
				b.cookies[c.Name] = c.Value
			}
		}
	}
	return resp, raw
}

// signIn runs the code flow as a browser would; the sign-in page is the simulator's login_hint.
func signIn(t *testing.T, bff, user string) (*browser, int, map[string]any) {
	t.Helper()
	b := &browser{t: t, bff: bff, cookies: map[string]string{}}
	resp, _ := b.do("GET", "/auth/login", nil, nil)
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("login: %d", resp.StatusCode)
	}
	to, _ := url.Parse(resp.Header.Get("Location"))
	q := to.Query()
	if q.Get("code_challenge_method") != "S256" || q.Get("client_id") != "dashboard-bff" {
		t.Fatalf("authorization request: %s", to)
	}
	q.Set("login_hint", user)
	to.RawQuery = q.Encode()
	resp, _ = b.do("GET", to.String(), nil, nil)
	back := resp.Header.Get("Location")
	if resp.StatusCode != http.StatusFound || !strings.HasPrefix(back, bff+"/auth/callback?") {
		t.Fatalf("realm sent the browser to %q (%d)", back, resp.StatusCode)
	}
	resp, raw := b.do("GET", back, nil, nil)
	out := map[string]any{}
	if resp.StatusCode != http.StatusOK {
		_ = json.Unmarshal(raw, &out)
		return b, resp.StatusCode, out
	}
	resp, raw = b.do("GET", "/api/me", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("me: %d %s", resp.StatusCode, raw)
	}
	_ = json.Unmarshal(raw, &out)
	b.csrf, _ = out["csrf_token"].(string)
	return b, http.StatusOK, out
}

func (b *browser) json(method, path string, body any, want int) map[string]any {
	b.t.Helper()
	h := map[string]string{}
	if method != "GET" {
		keys++
		h["X-CSRF-Token"] = b.csrf
		h["Idempotency-Key"] = fmt.Sprintf("e2e-dash-%d-%d", time.Now().UnixNano(), keys)
	}
	resp, raw := b.do(method, path, body, h)
	if resp.StatusCode != want {
		b.t.Fatalf("%s %s: %d, want %d: %s", method, path, resp.StatusCode, want, raw)
	}
	out := map[string]any{}
	if len(raw) > 0 {
		if err := json.Unmarshal(raw, &out); err != nil {
			b.t.Fatalf("%s %s: %v: %s", method, path, err, raw)
		}
	}
	return out
}

func addUser(t *testing.T, signinURL, username string, roles, amr []string) {
	t.Helper()
	call(t, "POST", signinURL+"/admin/users", "", map[string]any{
		"username": username, "sub": "u-" + strings.ReplaceAll(username, ".", "-"), "name": username, "roles": roles, "amr": amr,
	}, 204, nil)
}

func items(t *testing.T, page map[string]any) []map[string]any {
	t.Helper()
	var out []map[string]any
	list, _ := page["items"].([]any)
	for _, it := range list {
		if m, ok := it.(map[string]any); ok {
			out = append(out, m)
		}
	}
	return out
}

func TestDashboardSignInReadsAndSignedActions(t *testing.T) {
	bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL")
	if bff == "" || signinURL == "" {
		t.Skip("the dashboard is not running (E2E_BFF_URL, E2E_SIGNIN_URL)")
	}
	mfa := []string{"pwd", "otp"}
	addUser(t, signinURL, "ops.e2e", []string{"OPS"}, mfa)
	addUser(t, signinURL, "sup.e2e", []string{"SUP"}, mfa)
	addUser(t, signinURL, "vwr.e2e", []string{"VWR"}, mfa)
	addUser(t, signinURL, "aud.e2e", []string{"AUD"}, mfa)
	addUser(t, signinURL, "ops.nomfa", []string{"OPS"}, []string{"pwd"})

	// A payment from Sandbox Bank B's customer, credited.
	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "23.40")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	// AD-03: a password alone is not enough.
	if _, status, out := signIn(t, bff, "ops.nomfa"); status != http.StatusForbidden || out["code"] != "MFA_REQUIRED" {
		t.Fatalf("without a second factor: %d %v", status, out)
	}

	ops, status, me := signIn(t, bff, "ops.e2e")
	if status != http.StatusOK || !slices.Contains(me["roles"].([]any), any("OPS")) || ops.csrf == "" {
		t.Fatalf("me: %d %v", status, me)
	}

	// TX-01: the bank's payments through the edge (OAuth), the cell router and gateway-api.
	found := items(t, ops.json("GET", "/api/payments?q="+paymentID, nil, http.StatusOK))
	if len(found) != 1 || found[0]["id"] != paymentID || found[0]["status"] != "CREDITED" || found[0]["amount"] != "23.40" {
		t.Fatalf("search: %v", found)
	}
	// The cell sends no customer identifier or account reference to the dashboard at all.
	for _, k := range []string{"customer_fpid", "debtor_account", "masked_account", "account_token"} {
		if v, ok := found[0][k]; ok && v != nil {
			t.Fatalf("%s reached the browser: %v", k, found[0])
		}
	}
	// AN-02: the journey, from the engine's recorded transitions.
	journey := items(t, ops.json("GET", "/api/payments/"+paymentID+"/journey", nil, http.StatusOK))
	if len(journey) == 0 || !slices.ContainsFunc(journey, func(s map[string]any) bool { return s["status"] == "CREDITED" }) {
		t.Fatalf("journey: %v", journey)
	}
	// CM-02: a viewer reads the same payment, but may not start an action.
	viewer, _, _ := signIn(t, bff, "vwr.e2e")
	// TX-05 (ADR-0075): the bank's own ISO 20022 messages, through its real connector.
	trail := items(t, ops.json("GET", "/api/payments/"+paymentID+"/messages", nil, http.StatusOK))
	var types []string
	for _, m := range trail {
		types = append(types, fmt.Sprint(m["type"], " ", m["direction"]))
		if raw, _ := m["raw_xml"].(string); !strings.Contains(raw, "<Document") {
			t.Fatalf("a message without its XML: %v", m)
		}
	}
	if !slices.Contains(types, "pacs.008 sent") || !slices.Contains(types, "pacs.002 received") {
		t.Fatalf("message trail: %v", types)
	}
	// TX-06 (ADR-0076): the approval the phone signed, checked again now.
	proof := ops.json("GET", "/api/payments/"+paymentID+"/evidence", nil, http.StatusOK)
	if signed, _ := proof["challenge"].(map[string]any); proof["signature_valid"] != true || signed["amount"] == nil || signed["nonce"] != nil {
		t.Fatalf("signature evidence: %v", proof)
	}
	if seen := items(t, viewer.json("GET", "/api/payments?q="+paymentID, nil, http.StatusOK)); len(seen) != 1 {
		t.Fatalf("viewer: %v", seen)
	}
	refused := viewer.json("POST", "/api/actions", map[string]any{
		"action": "request_refund", "target": paymentID, "reason": "a viewer tries",
		"params": map[string]any{"amount": "1.00", "currency": "ILS"},
	}, http.StatusForbidden)
	if refused["code"] == nil {
		t.Fatalf("viewer refusal: %v", refused)
	}

	// BR-09, RS-07: one person proposes a refund, another approves it. gateway-api verifies both
	// signed headers against the key actor-keys wrote and passes the refund to the transaction
	// engine, which has the merchant's bank send it back (ADR-0047). A header it did not trust
	// would have been ACTOR_UNKNOWN_KEY or ACTOR_SIGNATURE_INVALID.
	proposed := ops.json("POST", "/api/actions", map[string]any{
		"action": "request_refund", "target": paymentID, "reason": "e2e: the customer returned the goods",
		"params": map[string]any{"amount": "23.40", "currency": "ILS", "note": "the whole payment"},
	}, http.StatusCreated)
	id, _ := proposed["id"].(string)
	if proposed["status"] != "PENDING" || id == "" {
		t.Fatalf("proposed: %v", proposed)
	}
	ops.json("POST", "/api/actions/"+id+"/approve", nil, http.StatusForbidden) // never your own
	sup, _, _ := signIn(t, bff, "sup.e2e")
	done := sup.json("POST", "/api/actions/"+id+"/approve", nil, http.StatusOK)
	if done["status"] != "DONE" || done["checker_id"] != "u-sup-e2e" {
		t.Fatalf("approved: %v", done)
	}
	// The merchant's bank sends the money back; later tests start from settled balances.
	waitFor(t, paymentID, "REFUNDED", 60*time.Second)
	if log := os.Getenv("E2E_GATEWAY_API_LOG"); log != "" {
		raw, _ := os.ReadFile(log)
		for _, bad := range []string{"ACTOR_", "CHECKER_", "X-FacePal-Actor:", "eyJ"} {
			if bytes.Contains(raw, []byte(bad)) {
				t.Fatalf("gateway-api log holds %q", bad)
			}
		}
	}

	// AD-05: the audit chain holds and verifies.
	auditor, _, _ := signIn(t, bff, "aud.e2e")
	check := auditor.json("GET", "/api/audit/verify", nil, http.StatusOK)
	if check["ok"] != true || check["entries"].(float64) < 5 {
		t.Fatalf("audit chain: %v", check)
	}

	// ADR-0032: the pages come from the BFF, with its security headers.
	if os.Getenv("E2E_DASHBOARD_PAGES") != "" {
		resp, raw := auditor.do("GET", "/payments", nil, nil)
		if resp.StatusCode != http.StatusOK || !bytes.Contains(raw, []byte(`id="root"`)) ||
			!strings.Contains(resp.Header.Get("Content-Security-Policy"), "frame-ancestors 'none'") {
			t.Fatalf("page: %d %q", resp.StatusCode, resp.Header.Get("Content-Security-Policy"))
		}
	}
	t.Logf("dashboard: %s found, journey of %d steps, refund %s verified by gateway-api, audit chain of %v entries",
		paymentID, len(journey), id, check["entries"])
}

// RS-06 (ADR-0047): a recall proposed by one person and approved by another reaches the bank as a
// camt.056 through the connector; the bank's ACCR answer moves the payment to REFUNDED. The
// payment's detail shows the window before and the accepted recall after.
func TestDashboardRecallIsProposedApprovedAndAnswered(t *testing.T) {
	bff, signinURL := os.Getenv("E2E_BFF_URL"), os.Getenv("E2E_SIGNIN_URL")
	if bff == "" || signinURL == "" {
		t.Skip("the dashboard is not running (E2E_BFF_URL, E2E_SIGNIN_URL)")
	}
	mfa := []string{"pwd", "otp"}
	addUser(t, signinURL, "ops.recall", []string{"OPS"}, mfa)
	addUser(t, signinURL, "sup.recall", []string{"SUP"}, mfa)

	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "17.25")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	ops, _, _ := signIn(t, bff, "ops.recall")
	before := ops.json("GET", "/api/payments/"+paymentID, nil, http.StatusOK)
	if until, _ := before["recall_until"].(string); until == "" {
		t.Fatalf("a credited payment shows no recall window: %v", before)
	}
	proposed := ops.json("POST", "/api/actions", map[string]any{
		"action": "request_recall", "target": paymentID, "reason": "e2e: paid twice for one basket",
		"params": map[string]any{"reason_code": "DUPL"},
	}, http.StatusCreated)
	id, _ := proposed["id"].(string)
	if proposed["status"] != "PENDING" || id == "" {
		t.Fatalf("proposed: %v", proposed)
	}
	sup, _, _ := signIn(t, bff, "sup.recall")
	if done := sup.json("POST", "/api/actions/"+id+"/approve", nil, http.StatusOK); done["status"] != "DONE" {
		t.Fatalf("approved: %v", done)
	}
	waitFor(t, paymentID, "REFUNDED", 60*time.Second)

	after := ops.json("GET", "/api/payments/"+paymentID, nil, http.StatusOK)
	recalls, _ := after["recalls"].([]any)
	if len(recalls) != 1 {
		t.Fatalf("recalls on the detail: %v", after)
	}
	r := recalls[0].(map[string]any)
	// answer_code is the bank's reason for a refusal; an accepted recall has none.
	if r["status"] != "ACCEPTED" || r["reason_code"] != "DUPL" || r["answer_code"] != nil {
		t.Fatalf("recall: %v", r)
	}
	if v := after["recall_until"]; v != nil {
		t.Fatalf("a refunded payment still offers a recall: %v", after)
	}
	t.Logf("recall %s of %s accepted by the bank", r["id"], paymentID)
}
