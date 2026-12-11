package signin

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

const redirect = "https://sbkb.dashboard.test/auth/callback"

func setup(t *testing.T) (*Sim, *httptest.Server) {
	t.Helper()
	s, err := New("", []Client{
		{ID: "dashboard-bff", Secret: "bff-secret", RedirectURIs: []string{redirect}},
		{ID: "sbkb-dashboard", Secret: "gw-secret", Audience: "facepal-api"},
	})
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s.Routes())
	t.Cleanup(srv.Close)
	s.base = srv.URL
	post(t, srv.URL+"/admin/users", `{"username":"ops.one","sub":"u-ops-1","name":"Ops One","roles":["OPS"],"amr":["pwd","otp"]}`, 204)
	return s, srv
}

func post(t *testing.T, u, body string, want int) {
	t.Helper()
	resp, err := http.Post(u, "application/json", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != want {
		t.Fatalf("POST %s: %d, want %d", u, resp.StatusCode, want)
	}
}

var noRedirects = &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

func challenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return b64.EncodeToString(sum[:])
}

// authorize returns the query of the address the browser is sent back to.
func authorize(t *testing.T, base string, q url.Values) url.Values {
	t.Helper()
	resp, err := noRedirects.Get(base + "/realms/bank-sbkb/protocol/openid-connect/auth?" + q.Encode())
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("auth: %d", resp.StatusCode)
	}
	loc, _ := url.Parse(resp.Header.Get("Location"))
	if !strings.HasPrefix(loc.String(), redirect) {
		t.Fatalf("sent to %s", loc)
	}
	return loc.Query()
}

func codeFlow(user, verifier string) url.Values {
	return url.Values{"response_type": {"code"}, "client_id": {"dashboard-bff"}, "redirect_uri": {redirect}, "scope": {"openid"},
		"state": {"st-1"}, "nonce": {"n-1"}, "code_challenge": {challenge(verifier)}, "code_challenge_method": {"S256"},
		"login_hint": {user}}
}

