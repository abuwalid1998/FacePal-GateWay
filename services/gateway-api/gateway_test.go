package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/actor"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

var update = flag.Bool("update", false, "rewrite operations.json")

func TestOperationsAreCurrent(t *testing.T) {
	contract, err := os.ReadFile("../../contracts/openapi/gateway-v1.yaml")
	if err != nil {
		t.Fatal(err)
	}
	policy, err := os.ReadFile("../dashboard-bff/policy/data.json")
	if err != nil {
		t.Fatal(err)
	}
	ops, err := buildOperations(contract, policy)
	if err != nil {
		t.Fatal(err)
	}
	want, _ := json.MarshalIndent(ops, "", "  ")
	want = append(want, '\n')
	if *update {
		if err := os.WriteFile("operations.json", want, 0o644); err != nil {
			t.Fatal(err)
		}
		return
	}
	if !bytes.Equal(want, operationsJSON) {
		t.Fatal("operations.json is stale: go test ./services/gateway-api -run TestOperationsAreCurrent -update")
	}
}

func TestTheTableMatchesTheBRD(t *testing.T) {
	ops, err := loadOperations()
	if err != nil {
		t.Fatal(err)
	}
	// 48 from the BRD's API table, plus getFaceCheckStats for FC-04 (ADR-0040) and the Fraud
	// centre's listHeldPayments, listFraudCases, addFraudCaseEntry, referFraudCase and
	// getFraudStats (ADR-0041), and the Merchants module's listMerchantPayments and
	// listMerchantActivity (ADR-0044), the rollout's history listSdkSettingsHistory (ADR-0061)
	// and the phones per rollout version getSdkDeviceSummary (ADR-0062), the bank's working time
	// putBankCalendar (ADR-0070), and the settings' history listIntegrationSettingsHistory and
	// the connection test checkIntegrationConnection (ADR-0077).
	if len(ops) != 62 {
		t.Fatalf("gateway-v1 has 62 operations, table has %d", len(ops))
	}
	// ME-03, ADR-0044: reinstating a merchant is made and checked as suspending it is.
	for _, id := range []string{"suspendMerchant", "reinstateMerchant"} {
		if m := ops[id]; !m.Checker || strings.Join(m.Makers, ",") != "CMP,FRA" || strings.Join(m.Checkers, ",") != "FRM" {
			t.Fatalf("%s: %+v", id, m)
		}
	}
	// ADR-0030: report data is a read, run by the dashboard for its user.
	if ops["getReportData"].Actor {
		t.Fatal("getReportData carries no acting user")
	}
	recall := ops["requestRecall"]
	if !recall.Actor || !recall.Checker || strings.Join(recall.Makers, ",") != "FRA,OPS" || strings.Join(recall.Checkers, ",") != "FRM,SUP" {
		t.Fatalf("requestRecall: %+v", recall)
	}
	if ops["getPaymentDetail"].Actor {
		t.Fatal("reads carry no acting user")
	}
	// ADR-0028: assigning and resolving needs no checker; fixes that can move money do.
	if ex := ops["updateException"]; !ex.Actor || ex.Checker || strings.Join(ex.Makers, ",") != "OPS,SUP" {
		t.Fatalf("updateException: %+v", ex)
	}
	if fix := ops["applyExceptionFix"]; !fix.Checker || strings.Join(fix.Makers, ",") != "OPS,SUP" || strings.Join(fix.Checkers, ",") != "SUP" {
		t.Fatalf("applyExceptionFix: %+v", fix)
	}
}

func TestEveryUpstreamIsAGatewayOperation(t *testing.T) {
	ops, _ := loadOperations()
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	for op := range ups {
		if _, ok := ops[op]; !ok {
			t.Errorf("upstreams.yaml names %s, which gateway-v1 does not have", op)
		}
	}
}

// --- the front door ------------------------------------------------------------------------

type rig struct {
	t        *testing.T
	key      *ecdsa.PrivateKey
	gw       *Gateway
	upstream *httptest.Server
	got      []*http.Request
	bodies   []string
}

func newRig(t *testing.T) *rig {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	ops, _ := loadOperations()
	r := &rig{t: t, key: k}
	r.upstream = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		b, _ := io.ReadAll(req.Body)
		r.got = append(r.got, req)
		r.bodies = append(r.bodies, string(b))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	t.Cleanup(r.upstream.Close)
	r.gw = &Gateway{
		Cell: "cell-01",
		Tenants: map[string]tenants.Tenant{
			"sbka": {ID: "sbka", Cell: "cell-01", Dashboard: tenants.Dashboard{ClientID: "sbka-dashboard"},
				Operations: tenants.Operations{ReportsClientID: "sbka-pilot-reports"}},
			"sbkb": {ID: "sbkb", Cell: "cell-01"},
			"sbkc": {ID: "sbkc", Cell: "cell-02", Dashboard: tenants.Dashboard{ClientID: "sbkc-dashboard"}},
		},
		Verifier: &actor.Verifier{Keys: actor.TenantKeys{"sbka": {"dashboard-bff-v1": &k.PublicKey}}, Replay: &actor.MemoryReplay{}},
		Ops:      ops,
		Upstreams: map[string]Upstream{
			"requestRecall":         {Service: "transaction-engine", Prefix: "/internal/gateway"},
			"resendMerchantWebhook": {Service: "notifications"},
			"getPaymentDetail":      {Service: "transaction-engine", Prefix: "/internal/gateway"},
			"getReportData":         {Service: "transaction-engine", Prefix: "/internal/gateway"},
			"getSdkSettings":        {Service: "payment-request", Prefix: "/internal/gateway"},
		},
		Resolve:   func(string) string { return r.upstream.URL },
		Transport: http.DefaultTransport,
		Log:       slog.New(slog.NewTextHandler(io.Discard, nil)),
	}
	return r
}

