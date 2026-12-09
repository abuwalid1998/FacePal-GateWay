package main

import (
	"bufio"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
)

func TestPublicAddresses(t *testing.T) {
	for addr, want := range map[string]bool{
		"203.0.113.10": true, "8.8.8.8": true, "2001:4860:4860::8888": true,
		"127.0.0.1": false, "10.0.0.1": false, "172.16.5.4": false, "192.168.1.1": false, "169.254.169.254": false,
		"100.64.0.1": false, "0.0.0.0": false, "::1": false, "fe80::1": false, "fd00::1": false, "::ffff:10.0.0.1": false,
		"64:ff9b::a00:1": false, "224.0.0.1": false,
	} {
		if got := publicAddress(netip.MustParseAddr(addr)); got != want {
			t.Errorf("%s: %v", addr, got)
		}
	}
}

// The dialer checks the address it connects to, so DNS that changes after checkURL cannot reach
// the cluster.
func TestTheSenderRefusesToConnectToALocalAddress(t *testing.T) {
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { hits.Add(1) }))
	defer srv.Close()
	if _, err := NewHTTPWebhooks(2*time.Second, false).Send(ctxb(), srv.URL, []byte(`{}`), "t=1,v1=00"); !errors.Is(err, errBlockedAddress) {
		t.Fatalf("got %v", err)
	}
	if status, err := NewHTTPWebhooks(2*time.Second, true).Send(ctxb(), srv.URL, []byte(`{}`), "t=1,v1=00"); err != nil || status != 200 {
		t.Fatalf("allow-local: %d %v", status, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("%d hits", hits.Load())
	}
	redirect := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, srv.URL, http.StatusTemporaryRedirect)
	}))
	defer redirect.Close()
	if status, _ := NewHTTPWebhooks(2*time.Second, true).Send(ctxb(), redirect.URL, []byte(`{}`), "x"); status != 307 || hits.Load() != 1 {
		t.Fatalf("redirect followed: %d", status)
	}
}

func writePEM(t *testing.T, key any) string {
	t.Helper()
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
}

func jwsParts(t *testing.T, jws string) (map[string]any, []byte, []byte) {
	t.Helper()
	p := strings.Split(jws, ".")
	if len(p) != 3 {
		t.Fatalf("not a JWS")
	}
	var claims map[string]any
	cb, _ := base64.RawURLEncoding.DecodeString(p[1])
	_ = json.Unmarshal(cb, &claims)
	sig, _ := base64.RawURLEncoding.DecodeString(p[2])
	d := sha256.Sum256([]byte(p[0] + "." + p[1]))
	return claims, d[:], sig
}

func TestFCM(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048) // generated per test run, never committed
	var tokens, sends atomic.Int32
	var lastBody map[string]any
	mux := http.NewServeMux()
	var srv *httptest.Server
	mux.HandleFunc("POST /token", func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		claims, d, sig := jwsParts(t, r.PostForm.Get("assertion"))
		if rsa.VerifyPKCS1v15(&key.PublicKey, crypto.SHA256, d, sig) != nil || claims["iss"] != "push@sandbox.iam" ||
			claims["aud"] != srv.URL+"/token" || r.PostForm.Get("grant_type") != "urn:ietf:params:oauth:grant-type:jwt-bearer" {
			w.WriteHeader(400)
			return
		}
		n := tokens.Add(1)
		_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "at-" + string(rune('0'+n)), "expires_in": 3600})
	})
	mux.HandleFunc("POST /v1/projects/facepal-sandbox/messages:send", func(w http.ResponseWriter, r *http.Request) {
		sends.Add(1)
		var b map[string]any
		_ = json.NewDecoder(r.Body).Decode(&b)
		lastBody = b
		msg := b["message"].(map[string]any)
		switch {
		case r.Header.Get("Authorization") == "Bearer at-1" && msg["token"] == "revoked-access":
			w.WriteHeader(401) // forces one token refresh
		case msg["token"] == "dead-token":
			w.WriteHeader(404)
			_, _ = w.Write([]byte(`{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}`))
		case msg["token"] == "busy":
			w.WriteHeader(503)
		default:
			_, _ = w.Write([]byte(`{"name":"projects/facepal-sandbox/messages/1"}`))
		}
	})
	srv = httptest.NewServer(mux)
	defer srv.Close()
	sa, _ := json.Marshal(map[string]string{"type": "service_account", "project_id": "facepal-sandbox", "private_key_id": "k1",
		"private_key": writePEM(t, key), "client_email": "push@sandbox.iam", "token_uri": srv.URL + "/token"})
	path := filepath.Join(t.TempDir(), "sa.json")
	_ = os.WriteFile(path, sa, 0o600)
	fcm, err := LoadFCM(path, srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	m := PushMessage{RequestID: rq1, Display: "Corner Grocery"}
	exp := time.Now().Add(15 * time.Second)
	if o, _, err := fcm.Push(ctxb(), "good-token", m, exp); o != PushDelivered || err != nil {
		t.Fatalf("%v %v", o, err)
	}
	msg := lastBody["message"].(map[string]any)
	if msg["data"].(map[string]any)["request_id"] != rq1 || msg["notification"].(map[string]any)["body"] != "Corner Grocery" {
		t.Fatalf("message %v", msg)
	}
	if o, _, _ := fcm.Push(ctxb(), "good-token", m, exp); o != PushDelivered || tokens.Load() != 1 {
		t.Fatalf("access token not cached: %d fetched", tokens.Load())
	}
	if o, _, _ := fcm.Push(ctxb(), "revoked-access", m, exp); o != PushDelivered || tokens.Load() != 2 {
		t.Fatalf("401 did not refresh: %v, %d", o, tokens.Load())
	}
	if o, _, _ := fcm.Push(ctxb(), "dead-token", m, exp); o != PushUnregistered {
		t.Fatalf("dead token: %v", o)
	}
	if o, _, _ := fcm.Push(ctxb(), "busy", m, exp); o != PushRetry {
		t.Fatalf("503: %v", o)
	}
}