func exchange(t *testing.T, base string, form url.Values) (int, map[string]any) {
	t.Helper()
	resp, err := http.PostForm(base+"/realms/bank-sbkb/protocol/openid-connect/token", form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

// verify checks an ES256 token against the simulator's JWKS and returns its claims.
func verify(t *testing.T, base, realm, token string) map[string]any {
	t.Helper()
	resp, err := http.Get(base + "/realms/" + realm + "/protocol/openid-connect/certs")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var jwks struct{ Keys []struct{ X, Y, Kid string } }
	_ = json.NewDecoder(resp.Body).Decode(&jwks)
	x, _ := b64.DecodeString(jwks.Keys[0].X)
	y, _ := b64.DecodeString(jwks.Keys[0].Y)
	pub := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(x), Y: new(big.Int).SetBytes(y)}
	parts := strings.Split(token, ".")
	sig, _ := b64.DecodeString(parts[2])
	sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if len(sig) != 64 || !ecdsa.Verify(pub, sum[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		t.Fatal("bad signature")
	}
	raw, _ := b64.DecodeString(parts[1])
	var c map[string]any
	_ = json.Unmarshal(raw, &c)
	return c
}

func TestCodeFlowWithPKCEGivesAnIDTokenWithRolesAndSecondFactor(t *testing.T) {
	_, srv := setup(t)
	back := authorize(t, srv.URL, codeFlow("ops.one", "verifier-0123456789-0123456789-0123456789"))
	if back.Get("state") != "st-1" || back.Get("code") == "" {
		t.Fatalf("back: %v", back)
	}
	form := url.Values{"grant_type": {"authorization_code"}, "code": {back.Get("code")}, "redirect_uri": {redirect},
		"client_id": {"dashboard-bff"}, "client_secret": {"bff-secret"}, "code_verifier": {"verifier-0123456789-0123456789-0123456789"}}
	status, out := exchange(t, srv.URL, form)
	if status != 200 {
		t.Fatalf("token: %d %v", status, out)
	}
	c := verify(t, srv.URL, "bank-sbkb", out["id_token"].(string))
	if c["iss"] != srv.URL+"/realms/bank-sbkb" || c["aud"] != "dashboard-bff" || c["sub"] != "u-ops-1" || c["nonce"] != "n-1" {
		t.Fatalf("claims: %v", c)
	}
	roles := c["realm_access"].(map[string]any)["roles"].([]any)
	if len(roles) != 1 || roles[0] != "OPS" || len(c["amr"].([]any)) != 2 {
		t.Fatalf("roles %v amr %v", roles, c["amr"])
	}
	// A code is good once.
	if status, _ := exchange(t, srv.URL, form); status != 400 {
		t.Fatalf("second use: %d", status)
	}
}

func TestTheCodeIsRefusedWithTheWrongVerifierSecretOrRedirect(t *testing.T) {
	_, srv := setup(t)
	good := url.Values{"grant_type": {"authorization_code"}, "redirect_uri": {redirect},
		"client_id": {"dashboard-bff"}, "client_secret": {"bff-secret"}, "code_verifier": {"v-right-0123456789-0123456789-0123456789"}}
	for name, change := range map[string]func(url.Values){
		"verifier": func(f url.Values) { f.Set("code_verifier", "v-wrong-0123456789-0123456789-0123456789") },
		"secret":   func(f url.Values) { f.Set("client_secret", "nope") },
		"redirect": func(f url.Values) { f.Set("redirect_uri", "https://evil.test/cb") },
	} {
		back := authorize(t, srv.URL, codeFlow("ops.one", "v-right-0123456789-0123456789-0123456789"))
		f := url.Values{}
		for k, v := range good {
			f[k] = v
		}
		f.Set("code", back.Get("code"))
		change(f)
		if status, out := exchange(t, srv.URL, f); status == 200 {
			t.Fatalf("%s: accepted %v", name, out)
		}
	}
}

func TestUnregisteredRedirectsAndUnknownUsersAreNotSignedIn(t *testing.T) {
	_, srv := setup(t)
	q := codeFlow("ops.one", "v-0123456789-0123456789-0123456789-01234")
	q.Set("redirect_uri", "https://evil.test/cb")
	resp, err := noRedirects.Get(srv.URL + "/realms/bank-sbkb/protocol/openid-connect/auth?" + q.Encode())
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 400 || resp.Header.Get("Location") != "" {
		t.Fatalf("unregistered redirect: %d %s", resp.StatusCode, resp.Header.Get("Location"))
	}
	back := authorize(t, srv.URL, codeFlow("nobody", "v-0123456789-0123456789-0123456789-01234"))
	if back.Get("error") != "access_denied" || back.Get("code") != "" {
		t.Fatalf("unknown user: %v", back)
	}
	q = codeFlow("ops.one", "x")
	q.Del("code_challenge")
	if back := authorize(t, srv.URL, q); back.Get("error") != "invalid_request" {
		t.Fatalf("no PKCE: %v", back)
	}
}

func TestClientCredentialsGiveTheGatewayClientAnAccessToken(t *testing.T) {
	s, srv := setup(t)
	s.Now = func() time.Time { return time.Unix(1_800_000_000, 0) }
	req, _ := http.NewRequest("POST", srv.URL+"/realms/facepal-clients/protocol/openid-connect/token",
		strings.NewReader("grant_type=client_credentials"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth("sbkb-dashboard", "gw-secret")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	c := verify(t, srv.URL, "facepal-clients", out["access_token"].(string))
	if c["azp"] != "sbkb-dashboard" || c["client_id"] != "sbkb-dashboard" || c["aud"] != "facepal-api" ||
		c["iss"] != srv.URL+"/realms/facepal-clients" || c["exp"].(float64) != 1_800_000_300 {
		t.Fatalf("claims: %v", c)
	}
	// The dashboard's sign-in client has no audience: no client-credentials token for it.
	status, _ := exchange(t, srv.URL, url.Values{"grant_type": {"client_credentials"}, "client_id": {"dashboard-bff"}, "client_secret": {"bff-secret"}})
	if status != 400 {
		t.Fatalf("code-flow client got a token: %d", status)
	}
}
