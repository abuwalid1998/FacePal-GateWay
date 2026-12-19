//go:build e2e

package e2e

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/miekg/pkcs11"
)

// Stage O end to end: the payment and enrolment paths above already run through the bank
// connectors (CONNECTOR_URLS, E2E_PAYER_CONNECTOR_LOCAL). These tests check what only a
// connector run shows.

func connectorEnv(t *testing.T) {
	t.Helper()
	if os.Getenv("E2E_PAYER_CONNECTOR") == "" {
		t.Skip("no connectors in this run")
	}
}

// signInstruction signs claims with FacePal's instruction key in the HSM, as the engine does.
func signInstruction(t *testing.T, claims map[string]any) string {
	t.Helper()
	p := pkcs11.New(os.Getenv("E2E_HSM_LIB"))
	if p == nil {
		t.Fatal("cannot load the PKCS#11 module")
	}
	if err := p.Initialize(); err != nil {
		t.Fatal(err)
	}
	defer func() { p.Finalize(); p.Destroy() }()
	slot, _ := strconv.ParseUint(os.Getenv("E2E_HSM_SLOT"), 10, 32)
	s, err := p.OpenSession(uint(slot), pkcs11.CKF_SERIAL_SESSION)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = p.CloseSession(s) }()
	pin, _ := os.ReadFile(os.Getenv("E2E_HSM_PIN_FILE"))
	if err := p.Login(s, pkcs11.CKU_USER, strings.TrimSpace(string(pin))); err != nil {
		t.Fatal(err)
	}
	// Java's PKCS#11 key store labels the certificate with the alias and links the private key
	// to it by CKA_ID.
	find := func(attrs ...*pkcs11.Attribute) []pkcs11.ObjectHandle {
		if err := p.FindObjectsInit(s, attrs); err != nil {
			t.Fatal(err)
		}
		objs, _, err := p.FindObjects(s, 2)
		_ = p.FindObjectsFinal(s)
		if err != nil {
			t.Fatal(err)
		}
		return objs
	}
	certs := find(pkcs11.NewAttribute(pkcs11.CKA_CLASS, pkcs11.CKO_CERTIFICATE), pkcs11.NewAttribute(pkcs11.CKA_LABEL, "instruction-key-1"))
	if len(certs) != 1 {
		t.Fatalf("instruction key not in the HSM (%d certificates)", len(certs))
	}
	id, err := p.GetAttributeValue(s, certs[0], []*pkcs11.Attribute{pkcs11.NewAttribute(pkcs11.CKA_ID, nil)})
	if err != nil {
		t.Fatal(err)
	}
	objs := find(pkcs11.NewAttribute(pkcs11.CKA_CLASS, pkcs11.CKO_PRIVATE_KEY), pkcs11.NewAttribute(pkcs11.CKA_ID, id[0].Value))
	if len(objs) != 1 {
		t.Fatalf("instruction key's private half: %d objects", len(objs))
	}
	payload, _ := json.Marshal(claims)
	in := b64.EncodeToString([]byte(`{"alg":"ES256","kid":"instruction-key-1","typ":"facepal-instruction+jwt"}`)) + "." + b64.EncodeToString(payload)
	digest := sha256.Sum256([]byte(in))
	if err := p.SignInit(s, []*pkcs11.Mechanism{pkcs11.NewMechanism(pkcs11.CKM_ECDSA, nil)}, objs[0]); err != nil {
		t.Fatal(err)
	}
	sig, err := p.Sign(s, digest[:]) // r || s, as JWS wants
	if err != nil || len(sig) != 64 {
		t.Fatalf("sign: %v (%d bytes)", err, len(sig))
	}
	return in + "." + b64.EncodeToString(sig)
}

func engineClient(t *testing.T, withCert bool) *http.Client {
	t.Helper()
	pki := os.Getenv("E2E_PKI")
	caPEM, _ := os.ReadFile(filepath.Join(pki, "ca.crt"))
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(caPEM)
	cfg := &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
	if withCert {
		cert, err := tls.LoadX509KeyPair(filepath.Join(pki, "engine.crt"), filepath.Join(pki, "engine.key"))
		if err != nil {
			t.Fatal(err)
		}
		cfg.Certificates = []tls.Certificate{cert}
	}
	return &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: cfg}}
}