func TestAPNsOverHTTP2(t *testing.T) {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	var expired atomic.Bool
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth := strings.TrimPrefix(r.Header.Get("authorization"), "bearer ")
		claims, d, sig := jwsParts(t, auth)
		valid := len(sig) == 64 && ecdsa.Verify(&key.PublicKey, d, new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:]))
		switch {
		case r.ProtoMajor != 2:
			w.WriteHeader(505)
		case !valid || claims["iss"] != "TEAM123456" || r.Header.Get("apns-topic") != "ps.sandbox.bank" || r.Header.Get("apns-push-type") != "alert":
			w.WriteHeader(403)
			_, _ = w.Write([]byte(`{"reason":"InvalidProviderToken"}`))
		case expired.CompareAndSwap(true, false):
			w.WriteHeader(403)
			_, _ = w.Write([]byte(`{"reason":"ExpiredProviderToken"}`))
		case strings.HasSuffix(r.URL.Path, "/dead"):
			w.WriteHeader(410)
			_, _ = w.Write([]byte(`{"reason":"Unregistered"}`))
		default:
			var b map[string]any
			_ = json.NewDecoder(r.Body).Decode(&b)
			if b["request_id"] != rq1 || len(b) != 2 {
				w.WriteHeader(400)
				return
			}
			w.WriteHeader(200)
		}
	}))
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "key.p8"), []byte(writePEM(t, key)), 0o600)
	ca := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: srv.Certificate().Raw})
	_ = os.WriteFile(filepath.Join(dir, "ca.pem"), ca, 0o600)
	apns, err := LoadAPNs(filepath.Join(dir, "key.p8"), "KEY1234567", "TEAM123456", "ps.sandbox.bank", srv.URL, filepath.Join(dir, "ca.pem"))
	if err != nil {
		t.Fatal(err)
	}
	m := PushMessage{RequestID: rq1, Display: "Corner Grocery"}
	exp := time.Now().Add(15 * time.Second)
	if o, st, err := apns.Push(ctxb(), "abcdef0123456789", m, exp); o != PushDelivered {
		t.Fatalf("%v %d %v", o, st, err)
	}
	expired.Store(true)
	if o, _, err := apns.Push(ctxb(), "abcdef0123456789", m, exp); o != PushDelivered {
		t.Fatalf("expired provider token not renewed: %v %v", o, err)
	}
	if o, _, _ := apns.Push(ctxb(), "dead", m, exp); o != PushUnregistered {
		t.Fatalf("410: %v", o)
	}
}

