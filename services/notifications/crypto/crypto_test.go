package crypto

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
	"github.com/abuwalid1998/facepal-gateway/libs/go/vaulttest"
)

func TestMain(m *testing.M) {
	code := m.Run()
	vaulttest.Stop()
	os.Exit(code)
}

// The example receiver merchants copy must accept what the service signs.
func TestTheExampleReceiverAcceptsOurSignature(t *testing.T) {
	secret, err := NewWebhookSecret()
	if err != nil || !strings.HasPrefix(secret, "whsec_") || len(secret) != 70 {
		t.Fatalf("secret %d chars, %v", len(secret), err)
	}
	body := []byte(`{"id":"evt_1","type":"merchant.credited"}`)
	now := time.Unix(1765000000, 0)
	sig := SignWebhook(secret, now, body)
	if err := webhook.Verify(secret, sig, body, now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	if webhook.Verify(secret, sig, body, now.Add(6*time.Minute)) == nil {
		t.Fatal("a six-minute-old signature was accepted")
	}
}

func parts(t *testing.T, jws string) (map[string]any, map[string]any, []byte, []byte) {
	t.Helper()
	p := strings.Split(jws, ".")
	if len(p) != 3 {
		t.Fatalf("not a compact JWS: %d parts", len(p))
	}
	var h, c map[string]any
	hb, _ := b64.DecodeString(p[0])
	cb, _ := b64.DecodeString(p[1])
	sig, _ := b64.DecodeString(p[2])
	_ = json.Unmarshal(hb, &h)
	_ = json.Unmarshal(cb, &c)
	d := sha256.Sum256([]byte(p[0] + "." + p[1]))
	return h, c, d[:], sig
}

func TestJWTs(t *testing.T) {
	rk, _ := rsa.GenerateKey(rand.Reader, 2048)
	jws, err := SignRS256(rk, "k1", map[string]any{"iss": "svc@example"})
	if err != nil {
		t.Fatal(err)
	}
	h, c, d, sig := parts(t, jws)
	if h["alg"] != "RS256" || h["kid"] != "k1" || c["iss"] != "svc@example" {
		t.Fatalf("header %v claims %v", h, c)
	}
	if err := rsa.VerifyPKCS1v15(&rk.PublicKey, 5, d, sig); err != nil { // 5 = crypto.SHA256
		t.Fatal(err)
	}

	ek, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	jws, err = SignES256(ek, "ABC123", map[string]any{"iss": "TEAM", "iat": 1})
	if err != nil {
		t.Fatal(err)
	}
	h, _, d, sig = parts(t, jws)
	if h["alg"] != "ES256" || len(sig) != 64 {
		t.Fatalf("header %v, signature %d bytes", h, len(sig))
	}
	if !ecdsa.Verify(&ek.PublicKey, d, new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		t.Fatal("ES256 signature does not verify")
	}

	der, _ := x509.MarshalPKCS8PrivateKey(ek)
	k, err := ParsePKCS8(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	if _, ok := k.(*ecdsa.PrivateKey); !ok || err != nil {
		t.Fatalf("parsed %T, %v", k, err)
	}
	if _, err := ParsePKCS8([]byte("not pem")); err == nil {
		t.Fatal("garbage parsed")
	}
}

func TestTransitBindsCiphertextToItsContext(t *testing.T) {
	v := vaulttest.TransitKey(t, "notifications")
	c := &Transit{Address: v.Address, TokenFile: v.TokenFile, Key: "notifications"}
	ctx := context.Background()
	enc, err := c.Encrypt(ctx, "whsec_x", "merchant:mer_001")
	if err != nil || !strings.HasPrefix(enc, "vault:v1:") || strings.Contains(enc, "whsec") {
		t.Fatalf("ciphertext %q, %v", enc, err)
	}
	if got, err := c.Decrypt(ctx, enc, "merchant:mer_001"); err != nil || got != "whsec_x" {
		t.Fatalf("decrypt: %q, %v", got, err)
	}
	if _, err := c.Decrypt(ctx, enc, "merchant:mer_002"); err == nil {
		t.Fatal("ciphertext decrypted under another merchant's context")
	}
}
