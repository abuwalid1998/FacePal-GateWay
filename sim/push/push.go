// Package push simulates the two push providers for the sandbox (stage N): Firebase Cloud
// Messaging (OAuth token endpoint and HTTP v1 send) and Apple Push Notification service (HTTP/2,
// token-based auth). It checks credentials the way the providers do, refuses messages that
// carry more than a request ID and a display line, and keeps what each device token received so
// a test phone can wait for its push (GET /admin/inbox/{token}).
package push

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"math/big"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Received is one push a device got.
type Received struct {
	Platform   string    `json:"platform"`
	RequestID  string    `json:"request_id"`
	Display    string    `json:"display"`
	ReceivedAt time.Time `json:"received_at"`
}

// Sim holds both providers' state.
type Sim struct {
	FCMKey     *rsa.PublicKey   // the service account's public key
	APNsKey    *ecdsa.PublicKey // the provider signing key's public key
	FCMProject string
	APNsTopic  string
	Now        func() time.Time

	mu       sync.Mutex
	access   map[string]time.Time // FCM access tokens and their expiry
	inbox    map[string][]Received
	dead     map[string]bool
	changed  chan struct{}
	failNext map[string]int // token -> number of 503s to answer first
}

func New(fcmKey *rsa.PublicKey, apnsKey *ecdsa.PublicKey, project, topic string) *Sim {
	return &Sim{FCMKey: fcmKey, APNsKey: apnsKey, FCMProject: project, APNsTopic: topic, Now: time.Now,
		access: map[string]time.Time{}, inbox: map[string][]Received{}, dead: map[string]bool{},
		changed: make(chan struct{}), failNext: map[string]int{}}
}

// Routes serves FCM and the admin API (plain HTTP; the sandbox reaches it inside the cluster).
func (s *Sim) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /token", s.fcmToken)
	mux.HandleFunc("POST /v1/projects/{project}/messages:send", s.fcmSend)
	mux.HandleFunc("GET /admin/inbox/{token}", s.adminInbox)
	mux.HandleFunc("POST /admin/tokens/{token}/unregistered", func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		s.dead[r.PathValue("token")] = true
		s.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("POST /admin/tokens/{token}/failures", func(w http.ResponseWriter, r *http.Request) {
		n, err := strconv.Atoi(r.URL.Query().Get("count"))
		if err != nil || n < 0 || n > 100 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		s.mu.Lock()
		s.failNext[r.PathValue("token")] = n
		s.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	})
	return mux
}

// APNsRoutes is served over TLS with HTTP/2, as Apple's API is.
func (s *Sim) APNsRoutes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /3/device/{token}", s.apnsSend)
	return mux
}

func fcmError(w http.ResponseWriter, status int, code, detail string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	body := map[string]any{"status": code, "message": detail}
	if code == "UNREGISTERED" {
		body = map[string]any{"status": "NOT_FOUND", "message": detail, "details": []map[string]string{{"errorCode": "UNREGISTERED"}}}
	}
	_ = json.NewEncoder(w).Encode(map[string]any{"error": body})
}