func (r *rig) sign(typ, sub, role, op string, extra map[string]any) string {
	jti := make([]byte, 16)
	_, _ = rand.Read(jti)
	c := map[string]any{
		"iss": "dashboard:sbka", "aud": "facepal-gateway", "sub": sub, "role": role, "base": role, "tenant": "sbka", "op": op,
		"iat": time.Now().Unix(), "exp": time.Now().Unix() + 60, "jti": hex.EncodeToString(jti),
	}
	for k, v := range extra {
		c[k] = v
	}
	p, _ := json.Marshal(c)
	enc := base64.RawURLEncoding.EncodeToString
	in := enc([]byte(fmt.Sprintf(`{"alg":"ES256","kid":"dashboard-bff-v1","typ":%q}`, typ))) + "." + enc(p)
	d := sha256.Sum256([]byte(in))
	rr, ss, _ := ecdsa.Sign(rand.Reader, r.key, d[:])
	sig := make([]byte, 64)
	rr.FillBytes(sig[:32])
	ss.FillBytes(sig[32:])
	return in + "." + enc(sig)
}

type call struct {
	method, path, op, tenant, client, caller, actor, checker, body string
	extra                                                          map[string]string
}

func (r *rig) do(c call) *httptest.ResponseRecorder {
	if c.tenant == "" {
		c.tenant = "sbka"
	}
	if c.client == "" {
		c.client = "sbka-dashboard"
	}
	if c.caller == "" {
		c.caller = "oauth"
	}
	req := httptest.NewRequest(c.method, c.path, strings.NewReader(c.body)).WithContext(context.Background())
	req.Header.Set("X-FacePal-Operation", c.op)
	req.Header.Set("X-FacePal-Tenant", c.tenant)
	req.Header.Set("X-FacePal-Client", c.client)
	req.Header.Set("X-FacePal-Caller", c.caller)
	req.Header.Set("Idempotency-Key", "act_1")
	if c.actor != "" {
		req.Header.Set("X-FacePal-Actor", c.actor)
	}
	if c.checker != "" {
		req.Header.Set("X-FacePal-Checker", c.checker)
	}
	for k, v := range c.extra {
		req.Header.Set(k, v)
	}
	w := httptest.NewRecorder()
	r.gw.ServeHTTP(w, req)
	return w
}

func problemCode(w *httptest.ResponseRecorder) string {
	var p struct {
		Code string `json:"code"`
	}
	_ = json.Unmarshal(w.Body.Bytes(), &p)
	return p.Code
}

const recallBody = `{"reason_code":"DUPL"}`

func (r *rig) checkerFor(sub, role, body string) string {
	sum := sha256.Sum256([]byte(body))
	return r.sign(actor.CheckerType, sub, role, "requestRecall", map[string]any{"action": "act_1", "req": base64.RawURLEncoding.EncodeToString(sum[:])})
}

func TestARecallSignedByMakerAndCheckerReachesItsOwnerWithVerifiedIdentities(t *testing.T) {
	r := newRig(t)
	w := r.do(call{
		method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
		actor:   r.sign(actor.ActorType, "u_ops", "OPS", "requestRecall", nil),
		checker: r.checkerFor("u_sup", "SUP", recallBody),
		extra:   map[string]string{"X-FacePal-Actor-Sub": "spoofed"},
	})
	if w.Code != 201 {
		t.Fatalf("got %d %s", w.Code, w.Body)
	}
	got := r.got[0]
	if got.URL.Path != "/internal/gateway/v1/payments/pay_1/recalls" || r.bodies[0] != recallBody {
		t.Fatalf("forwarded %s %q", got.URL.Path, r.bodies[0])
	}
	h := got.Header
	if h.Get("X-FacePal-Actor-Sub") != "u_ops" || h.Get("X-FacePal-Actor-Base") != "OPS" || h.Get("X-FacePal-Checker-Sub") != "u_sup" || h.Get("X-FacePal-Checker-Role") != "SUP" {
		t.Fatalf("identities: %v", h)
	}
	if h.Get("X-FacePal-Actor") != "" || h.Get("X-FacePal-Checker") != "" {
		t.Fatal("the signed headers must not travel further")
	}
	if h.Get("Idempotency-Key") != "act_1" || h.Get("X-FacePal-Tenant") != "sbka" {
		t.Fatalf("headers: %v", h)
	}
}

