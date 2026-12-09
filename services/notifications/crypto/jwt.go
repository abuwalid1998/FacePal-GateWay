package crypto

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
)

var b64 = base64.RawURLEncoding

// SignRS256 makes a compact JWS with RSASSA-PKCS1-v1_5 SHA-256: the assertion FCM's OAuth token
// endpoint takes for a service account (RFC 7523).
func SignRS256(key *rsa.PrivateKey, kid string, claims map[string]any) (string, error) {
	input, err := signingInput("RS256", kid, claims)
	if err != nil {
		return "", err
	}
	d := sha256.Sum256([]byte(input))
	sig, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, d[:])
	if err != nil {
		return "", err
	}
	return input + "." + b64.EncodeToString(sig), nil
}

// SignES256 makes a compact JWS with ECDSA P-256 SHA-256 (fixed-width r||s, RFC 7518 3.4): the
// APNs provider token.
func SignES256(key *ecdsa.PrivateKey, kid string, claims map[string]any) (string, error) {
	input, err := signingInput("ES256", kid, claims)
	if err != nil {
		return "", err
	}
	d := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, key, d[:])
	if err != nil {
		return "", err
	}
	sig := append(r.FillBytes(make([]byte, 32)), s.FillBytes(make([]byte, 32))...)
	return input + "." + b64.EncodeToString(sig), nil
}

func signingInput(alg, kid string, claims map[string]any) (string, error) {
	h, err := json.Marshal(map[string]string{"alg": alg, "kid": kid, "typ": "JWT"})
	if err != nil {
		return "", err
	}
	c, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	return b64.EncodeToString(h) + "." + b64.EncodeToString(c), nil
}

// ParsePKCS8 reads a PEM "PRIVATE KEY" (service account keys and APNs .p8 files are PKCS #8).
func ParsePKCS8(pemBytes []byte) (any, error) {
	block, _ := pem.Decode(pemBytes)
	if block == nil || block.Type != "PRIVATE KEY" {
		return nil, errors.New("not a PEM PKCS #8 private key")
	}
	k, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, fmt.Errorf("PKCS #8: %w", err)
	}
	return k, nil
}