func (s *Sim) fcmToken(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseForm(); err != nil || r.PostForm.Get("grant_type") != "urn:ietf:params:oauth:grant-type:jwt-bearer" {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	claims, err := verify(r.PostForm.Get("assertion"), "RS256", s.FCMKey, nil)
	now := s.Now()
	if err != nil || claims["scope"] != "https://www.googleapis.com/auth/firebase.messaging" ||
		!strings.HasSuffix(str(claims["aud"]), "/token") || num(claims["exp"]) < now.Unix() || str(claims["iss"]) == "" {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"error":"invalid_grant"}`))
		return
	}
	tok := randomHex(16)
	s.mu.Lock()
	s.access[tok] = now.Add(time.Hour)
	s.mu.Unlock()
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"access_token": tok, "expires_in": 3600, "token_type": "Bearer"})
}

func (s *Sim) fcmSend(w http.ResponseWriter, r *http.Request) {
	tok, _ := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	s.mu.Lock()
	exp, ok := s.access[tok]
	s.mu.Unlock()
	if !ok || s.Now().After(exp) {
		fcmError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "access token")
		return
	}
	if r.PathValue("project") != s.FCMProject {
		fcmError(w, http.StatusForbidden, "PERMISSION_DENIED", "project")
		return
	}
	var body struct {
		Message struct {
			Token        string            `json:"token"`
			Notification map[string]string `json:"notification"`
			Data         map[string]string `json:"data"`
			Android      map[string]any    `json:"android"`
		} `json:"message"`
	}
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if dec.Decode(&body) != nil || body.Message.Token == "" {
		fcmError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "message")
		return
	}
	m := body.Message
	if len(m.Data) != 1 || m.Data["request_id"] == "" || len(m.Notification) != 1 || m.Notification["body"] == "" {
		fcmError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "FacePal pushes carry request_id and a display line only")
		return
	}
	switch s.take(m.Token) {
	case "dead":
		fcmError(w, http.StatusNotFound, "UNREGISTERED", "token")
	case "fail":
		fcmError(w, http.StatusServiceUnavailable, "UNAVAILABLE", "try again")
	default:
		s.deliver(m.Token, Received{Platform: "fcm", RequestID: m.Data["request_id"], Display: m.Notification["body"]})
		_ = json.NewEncoder(w).Encode(map[string]string{"name": "projects/" + s.FCMProject + "/messages/" + randomHex(8)})
	}
}

func apnsError(w http.ResponseWriter, status int, reason string) {
	w.Header().Set("apns-id", randomHex(16))
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"reason": reason})
}

func (s *Sim) apnsSend(w http.ResponseWriter, r *http.Request) {
	if r.ProtoMajor != 2 {
		w.WriteHeader(http.StatusHTTPVersionNotSupported)
		return
	}
	tok, _ := strings.CutPrefix(r.Header.Get("authorization"), "bearer ")
	claims, err := verify(tok, "ES256", nil, s.APNsKey)
	switch {
	case err != nil || str(claims["iss"]) == "":
		apnsError(w, http.StatusForbidden, "InvalidProviderToken")
		return
	case s.Now().Unix()-num(claims["iat"]) > 3600:
		apnsError(w, http.StatusForbidden, "ExpiredProviderToken")
		return
	case r.Header.Get("apns-topic") != s.APNsTopic:
		apnsError(w, http.StatusBadRequest, "TopicDisallowed")
		return
	case r.Header.Get("apns-push-type") != "alert":
		apnsError(w, http.StatusBadRequest, "InvalidPushType")
		return
	}
	var body struct {
		APS struct {
			Alert struct {
				Body string `json:"body"`
			} `json:"alert"`
			Sound string `json:"sound"`
		} `json:"aps"`
		RequestID string `json:"request_id"`
	}
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if dec.Decode(&body) != nil || body.RequestID == "" || body.APS.Alert.Body == "" {
		apnsError(w, http.StatusBadRequest, "BadPayload") // only aps and request_id are allowed
		return
	}
	token := r.PathValue("token")
	switch s.take(token) {
	case "dead":
		apnsError(w, http.StatusGone, "Unregistered")
	case "fail":
		apnsError(w, http.StatusServiceUnavailable, "ServiceUnavailable")
	default:
		s.deliver(token, Received{Platform: "apns", RequestID: body.RequestID, Display: body.APS.Alert.Body})
		w.Header().Set("apns-id", randomHex(16))
		w.WriteHeader(http.StatusOK)
	}
}

func (s *Sim) take(token string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dead[token] {
		return "dead"
	}
	if s.failNext[token] > 0 {
		s.failNext[token]--
		return "fail"
	}
	return ""
}

func (s *Sim) deliver(token string, m Received) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m.ReceivedAt = s.Now()
	s.inbox[token] = append(s.inbox[token], m)
	close(s.changed)
	s.changed = make(chan struct{})
}

// adminInbox returns what a token received; with ?wait=<s> (at most 30) it waits until there
// is something, like a phone waiting for its push.
func (s *Sim) adminInbox(w http.ResponseWriter, r *http.Request) {
	token := r.PathValue("token")
	wait, _ := strconv.Atoi(r.URL.Query().Get("wait"))
	deadline := time.After(time.Duration(min(max(wait, 0), 30)) * time.Second)
	for {
		s.mu.Lock()
		got := append([]Received{}, s.inbox[token]...)
		changed := s.changed
		s.mu.Unlock()
		if len(got) > 0 || wait <= 0 {
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(got)
			return
		}
		select {
		case <-changed:
		case <-deadline:
			wait = 0
		case <-r.Context().Done():
			return
		}
	}
}

func verify(jws, alg string, rk *rsa.PublicKey, ek *ecdsa.PublicKey) (map[string]any, error) {
	p := strings.Split(jws, ".")
	if len(p) != 3 {
		return nil, errors.New("not a JWS")
	}
	var h, c map[string]any
	hb, err1 := base64.RawURLEncoding.DecodeString(p[0])
	cb, err2 := base64.RawURLEncoding.DecodeString(p[1])
	sig, err3 := base64.RawURLEncoding.DecodeString(p[2])
	if err1 != nil || err2 != nil || err3 != nil || json.Unmarshal(hb, &h) != nil || json.Unmarshal(cb, &c) != nil || h["alg"] != alg {
		return nil, errors.New("malformed")
	}
	d := sha256.Sum256([]byte(p[0] + "." + p[1]))
	switch {
	case alg == "RS256" && rk != nil:
		if rsa.VerifyPKCS1v15(rk, crypto.SHA256, d[:], sig) != nil {
			return nil, errors.New("signature")
		}
	case alg == "ES256" && ek != nil:
		if len(sig) != 64 || !ecdsa.Verify(ek, d[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
			return nil, errors.New("signature")
		}
	default:
		return nil, errors.New("no key")
	}
	return c, nil
}

// ParsePublicKey reads a PEM "PUBLIC KEY" (PKIX).
func ParsePublicKey(pemBytes []byte) (any, error) {
	b, _ := pem.Decode(pemBytes)
	if b == nil || b.Type != "PUBLIC KEY" {
		return nil, errors.New("not a PEM public key")
	}
	return x509.ParsePKIXPublicKey(b.Bytes)
}

func str(v any) string { s, _ := v.(string); return s }

func num(v any) int64 { f, _ := v.(float64); return int64(f) }

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