// Z.2 (ADR-0087): FacePal's own daily pilot summary reads nine aggregate reports and the rollout.
func TestThePilotReportsClientReadsItsReportsAndTheRolloutAndNothingElse(t *testing.T) {
	r := newRig(t)
	pilot := func(method, path, op string) *httptest.ResponseRecorder {
		return r.do(call{method: method, path: path, op: op, client: "sbka-pilot-reports"})
	}
	for _, id := range []string{"RP-01", "RP-03", "RP-05", "RP-09", "RP-10", "RP-11", "RP-16", "RP-17", "RP-30"} {
		if w := pilot("GET", "/v1/reports/"+id, "getReportData"); w.Code != 201 {
			t.Fatalf("%s: %d %s", id, w.Code, w.Body)
		}
	}
	if w := pilot("GET", "/v1/sdk/settings", "getSdkSettings"); w.Code != 201 {
		t.Fatalf("rollout: %d %s", w.Code, w.Body)
	}
	served := len(r.got)
	refused := []struct{ method, path, op string }{
		{"GET", "/v1/reports/RP-15", "getReportData"}, // the fraud case register
		{"GET", "/v1/reports/RP-18", "getReportData"}, // the watchlist
		{"GET", "/v1/reports/RP-01/", "getReportData"},
		{"GET", "/v1/payments", "searchPayments"},
		{"GET", "/v1/payments/pay_1", "getPaymentDetail"},
		{"PUT", "/v1/sdk/settings", "putSdkSettings"},
		{"POST", "/v1/payments/pay_1/recalls", "requestRecall"},
	}
	for _, c := range refused {
		if w := pilot(c.method, c.path, c.op); w.Code != 403 || problemCode(w) != "NOT_THE_DASHBOARD_CLIENT" {
			t.Errorf("%s %s: %d %s", c.method, c.path, w.Code, w.Body)
		}
	}
	if w := r.do(call{method: "GET", path: "/v1/reports/RP-01", op: "getReportData", tenant: "sbkb", client: "sbka-pilot-reports"}); w.Code != 403 {
		t.Errorf("another bank: %d", w.Code)
	}
	if w := r.do(call{method: "GET", path: "/v1/reports/RP-01", op: "getReportData", tenant: "sbkb", client: ""}); w.Code != 403 {
		t.Errorf("a bank without one: %d", w.Code)
	}
	if len(r.got) != served {
		t.Errorf("a refused call was forwarded")
	}
}

func TestRefusals(t *testing.T) {
	cases := map[string]struct {
		c      func(r *rig) call
		status int
		code   string
	}{
		"another bank's OAuth client": {func(r *rig) call {
			return call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail", client: "sbka-connector"}
		}, 403, "NOT_THE_DASHBOARD_CLIENT"},
		"a merchant": {func(r *rig) call {
			return call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail", caller: "merchant"}
		}, 403, "NOT_THE_DASHBOARD_CLIENT"},
		"a bank without a dashboard": {func(r *rig) call {
			return call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail", tenant: "sbkb", client: "sbkb-dashboard"}
		}, 403, "NOT_THE_DASHBOARD_CLIENT"},
		"a bank of another cell": {func(r *rig) call {
			return call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail", tenant: "sbkc", client: "sbkc-dashboard"}
		}, 421, "WRONG_CELL"},
		"no operation": {func(r *rig) call { return call{method: "GET", path: "/v1/x", op: "nope"} }, 404, "UNKNOWN_OPERATION"},
		"an action without an actor": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody}
		}, 403, "ACTOR_REQUIRED"},
		"a support agent making a recall": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
				actor: r.sign(actor.ActorType, "u_csa", "CSA", "requestRecall", nil), checker: r.checkerFor("u_sup", "SUP", recallBody)}
		}, 403, "ROLE_NOT_PERMITTED"},
		"a money-moving action without a checker": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "requestRecall", nil)}
		}, 403, "CHECKER_REQUIRED"},
		"the maker as checker": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "requestRecall", nil), checker: r.checkerFor("u_ops", "SUP", recallBody)}
		}, 403, "CHECKER_IS_MAKER"},
		"a checker whose role may not approve": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "requestRecall", nil), checker: r.checkerFor("u_ops2", "OPS", recallBody)}
		}, 403, "CHECKER_ROLE_NOT_PERMITTED"},
		"a body changed after approval": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: `{"reason_code":"FRAD"}`,
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "requestRecall", nil), checker: r.checkerFor("u_sup", "SUP", recallBody)}
		}, 403, "CHECKER_WRONG_BODY"},
		"an actor signed for another operation": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/recalls", op: "requestRecall", body: recallBody,
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "sendStatusInquiry", nil)}
		}, 403, "ACTOR_WRONG_OPERATION"},
		// Every operation in gateway-v1 has a role today (ADR-0044 gave reinstateMerchant its own);
		// an operation added to the contract before the policy names a role must still be refused.
		"an action no role may do yet": {func(r *rig) call {
			op := r.gw.Ops["reinstateMerchant"]
			op.Makers, op.Checkers = nil, nil
			r.gw.Ops["reinstateMerchant"] = op
			return call{method: "DELETE", path: "/v1/merchants/mer_1/suspensions/sus_1", op: "reinstateMerchant", body: `{}`,
				actor: r.sign(actor.ActorType, "u_fra", "FRA", "reinstateMerchant", nil)}
		}, 403, "OPERATION_NOT_PERMITTED"},
		"a verified action with no owner yet": {func(r *rig) call {
			return call{method: "POST", path: "/v1/payments/pay_1/inquiries", op: "sendStatusInquiry",
				actor: r.sign(actor.ActorType, "u_ops", "OPS", "sendStatusInquiry", nil)}
		}, 501, "OPERATION_NOT_AVAILABLE"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			r := newRig(t)
			w := r.do(tc.c(r))
			if w.Code != tc.status || problemCode(w) != tc.code {
				t.Fatalf("want %d %s, got %d %s", tc.status, tc.code, w.Code, w.Body)
			}
			if len(r.got) != 0 {
				t.Fatal("a refused call must not reach the owner")
			}
		})
	}
}

