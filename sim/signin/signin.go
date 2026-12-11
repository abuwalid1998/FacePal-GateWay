// Package signin is the sign-in simulator (stage U): the parts of Keycloak a bank dashboard and
// the FacePal Gateway's OAuth clients use, for the end-to-end run. Synthetic users only.
//
//   - Code flow with PKCE (S256) for a bank realm's dashboard client: the ID token carries the
//     realm roles (realm_access.roles), the sign-in methods (amr) and, for write-off checkers,
//     dashboard_elevated, as platform/security/keycloak/realm-bank-<id>.json maps them.
//   - Client credentials for gateway clients: an access token with azp and client_id set to the
//     client and the audience the client is configured with (facepal-api), as the cell router
//     expects (realm facepal-clients).
//   - The JWKS. Tokens are ES256 with a P-256 key made when the simulator starts.
//
// Any realm name is served under /realms/{realm}; the issuer is BASE_URL/realms/{realm}. There is
// no sign-in page: the browser (the test) names the user with login_hint, and users are added
// through POST /admin/users. Nothing here is fit for production.
package signin

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

// Client is an OAuth client of a realm.
type Client struct {
	ID           string   `json:"id"`
	Secret       string   `json:"secret"`
	RedirectURIs []string `json:"redirect_uris"` // code flow; exact match
	Audience     string   `json:"audience"`      // client credentials; empty: no grant
}

// User is a synthetic bank user.
type User struct {
	Username string   `json:"username"`
	Sub      string   `json:"sub"`
	Name     string   `json:"name"`
	Roles    []string `json:"roles"`
	AMR      []string `json:"amr"` // e.g. ["pwd","otp"]; without a second factor the BFF refuses
	Elevated bool     `json:"elevated"`
}

type code struct {
	realm, client, redirect, challenge, nonce string
	user                                      User
	until                                     time.Time
}

// Sim is the sign-in simulator.
type Sim struct {
	base    string
	key     *ecdsa.PrivateKey
	kid     string
	clients map[string]Client
	Now     func() time.Time

	mu    sync.Mutex
	users map[string]User
	codes map[string]code
}

const (
	codeLifetime  = time.Minute
	tokenLifetime = 5 * time.Minute
)

var (
	realmName = regexp.MustCompile(`^[a-z0-9-]{1,40}$`)
	username  = regexp.MustCompile(`^[a-z0-9._-]{1,64}$`)
	b64       = base64.RawURLEncoding
)

// New makes a simulator whose issuers start with base (e.g. http://127.0.0.1:8105).
func New(base string, clients []Client) (*Sim, error) {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	s := &Sim{base: strings.TrimRight(base, "/"), key: k, kid: "signin-sim-1", clients: map[string]Client{},
		Now: time.Now, users: map[string]User{}, codes: map[string]code{}}
	for _, c := range clients {
		if c.ID == "" || c.Secret == "" {
			return nil, errors.New("every client needs an id and a secret")
		}
		s.clients[c.ID] = c
	}
	return s, nil
}

// Routes serves the realms and the admin endpoint.
func (s *Sim) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /realms/{realm}/.well-known/openid-configuration", s.realm(s.discovery))
	mux.HandleFunc("GET /realms/{realm}/protocol/openid-connect/certs", s.realm(s.certs))
	mux.HandleFunc("GET /realms/{realm}/protocol/openid-connect/auth", s.realm(s.authorize))
	mux.HandleFunc("POST /realms/{realm}/protocol/openid-connect/token", s.realm(s.token))
	mux.HandleFunc("GET /realms/{realm}/protocol/openid-connect/logout", s.realm(s.logout))
	mux.HandleFunc("POST /admin/users", s.addUser)
	return mux
}

func (s *Sim) realm(h func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		realm := r.PathValue("realm")
		if !realmName.MatchString(realm) {
			http.NotFound(w, r)
			return
		}
		h(w, r, realm)
	}
}

func (s *Sim) issuer(realm string) string { return s.base + "/realms/" + realm }