func TestTheStreamShowsABankOnlyItsEventsAndReplays(t *testing.T) {
	hub := NewHub(3)
	srv := httptest.NewServer((&Stream{Hub: hub, StreamFor: 300 * time.Millisecond, Heartbeat: 50 * time.Millisecond}))
	defer srv.Close()
	ev := func(id, tenant string) Event {
		return Event{ID: id, Tenant: tenant, Type: "payment.credited", Data: []byte("{\n\"id\": \"" + id + "\"}")}
	}
	read := func(last string) (ids []string, reset bool) {
		req, _ := http.NewRequest("GET", srv.URL, nil)
		req.Header.Set("X-FacePal-Tenant", "sbka")
		if last != "" {
			req.Header.Set("Last-Event-ID", last)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = resp.Body.Close() }()
		if resp.Header.Get("Content-Type") != "text/event-stream" {
			t.Fatalf("content type %q", resp.Header.Get("Content-Type"))
		}
		go func() {
			time.Sleep(50 * time.Millisecond)
			hub.Publish(ev("evt_live", "sbka"))
			hub.Publish(ev("evt_other_bank", "sbkb"))
		}()
		sc := bufio.NewScanner(resp.Body)
		for sc.Scan() {
			line := sc.Text()
			if id, ok := strings.CutPrefix(line, "id: "); ok {
				ids = append(ids, id)
			}
			if line == "event: reset" {
				reset = true
			}
			if strings.HasPrefix(line, "data: ") && strings.Contains(line, "\n") {
				t.Fatal("multi-line data")
			}
		}
		return ids, reset
	}
	hub.Publish(ev("evt_1", "sbka"))
	hub.Publish(ev("evt_2", "sbka"))
	ids, reset := read("evt_1")
	if strings.Join(ids, ",") != "evt_2,evt_live" || reset {
		t.Fatalf("after evt_1: %v reset=%v", ids, reset)
	}
	hub.Publish(ev("evt_3", "sbka"))
	hub.Publish(ev("evt_4", "sbka"))
	if _, reset := read("evt_1"); !reset {
		t.Fatal("evt_1 left the buffer but no reset was sent")
	}
	if rec := httptest.NewRecorder(); true {
		(&Stream{Hub: hub, StreamFor: time.Millisecond, Heartbeat: time.Millisecond}).ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
		if rec.Code != 400 {
			t.Fatalf("no tenant: %d", rec.Code)
		}
	}
}

func TestASlowDashboardIsDisconnectedNotWaitedFor(t *testing.T) {
	hub := NewHub(1000)
	_, _, sub, cancel := hub.Subscribe("sbka", "")
	defer cancel()
	for i := 0; i < 300; i++ {
		hub.Publish(Event{ID: "e", Tenant: "sbka", Type: "x", Data: []byte(`{}`)})
	}
	n := 0
	for range sub.ch {
		n++
	}
	if n != 256 {
		t.Fatalf("received %d before the disconnect", n)
	}
}

func TestOutboxRecordsBecomeStreamEvents(t *testing.T) {
	payload := `{"id":"evt_9","type":"PAYMENT_DECLINED","tenant_id":"sbkb","payment_id":"` + pay1 + `"}`
	wrapped, _ := json.Marshal(payload)
	for name, r := range map[string]*kgo.Record{
		"raw value":     {Value: []byte(payload)},
		"json-wrapped":  {Value: wrapped},
		"headers first": {Value: []byte(payload), Headers: []kgo.RecordHeader{{Key: "type", Value: []byte("PAYMENT_DECLINED")}, {Key: "tenant_id", Value: []byte(`"sbkb"`)}}},
	} {
		e, ok := recordEvent(r)
		if !ok || e.ID != "evt_9" || e.Tenant != "sbkb" || e.Type != "payment.declined" || !json.Valid(e.Data) {
			t.Errorf("%s: %+v %v", name, e, ok)
		}
	}
	for _, v := range []string{`not json`, `{"id":"x","type":"T"}`, `{"id":"x","type":"T","tenant_id":"Bad Tenant"}`} {
		if _, ok := recordEvent(&kgo.Record{Value: []byte(v)}); ok {
			t.Errorf("%s accepted", v)
		}
	}
}

func TestDatabaseURLTakesVaultCredentials(t *testing.T) {
	f := filepath.Join(t.TempDir(), "db")
	_ = os.WriteFile(f, []byte("db.username=v-notifications-x\ndb.password=p@ss word\n"), 0o600)
	t.Setenv("DB_CREDENTIALS_FILE", f)
	t.Setenv("DATABASE_URL", "postgres://yb:5433/notifications?sslmode=require")
	u, _ := url.Parse(databaseURL())
	if p, _ := u.User.Password(); u.User.Username() != "v-notifications-x" || p != "p@ss word" || u.Query().Get("sslmode") != "require" {
		t.Fatalf("%v", u.Redacted())
	}
	_ = io.Discard
}