func TestASignedHeaderCannotBeReplayed(t *testing.T) {
	r := newRig(t)
	c := call{method: "POST", path: "/v1/payments/pay_1/merchant-notifications", op: "resendMerchantWebhook",
		actor: r.sign(actor.ActorType, "u_ops", "OPS", "resendMerchantWebhook", nil)}
	if w := r.do(c); w.Code != 201 {
		t.Fatalf("first: %d %s", w.Code, w.Body)
	}
	if w := r.do(c); w.Code != 403 || problemCode(w) != "ACTOR_REPLAYED" {
		t.Fatalf("second: %d %s", w.Code, w.Body)
	}
	if r.got[0].URL.Path != "/v1/payments/pay_1/merchant-notifications" {
		t.Fatalf("notifications keeps its path: %s", r.got[0].URL.Path)
	}
}

func TestASearchKeepsItsQuery(t *testing.T) {
	r := newRig(t)
	r.gw.Upstreams["searchPayments"] = Upstream{Service: "transaction-engine", Prefix: "/internal/gateway"}
	if w := r.do(call{method: "GET", path: "/v1/payments?q=pay_1&status=SENT,UNKNOWN", op: "searchPayments"}); w.Code != 201 {
		t.Fatalf("got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; u.Path != "/internal/gateway/v1/payments" || u.RawQuery != "q=pay_1&status=SENT,UNKNOWN" {
		t.Fatalf("forwarded %s", u)
	}
}

func TestReadsNeedOnlyTheDashboardClient(t *testing.T) {
	r := newRig(t)
	w := r.do(call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail", extra: map[string]string{"Authorization": "Bearer leaked"}})
	if w.Code != 201 || r.got[0].Header.Get("Authorization") != "" {
		t.Fatalf("got %d, auth %q", w.Code, r.got[0].Header.Get("Authorization"))
	}
}

// ADR-0037: the reconciliation reads go to the reconciliation service of the cell, query kept.
func TestReconciliationReadsReachTheReconciliationService(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ op, path, want string }{
		{"listReconciliationRuns", "/v1/reconciliation/runs?limit=20", "/internal/gateway/v1/reconciliation/runs"},
		{"listReconciliationBreaks", "/v1/reconciliation/breaks?run_id=rcr_1", "/internal/gateway/v1/reconciliation/breaks"},
	} {
		if ups[c.op].Service != "reconciliation" {
			t.Fatalf("%s is owned by %q", c.op, ups[c.op].Service)
		}
		r := newRig(t)
		r.gw.Upstreams[c.op] = ups[c.op]
		if w := r.do(call{method: "GET", path: c.path, op: c.op}); w.Code != 201 {
			t.Fatalf("%s: got %d %s", c.op, w.Code, w.Body)
		}
		if u := r.got[0].URL; u.Path != c.want || "/v1"+strings.TrimPrefix(u.Path, "/internal/gateway/v1")+"?"+u.RawQuery != c.path {
			t.Fatalf("%s: forwarded %s", c.op, u)
		}
	}
}

// ADR-0040: face checks are kept by the risk engine of the bank's cell; filters are kept.
func TestFaceChecksReachTheRiskEngine(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ op, path string }{
		{"listFaceChecks", "/v1/face-checks?result=failed,blocked&device_model=Pixel%209&match_max=0.5"},
		{"getFaceCheck", "/v1/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D"},
		{"getFaceCheckStats", "/v1/face-check-stats?from=2026-12-01T00:00:00Z"},
	} {
		if ups[c.op].Service != "risk-engine" || ups[c.op].Prefix != "/internal/gateway" {
			t.Fatalf("%s is owned by %+v", c.op, ups[c.op])
		}
		r := newRig(t)
		r.gw.Upstreams[c.op] = ups[c.op]
		if w := r.do(call{method: "GET", path: c.path, op: c.op}); w.Code != 201 {
			t.Fatalf("%s: got %d %s", c.op, w.Code, w.Body)
		}
		u := r.got[0].URL
		got := "/v1" + strings.TrimPrefix(u.Path, "/internal/gateway/v1")
		if u.RawQuery != "" {
			got += "?" + u.RawQuery
		}
		if !strings.HasPrefix(u.Path, "/internal/gateway/v1/") || got != c.path {
			t.Fatalf("%s: forwarded %s", c.op, u)
		}
	}
	if ups["labelFaceCheck"].Service != "risk-engine" {
		t.Fatal("labelFaceCheck goes to the risk engine too")
	}
}