func (s *Sim) discovery(w http.ResponseWriter, _ *http.Request, realm string) {
	iss := s.issuer(realm)
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                iss,
		"authorization_endpoint":                iss + "/protocol/openid-connect/auth",
		"token_endpoint":                        iss + "/protocol/openid-connect/token",
		"jwks_uri":                              iss + "/protocol/openid-connect/certs",
		"end_session_endpoint":                  iss + "/protocol/openid-connect/logout",
		"response_types_supported":              []string{"code"},
		"grant_types_supported":                 []string{"authorization_code", "client_credentials"},
		"code_challenge_methods_supported":      []string{"S256"},
		"id_token_signing_alg_values_supported": []string{"ES256"},
	})
}

func (s *Sim) certs(w http.ResponseWriter, _ *http.Request, _ string) {
	pub := s.key.PublicKey
	writeJSON(w, http.StatusOK, map[string]any{"keys": []map[string]string{{
		"kty": "EC", "crv": "P-256", "use": "sig", "alg": "ES256", "kid": s.kid,
		"x": b64.EncodeToString(pub.X.FillBytes(make([]byte, 32))),
		"y": b64.EncodeToString(pub.Y.FillBytes(make([]byte, 32))),
	}}})
}

// authorize signs in the user named by login_hint at once and sends the browser back with a code.
func (s *Sim) authorize(w http.ResponseWriter, r *http.Request, realm string) {
	q := r.URL.Query()
	c, ok := s.clients[q.Get("client_id")]
	switch {
	case !ok:
		http.Error(w, "unknown client", http.StatusBadRequest)
		return
	case !slices.Contains(c.RedirectURIs, q.Get("redirect_uri")):
		// Never redirect to an address the client did not register.
		http.Error(w, "redirect_uri is not registered for this client", http.StatusBadRequest)
		return
	}
	back := func(params url.Values) {
		u, _ := url.Parse(q.Get("redirect_uri"))
		params.Set("state", q.Get("state"))
		u.RawQuery = params.Encode()
		http.Redirect(w, r, u.String(), http.StatusFound)
	}
	if q.Get("response_type") != "code" || !slices.Contains(strings.Fields(q.Get("scope")), "openid") {
		back(url.Values{"error": {"invalid_request"}})
		return
	}
	if q.Get("code_challenge_method") != "S256" || len(q.Get("code_challenge")) != 43 {
		back(url.Values{"error": {"invalid_request"}, "error_description": {"PKCE S256 is required"}})
		return
	}
	s.mu.Lock()
	u, known := s.users[q.Get("login_hint")]
	s.mu.Unlock()
	if !known {
		back(url.Values{"error": {"access_denied"}})
		return
	}
	id := random()
	s.mu.Lock()
	s.codes[id] = code{realm: realm, client: c.ID, redirect: q.Get("redirect_uri"), challenge: q.Get("code_challenge"),
		nonce: q.Get("nonce"), user: u, until: s.Now().Add(codeLifetime)}
	s.mu.Unlock()
	back(url.Values{"code": {id}})
}

