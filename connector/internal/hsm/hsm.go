// Package hsm holds the connector's private key in the bank's HSM over PKCS#11 (O.4). The key is
// made inside the HSM, never leaves it, and signs the connector's TLS handshakes: towards FacePal
// as a client and towards FacePal's engine as a server. Red zone.
package hsm

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"net"
	"os"
	"strings"

	"github.com/ThalesGroup/crypto11"
)

// Config names the token and the key. Slot or TokenLabel picks the token.
type Config struct {
	Library    string // the HSM vendor's PKCS#11 module
	Slot       *uint
	TokenLabel string
	PinFile    string // readable by the connector only (mode 0400 or 0600)
	KeyLabel   string
}

type Key struct {
	ctx    *crypto11.Context
	Signer crypto.Signer
}

// ErrNoKey: the token has no key with this label; run `facepal-connector keygen`.
var ErrNoKey = errors.New("no key with this label in the HSM")

func configure(c Config) (*crypto11.Context, error) {
	if c.Library == "" || c.KeyLabel == "" || (c.Slot == nil && c.TokenLabel == "") {
		return nil, errors.New("hsm: library, key label and a slot or token label are required")
	}
	pin, err := readPin(c.PinFile)
	if err != nil {
		return nil, err
	}
	cfg := &crypto11.Config{Path: c.Library, Pin: pin}
	if c.Slot != nil {
		s := int(*c.Slot)
		cfg.SlotNumber = &s
	} else {
		cfg.TokenLabel = c.TokenLabel
	}
	ctx, err := crypto11.Configure(cfg)
	if err != nil {
		return nil, fmt.Errorf("hsm: %w", err)
	}
	return ctx, nil
}

func readPin(path string) (string, error) {
	fi, err := os.Stat(path)
	if err != nil {
		return "", fmt.Errorf("hsm: PIN file: %w", err)
	}
	if fi.Mode().Perm()&0o077 != 0 {
		return "", fmt.Errorf("hsm: PIN file %s must be readable by the connector only", path)
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	pin := strings.TrimSpace(string(b))
	if pin == "" {
		return "", errors.New("hsm: PIN file is empty")
	}
	return pin, nil
}

// Open finds the key by label.
func Open(c Config) (*Key, error) {
	ctx, err := configure(c)
	if err != nil {
		return nil, err
	}
	s, err := ctx.FindKeyPair(nil, []byte(c.KeyLabel))
	if err != nil {
		_ = ctx.Close()
		return nil, fmt.Errorf("hsm: %w", err)
	}
	if s == nil {
		_ = ctx.Close()
		return nil, ErrNoKey
	}
	if pk, ok := s.Public().(*ecdsa.PublicKey); !ok || pk.Curve != elliptic.P256() {
		_ = ctx.Close()
		return nil, errors.New("hsm: the key must be ECDSA P-256")
	}
	return &Key{ctx: ctx, Signer: s}, nil
}

// Generate makes a P-256 key pair inside the HSM (sensitive, not extractable) unless one with
// this label exists. It reports whether it made one.
func Generate(c Config) (*Key, bool, error) {
	if k, err := Open(c); err == nil {
		return k, false, nil
	} else if !errors.Is(err, ErrNoKey) {
		return nil, false, err
	}
	ctx, err := configure(c)
	if err != nil {
		return nil, false, err
	}
	id := make([]byte, 16)
	_, _ = rand.Read(id)
	s, err := ctx.GenerateECDSAKeyPairWithLabel(id, []byte(c.KeyLabel), elliptic.P256())
	if err != nil {
		_ = ctx.Close()
		return nil, false, fmt.Errorf("hsm: generate: %w", err)
	}
	return &Key{ctx: ctx, Signer: s}, true, nil
}

func (k *Key) Close() error { return k.ctx.Close() }

// CSR is a certificate request for the key, to be signed by FacePal's connector CA (sandbox or
// live). The subject must be the one in the bank's tenant file.
func (k *Key) CSR(subject pkix.Name, dnsNames []string, ips []net.IP) ([]byte, error) {
	der, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{
		Subject: subject, DNSNames: dnsNames, IPAddresses: ips, SignatureAlgorithm: x509.ECDSAWithSHA256,
	}, k.Signer)
	if err != nil {
		return nil, err
	}
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE REQUEST", Bytes: der}), nil
}

// Certificate pairs the certificate chain in certFile with the HSM key, refusing a certificate
// issued for another key.
func (k *Key) Certificate(certFile string) (tls.Certificate, error) {
	raw, err := os.ReadFile(certFile)
	if err != nil {
		return tls.Certificate{}, err
	}
	var chain [][]byte
	for b, rest := pem.Decode(raw); b != nil; b, rest = pem.Decode(rest) {
		if b.Type == "CERTIFICATE" {
			chain = append(chain, b.Bytes)
		}
	}
	if len(chain) == 0 {
		return tls.Certificate{}, fmt.Errorf("%s: no certificate", certFile)
	}
	leaf, err := x509.ParseCertificate(chain[0])
	if err != nil {
		return tls.Certificate{}, err
	}
	pub, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	if !ok || !pub.Equal(k.Signer.Public()) {
		return tls.Certificate{}, fmt.Errorf("%s was issued for another key", certFile)
	}
	return tls.Certificate{Certificate: chain, PrivateKey: k.Signer, Leaf: leaf}, nil
}