// ADR-0041: alerts, the risk panel and statistics come from the risk engine; held payments and
// their decisions from the transaction engine, which owns the payment's state.
func TestFraudCentreReachesItsOwners(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ op, owner, path string }{
		{"listFraudAlerts", "risk-engine", "/v1/fraud/alerts?status=NEW,ESCALATED&priority=P1&assignee=none"},
		{"getPaymentRisk", "risk-engine", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0D/risk"},
		{"getPaymentMessages", "transaction-engine", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0D/messages"}, // TX-05, ADR-0075
		{"getPaymentEvidence", "transaction-engine", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0D/evidence"}, // TX-06, ADR-0076
		{"getIntegrationSettings", "transaction-engine", "/v1/integrations/iburaq/settings"},                 // IN-04, ADR-0077
		{"listIntegrationSettingsHistory", "transaction-engine", "/v1/integrations/iburaq/settings/history"},
		{"checkIntegrationConnection", "transaction-engine", "/v1/integrations/iburaq/connection"},
		{"getFraudStats", "risk-engine", "/v1/fraud/stats?from=2026-12-01T00:00:00Z"},
		{"listHeldPayments", "transaction-engine", "/v1/fraud/holds?limit=20"},
		{"listFraudCases", "risk-engine", "/v1/fraud/cases?status=OPEN,INVESTIGATING"},
		{"getFraudCase", "risk-engine", "/v1/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D"},
		{"getWatchlists", "risk-engine", "/v1/fraud/watchlists"},
		{"listFraudRules", "risk-engine", "/v1/fraud/rules?limit=50"},
	} {
		if ups[c.op].Service != c.owner || ups[c.op].Prefix != "/internal/gateway" {
			t.Fatalf("%s is owned by %+v", c.op, ups[c.op])
		}
		r := newRig(t)
		r.gw.Upstreams[c.op] = ups[c.op]
		if w := r.do(call{method: "GET", path: c.path, op: c.op}); w.Code != 201 {
			t.Fatalf("%s: got %d %s", c.op, w.Code, w.Body)
		}
		u := r.got[0].URL
		if got := "/v1" + strings.TrimPrefix(u.Path, "/internal/gateway/v1") + "?" + u.RawQuery; strings.TrimSuffix(got, "?") != c.path {
			t.Fatalf("%s: forwarded %s", c.op, u)
		}
	}
	for _, op := range []string{"updateFraudAlert", "createFraudCase", "updateFraudCase", "addFraudCaseEntry", "referFraudCase", "putWatchlists", "proposeRuleChange"} {
		if ups[op].Service != "risk-engine" {
			t.Fatalf("%s goes where its reads do", op)
		}
	}
	if ups["decideHold"].Service != "transaction-engine" {
		t.Fatal("decideHold goes to the engine, which owns the payment's state")
	}
}

// ADR-0044: the bank's merchants, their payments, suspension and reinstatement come from the
// merchant API of the bank's cell.
func TestMerchantsReachTheMerchantAPI(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ op, path string }{
		{"listMerchants", "/v1/merchants?status=SUSPENDED&q=cafe"},
		{"getMerchant", "/v1/merchants/mer_001"},
		{"listMerchantPayments", "/v1/merchants/mer_001/payments?status=CREDITED&limit=20"},
	} {
		if ups[c.op].Service != "merchant-api" || ups[c.op].Prefix != "/internal/gateway" {
			t.Fatalf("%s is owned by %+v", c.op, ups[c.op])
		}
		r := newRig(t)
		r.gw.Upstreams[c.op] = ups[c.op]
		if w := r.do(call{method: "GET", path: c.path, op: c.op}); w.Code != 201 {
			t.Fatalf("%s: got %d %s", c.op, w.Code, w.Body)
		}
		u := r.got[0].URL
		if got := "/v1" + strings.TrimPrefix(u.Path, "/internal/gateway/v1") + "?" + u.RawQuery; strings.TrimSuffix(got, "?") != c.path {
			t.Fatalf("%s: forwarded %s", c.op, u)
		}
	}
	for _, op := range []string{"suspendMerchant", "reinstateMerchant"} {
		if ups[op].Service != "merchant-api" {
			t.Fatalf("%s goes where the merchant's reads do", op)
		}
	}
	if a := ups["listMerchantActivity"]; a.Service != "reconciliation" || a.Prefix != "/internal/gateway" {
		t.Fatalf("the month's figures come from the lakehouse through the reconciliation service: %+v", a)
	}
	r := newRig(t)
	r.gw.Upstreams["listMerchantActivity"] = ups["listMerchantActivity"]
	if w := r.do(call{method: "GET", path: "/v1/merchant-activity?month=2026-12", op: "listMerchantActivity"}); w.Code != 201 {
		t.Fatalf("listMerchantActivity: got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; u.Path != "/internal/gateway/v1/merchant-activity" || u.RawQuery != "month=2026-12" {
		t.Fatalf("listMerchantActivity: forwarded %s", u)
	}
}

// ADR-0059 (IN-09): the bank's SDK rollout comes from the payment-request service, which signs
// the same settings for the phone; ADR-0060 (IN-04): rollout changes go there too.
func TestSdkSettingsReachThePaymentRequestService(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	if u := ups["getSdkSettings"]; u.Service != "payment-request" || u.Prefix != "/internal/gateway" {
		t.Fatalf("getSdkSettings is owned by %+v", u)
	}
	if u := ups["putSdkSettings"]; u.Service != "payment-request" || u.Prefix != "/internal/gateway" {
		t.Fatalf("putSdkSettings goes where its read does (ADR-0060): %+v", u)
	}
	r := newRig(t)
	r.gw.Upstreams["getSdkSettings"] = ups["getSdkSettings"]
	if w := r.do(call{method: "GET", path: "/v1/sdk/settings", op: "getSdkSettings"}); w.Code != 201 {
		t.Fatalf("getSdkSettings: got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; u.Path != "/internal/gateway/v1/sdk/settings" || u.RawQuery != "" {
		t.Fatalf("getSdkSettings: forwarded %s", u)
	}
	if r.got[0].Header.Get("X-FacePal-Tenant") == "" {
		t.Fatal("the owner learns the bank from X-FacePal-Tenant")
	}
}

// ADR-0061 (IN-05): the rollout's history is read where the rollout is kept, with its page.
func TestIN05TheRolloutHistoryReachesThePaymentRequestServiceWithItsPage(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	if u := ups["listSdkSettingsHistory"]; u.Service != "payment-request" || u.Prefix != "/internal/gateway" {
		t.Fatalf("listSdkSettingsHistory is owned by %+v", u)
	}
	r := newRig(t)
	r.gw.Upstreams["listSdkSettingsHistory"] = ups["listSdkSettingsHistory"]
	if w := r.do(call{method: "GET", path: "/v1/sdk/settings/history?limit=5&cursor=7", op: "listSdkSettingsHistory"}); w.Code != 201 {
		t.Fatalf("listSdkSettingsHistory: got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; u.Path != "/internal/gateway/v1/sdk/settings/history" || u.RawQuery != "limit=5&cursor=7" {
		t.Fatalf("listSdkSettingsHistory: forwarded %s", u)
	}
	if r.got[0].Header.Get("X-FacePal-Tenant") == "" {
		t.Fatal("the owner learns the bank from X-FacePal-Tenant")
	}
}

// ADR-0060 (IN-04): an engineer's rollout change, approved by a fraud manager, reaches the
// payment-request service with both identities verified and the bank named.
func TestARolloutChangeReachesThePaymentRequestServiceWithMakerAndChecker(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	body := `{"version":0,"min_version":"1.0.0","rollout_percent":1,"cohorts":["staff"],"kill_switch":false}`
	sum := sha256.Sum256([]byte(body))
	r := newRig(t)
	r.gw.Upstreams["putSdkSettings"] = ups["putSdkSettings"]
	w := r.do(call{
		method: "PUT", path: "/v1/sdk/settings", op: "putSdkSettings", body: body,
		actor:   r.sign(actor.ActorType, "u_eng", "ENG", "putSdkSettings", nil),
		checker: r.sign(actor.CheckerType, "u_frm", "FRM", "putSdkSettings", map[string]any{"action": "act_1", "req": base64.RawURLEncoding.EncodeToString(sum[:])}),
	})
	if w.Code != 201 {
		t.Fatalf("got %d %s", w.Code, w.Body)
	}
	got := r.got[0]
	if got.Method != "PUT" || got.URL.Path != "/internal/gateway/v1/sdk/settings" || r.bodies[0] != body {
		t.Fatalf("forwarded %s %s %q", got.Method, got.URL.Path, r.bodies[0])
	}
	h := got.Header
	if h.Get("X-FacePal-Actor-Sub") != "u_eng" || h.Get("X-FacePal-Checker-Sub") != "u_frm" || h.Get("X-FacePal-Tenant") != "sbka" {
		t.Fatalf("identities: %v", h)
	}
}

// BR-13, ADR-0070: one approved calendar goes to each service that counts with it.
func TestBR13TheBankCalendarReachesEachClockWithMakerAndChecker(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	body := `{"approved_at":"2026-12-22T09:00:00Z"}`
	sum := sha256.Sum256([]byte(body))
	for clock, service := range map[string]string{"exceptions": "transaction-engine", "fraud": "risk-engine"} {
		r := newRig(t)
		var seen string
		r.gw.Resolve = func(s string) string { seen = s; return r.upstream.URL }
		r.gw.Upstreams["putBankCalendar"] = ups["putBankCalendar"]
		c := call{
			method: "PUT", path: "/v1/calendars/" + clock, op: "putBankCalendar", body: body,
			actor: r.sign(actor.ActorType, "u_adm1", "ADM", "putBankCalendar", nil),
		}
		if w := r.do(c); w.Code != 403 {
			t.Fatalf("%s without a checker: %d", clock, w.Code)
		}
		c.actor = r.sign(actor.ActorType, "u_adm1", "ADM", "putBankCalendar", nil)
		c.checker = r.sign(actor.CheckerType, "u_adm2", "ADM", "putBankCalendar", map[string]any{"action": "act_1", "req": base64.RawURLEncoding.EncodeToString(sum[:])})
		if w := r.do(c); w.Code != 201 {
			t.Fatalf("%s: %d %s", clock, w.Code, w.Body)
		}
		if got := r.got[0]; seen != service || got.URL.Path != "/internal/gateway/v1/calendars/"+clock || got.Header.Get("X-FacePal-Checker-Sub") != "u_adm2" {
			t.Fatalf("%s went to %s %s", clock, seen, got.URL.Path)
		}
	}
}

// ADR-0039: RP-21 to RP-24 go to the reconciliation service; ADR-0050: the face reports to the
// risk engine; every other report to the transaction engine.
// Only exact paths move: a look-alike stays with the engine, which knows no such report.
func TestLakehouseReportsReachTheReconciliationService(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	up := ups["getReportData"]
	for path, want := range map[string]string{
		"/v1/reports/RP-21": "reconciliation", "/v1/reports/RP-22": "reconciliation",
		"/v1/reports/RP-23": "reconciliation", "/v1/reports/RP-24": "reconciliation",
		"/v1/reports/RP-09": "risk-engine", "/v1/reports/RP-10": "risk-engine",
		"/v1/reports/RP-11": "risk-engine", "/v1/reports/RP-13": "risk-engine",
		"/v1/reports/RP-14": "risk-engine", "/v1/reports/RP-16": "risk-engine",
		"/v1/reports/RP-17": "risk-engine", "/v1/reports/RP-20": "risk-engine",
		"/v1/reports/RP-15": "risk-engine", "/v1/reports/RP-18": "risk-engine",
		"/v1/reports/RP-28": "risk-engine", "/v1/reports/RP-27": "transaction-engine",
		"/v1/reports/RP-01": "transaction-engine", "/v1/reports/RP-30": "transaction-engine",
		"/v1/reports/RP-12": "fpid-vault", "/v1/reports/RP-09/": "transaction-engine",
		"/v1/reports/RP-08": "reconciliation", "/v1/reports/RP-19": "reconciliation",
		"/v1/reports/RP-29": "transaction-engine", "/v1/reports/RP-12/": "transaction-engine",
		"/v1/reports/RP-21/": "transaction-engine", "/v1/reports/rp-21": "transaction-engine",
	} {
		if got := up.For(path); got.Service != want || got.Prefix != "/internal/gateway" {
			t.Errorf("%s goes to %+v, want %s", path, got, want)
		}
	}
	r := newRig(t)
	var seen []string
	r.gw.Resolve = func(s string) string { seen = append(seen, s); return r.upstream.URL }
	r.gw.Upstreams["getReportData"] = up
	path := "/v1/reports/RP-23?from=2026-11-01&to=2026-11-30&merchant_id=mer_001"
	if w := r.do(call{method: "GET", path: path, op: "getReportData"}); w.Code != 201 {
		t.Fatalf("got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; seen[0] != "reconciliation" || u.Path != "/internal/gateway/v1/reports/RP-23" ||
		u.RawQuery != "from=2026-11-01&to=2026-11-30&merchant_id=mer_001" {
		t.Fatalf("forwarded to %s: %s", seen[0], u)
	}
}

// ADR-0042: updateFraudCase carries an optional checker. A move to INVESTIGATING has none and
// is forwarded without one; a checker that is sent is checked as always; the risk engine
// refuses a closing without one. proposeRuleChange's only action has a checker, so it is
// required there although the contract's header is optional.
func TestAnOptionalCheckerIsCheckedWhenSentAndRequiredWhereEveryActionHasOne(t *testing.T) {
	ops, _ := loadOperations()
	if !ops["updateFraudCase"].CheckerOptional || ops["proposeRuleChange"].CheckerOptional || !ops["proposeRuleChange"].Checker {
		t.Fatalf("updateFraudCase %+v proposeRuleChange %+v", ops["updateFraudCase"], ops["proposeRuleChange"])
	}
	const investigate = `{"status":"INVESTIGATING"}`
	const confirm = `{"status":"CONFIRMED_FRAUD","closure_reason":"FF-09"}`
	checker := func(r *rig, sub, role, op, body string) string {
		sum := sha256.Sum256([]byte(body))
		return r.sign(actor.CheckerType, sub, role, op, map[string]any{"action": "act_1", "req": base64.RawURLEncoding.EncodeToString(sum[:])})
	}
	path := "/v1/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D"

	r := newRig(t)
	r.gw.Upstreams["updateFraudCase"] = Upstream{Service: "risk-engine", Prefix: "/internal/gateway"}
	w := r.do(call{method: "PATCH", path: path, op: "updateFraudCase", body: investigate,
		actor: r.sign(actor.ActorType, "u_fra", "FRA", "updateFraudCase", nil)})
	if w.Code != 201 || r.got[0].Header.Get("X-FacePal-Checker-Sub") != "" {
		t.Fatalf("without a checker: %d %s", w.Code, w.Body)
	}
	w = r.do(call{method: "PATCH", path: path, op: "updateFraudCase", body: confirm,
		actor: r.sign(actor.ActorType, "u_fra", "FRA", "updateFraudCase", nil), checker: checker(r, "u_frm", "FRM", "updateFraudCase", confirm)})
	if w.Code != 201 || r.got[1].Header.Get("X-FacePal-Checker-Sub") != "u_frm" || r.got[1].Header.Get("X-FacePal-Checker-Base") != "FRM" {
		t.Fatalf("with a checker: %d %s", w.Code, w.Body)
	}
	for name, c := range map[string]string{
		"a checker for another body":           checker(r, "u_frm", "FRM", "updateFraudCase", investigate),
		"a checker whose role may not approve": checker(r, "u_ops", "OPS", "updateFraudCase", confirm),
		"a checker that is not signed":         "not-a-jws",
	} {
		if w := r.do(call{method: "PATCH", path: path, op: "updateFraudCase", body: confirm,
			actor: r.sign(actor.ActorType, "u_fra", "FRA", "updateFraudCase", nil), checker: c}); w.Code < 400 {
			t.Fatalf("%s: got %d", name, w.Code)
		}
	}

	r = newRig(t)
	r.gw.Upstreams["proposeRuleChange"] = Upstream{Service: "risk-engine", Prefix: "/internal/gateway"}
	const rule = `{"rule_id":"rules.velocity_points","proposed_value":"35"}`
	w = r.do(call{method: "POST", path: "/v1/fraud/rules/proposals", op: "proposeRuleChange", body: rule,
		actor: r.sign(actor.ActorType, "u_fra", "FRA", "proposeRuleChange", nil)})
	if w.Code != 403 || problemCode(w) != "CHECKER_REQUIRED" || len(r.got) != 0 {
		t.Fatalf("a rule change without the fraud manager: %d %s", w.Code, w.Body)
	}
	w = r.do(call{method: "POST", path: "/v1/fraud/rules/proposals", op: "proposeRuleChange", body: rule,
		actor: r.sign(actor.ActorType, "u_fra", "FRA", "proposeRuleChange", nil), checker: checker(r, "u_frm", "FRM", "proposeRuleChange", rule)})
	if w.Code != 201 {
		t.Fatalf("approved: %d %s", w.Code, w.Body)
	}
}

// ADR-0062 (IN-09): the phones per rollout version are counted where the face checks are kept.
func TestIN09ThePhonesPerRolloutVersionAreCountedByTheRiskEngine(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	if u := ups["getSdkDeviceSummary"]; u.Service != "risk-engine" || u.Prefix != "/internal/gateway" {
		t.Fatalf("getSdkDeviceSummary is owned by %+v", u)
	}
	r := newRig(t)
	r.gw.Upstreams["getSdkDeviceSummary"] = ups["getSdkDeviceSummary"]
	if w := r.do(call{method: "GET", path: "/v1/sdk/devices/summary", op: "getSdkDeviceSummary"}); w.Code != 201 {
		t.Fatalf("getSdkDeviceSummary: got %d %s", w.Code, w.Body)
	}
	if u := r.got[0].URL; u.Path != "/internal/gateway/v1/sdk/devices/summary" {
		t.Fatalf("getSdkDeviceSummary: forwarded %s", u)
	}
	if r.got[0].Header.Get("X-FacePal-Tenant") == "" {
		t.Fatal("the owner learns the bank from X-FacePal-Tenant")
	}
}

// EX-08 (ADR-0063): the transaction engine opens disputes; the call centre cannot, and the maker is named.
func TestEX08ADisputeIsOpenedByOneInquiringRoleAtTheEngine(t *testing.T) {
	ups, err := loadUpstreams()
	if err != nil {
		t.Fatal(err)
	}
	if u := ups["openDispute"]; u.Service != "transaction-engine" || u.Prefix != "/internal/gateway" {
		t.Fatalf("openDispute is owned by %+v", u)
	}
	r := newRig(t)
	r.gw.Upstreams["openDispute"] = ups["openDispute"]
	body := `{"kind":"unauthorised","channel":"call_centre","note":"customer called"}`
	csa := r.do(call{method: "POST", path: "/v1/payments/pay_1/disputes", op: "openDispute", body: body,
		actor: r.sign(actor.ActorType, "u_csa", "CSA", "openDispute", nil)})
	if csa.Code != 403 {
		t.Fatalf("CSA opened a dispute: %d %s", csa.Code, csa.Body)
	}
	w := r.do(call{method: "POST", path: "/v1/payments/pay_1/disputes", op: "openDispute", body: body,
		actor: r.sign(actor.ActorType, "u_fra", "FRA", "openDispute", nil)})
	if w.Code != 201 {
		t.Fatalf("openDispute: got %d %s", w.Code, w.Body)
	}
	if u := r.got[len(r.got)-1].URL; u.Path != "/internal/gateway/v1/payments/pay_1/disputes" {
		t.Fatalf("openDispute: forwarded %s", u)
	}
}