func (s *Sim) token(w http.ResponseWriter, r *http.Request, realm string) {
	if err := r.ParseForm(); err != nil {
		oauthError(w, http.StatusBadRequest, "invalid_request")
		return
	}
	c, ok := s.authenticate(r)
	if !ok {
		oauthError(w, http.StatusUnauthorized, "invalid_client")
		return
	}
	now := s.Now()
	switch r.PostForm.Get("grant_type") {
	case "authorization_code":
		s.mu.Lock()
		cd, found := s.codes[r.PostForm.Get("code")]
		delete(s.codes, r.PostForm.Get("code")) // one use, whatever happens next
		s.mu.Unlock()
		sum := sha256.Sum256([]byte(r.PostForm.Get("code_verifier")))
		if !found || now.After(cd.until) || cd.realm != realm || cd.client != c.ID || cd.redirect != r.PostForm.Get("redirect_uri") ||
			subtle.ConstantTimeCompare([]byte(b64.EncodeToString(sum[:])), []byte(cd.challenge)) != 1 {
			oauthError(w, http.StatusBadRequest, "invalid_grant")
			return
		}
		claims := map[string]any{
			"iss": s.issuer(realm), "aud": c.ID, "azp": c.ID, "sub": cd.user.Sub, "typ": "ID",
			"iat": now.Unix(), "auth_time": now.Unix(), "exp": now.Add(tokenLifetime).Unix(), "jti": random(),
			"amr": cd.user.AMR, "realm_access": map[string]any{"roles": cd.user.Roles},
			"preferred_username": cd.user.Username, "name": cd.user.Name,
		}
		if cd.nonce != "" {
			claims["nonce"] = cd.nonce
		}
		if cd.user.Elevated {
			claims["dashboard_elevated"] = true
		}
		id, err := s.sign(claims)
		if err != nil {
			oauthError(w, http.StatusInternalServerError, "server_error")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"id_token": id, "token_type": "Bearer", "expires_in": int(tokenLifetime.Seconds()),
			"access_token": random()})
	case "client_credentials":
		if c.Audience == "" {
			oauthError(w, http.StatusBadRequest, "unauthorized_client")
			return
		}
		at, err := s.sign(map[string]any{
			"iss": s.issuer(realm), "aud": c.Audience, "azp": c.ID, "client_id": c.ID, "sub": "service-account-" + c.ID,
			"typ": "Bearer", "iat": now.Unix(), "exp": now.Add(tokenLifetime).Unix(), "jti": random(),
		})
		if err != nil {
			oauthError(w, http.StatusInternalServerError, "server_error")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"access_token": at, "token_type": "Bearer", "expires_in": int(tokenLifetime.Seconds())})
	default:
		oauthError(w, http.StatusBadRequest, "unsupported_grant_type")
	}
}

// authenticate takes the client from HTTP Basic or the form (client_secret_post).
func (s *Sim) authenticate(r *http.Request) (Client, bool) {
	id, secret, basic := r.BasicAuth()
	if !basic {
		id, secret = r.PostForm.Get("client_id"), r.PostForm.Get("client_secret")
	}
	c, ok := s.clients[id]
	if !ok || subtle.ConstantTimeCompare([]byte(c.Secret), []byte(secret)) != 1 {
		return Client{}, false
	}
	return c, true
}

// logout returns to post_logout_redirect_uri only when it is one of the client's addresses' origin.
func (s *Sim) logout(w http.ResponseWriter, r *http.Request, _ string) {
	to := r.URL.Query().Get("post_logout_redirect_uri")
	for _, c := range s.clients {
		for _, ru := range c.RedirectURIs {
			if to != "" && origin(to) == origin(ru) {
				http.Redirect(w, r, to, http.StatusFound)
				return
			}
		}
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Sim) addUser(w http.ResponseWriter, r *http.Request) {
	var u User
	if err := httpkit.Decode(r, &u); err != nil || !username.MatchString(u.Username) || u.Sub == "" {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_USER", "username (a-z, 0-9, . _ -) and sub are required")
		return
	}
	s.mu.Lock()
	s.users[u.Username] = u
	s.mu.Unlock()
	w.WriteHeader(http.StatusNoContent)
}

func (s *Sim) sign(claims map[string]any) (string, error) {
	h, _ := json.Marshal(map[string]string{"alg": "ES256", "typ": "JWT", "kid": s.kid})
	p, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	input := b64.EncodeToString(h) + "." + b64.EncodeToString(p)
	sum := sha256.Sum256([]byte(input))
	r, sg, err := ecdsa.Sign(rand.Reader, s.key, sum[:])
	if err != nil {
		return "", err
	}
	return input + "." + b64.EncodeToString(append(r.FillBytes(make([]byte, 32)), sg.FillBytes(make([]byte, 32))...)), nil
}

func origin(raw string) string {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return ""
	}
	return u.Scheme + "://" + u.Host
}

func random() string {
	b := make([]byte, 24)
	_, _ = rand.Read(b)
	return b64.EncodeToString(b)
}

func oauthError(w http.ResponseWriter, status int, code string) {
	writeJSON(w, status, map[string]string{"error": code})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