func sendInstruction(t *testing.T, c *http.Client, token, key string) (int, string) {
	t.Helper()
	req, _ := http.NewRequest("POST", os.Getenv("E2E_PAYER_CONNECTOR")+"/v1/instructions", strings.NewReader(token))
	req.Header.Set("Content-Type", "application/jwt")
	req.Header.Set("Idempotency-Key", key)
	resp, err := c.Do(req)
	if err != nil {
		return 0, err.Error()
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(raw)
}

// O done-when: a replayed instruction is refused. A genuine instruction, signed with FacePal's
// key in the HSM, reaches the bank once; the same token again is refused by the connector.
func TestAReplayedInstructionIsRefused(t *testing.T) {
	connectorEnv(t)
	jti := make([]byte, 18)
	_, _ = rand.Read(jti)
	now := time.Now().Unix()
	unknown := "pay_01JF8Q2K9D4X7M5N3P2R6S8TZZ" // never instructed: the bank answers 404
	key := "inq-1-" + unknown
	token := signInstruction(t, map[string]any{"iss": "facepal", "aud": payerBank, "iat": now, "exp": now + 60,
		"jti": b64.EncodeToString(jti), "act": "inquire", "idempotency_key": key, "payment_id": unknown})
	engine := engineClient(t, true)

	if code, body := sendInstruction(t, engine, token, key); code != http.StatusNotFound || !strings.Contains(body, "UNKNOWN_INSTRUCTION") {
		t.Fatalf("first delivery: %d %s (want the bank's 404)", code, body)
	}
	if code, body := sendInstruction(t, engine, token, key); code != http.StatusConflict || !strings.Contains(body, "INSTRUCTION_REPLAYED") {
		t.Fatalf("replay: %d %s", code, body)
	}
	// Not FacePal's key: a token signed by anyone else is refused.
	other := strings.Split(token, ".")
	if code, _ := sendInstruction(t, engine, other[0]+"."+other[1]+"."+b64.EncodeToString(make([]byte, 64)), key); code != http.StatusUnauthorized {
		t.Fatalf("forged signature: %d", code)
	}
	// Not FacePal's engine: no client certificate, no connection.
	if code, body := sendInstruction(t, engineClient(t, false), token, key); code != 0 {
		t.Fatalf("a caller without the engine's certificate got an answer: %d %s", code, body)
	}
}

// Results travel bank -> connector -> edge -> cell router -> engine (submitBankResult), and every
// queued result was taken.
var bankResultRouted = regexp.MustCompile(`"msg":"routed","method":"POST","path":"/v1/bank-results","status":2\d\d`)

func TestBankResultsReachTheEngineThroughTheEdge(t *testing.T) {
	connectorEnv(t)
	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "12.00")
	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	deadline := time.Now().Add(15 * time.Second)
	for {
		logs, _ := os.ReadFile(os.Getenv("E2E_EDGE_LOG"))
		pending := -1
		if resp, err := http.Get(os.Getenv("E2E_PAYER_CONNECTOR_MGMT") + "/readyz"); err == nil {
			var r struct {
				Pending int `json:"results_pending"`
			}
			_ = json.NewDecoder(resp.Body).Decode(&r)
			resp.Body.Close()
			pending = r.Pending
		}
		// The cell side only tunnels workload TLS (ADR-0052); the front logs what the router answered.
		routed := bankResultRouted.Match(logs)
		if routed && pending == 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("result routed through the edge: %v, results pending at the connector: %d", routed, pending)
		}
		time.Sleep(200 * time.Millisecond)
	}
	for _, f := range []string{"connector-sbka.log", "connector-sbkb.log", "edge.log"} {
		raw, _ := os.ReadFile(filepath.Join(filepath.Dir(os.Getenv("E2E_EDGE_LOG")), f))
		for _, secret := range []string{payerToken, merchantIBAN, "eyJ"} {
			if strings.Contains(string(raw), secret) {
				t.Errorf("%s contains %q", f, secret)
			}
		}
	}
	fmt.Println("bank results reached the engine through the connector and the edge")
}
