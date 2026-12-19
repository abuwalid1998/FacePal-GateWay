// Package workloadtest issues a throwaway SPIFFE CA and X509-SVIDs for tests and the local stack
// (ADR-0052). Keys are generated when called and never written outside the given directory.
package workloadtest

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"math/big"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

// CA is a trust domain's signing authority.
type CA struct {
	TrustDomain string
	cert        *x509.Certificate
	key         *ecdsa.PrivateKey
}

// SVID is one workload's certificate and key, as PEM.
type SVID struct {
	ID      string
	CertPEM []byte
	KeyPEM  []byte
	Serial  *big.Int
}

func serial() *big.Int {
	n, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 127))
	if err != nil {
		panic(err)
	}
	return n
}

// NewCA makes a CA for trustDomain, valid for a day.
func NewCA(trustDomain string) (*CA, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	td, _ := url.Parse("spiffe://" + trustDomain)
	tmpl := &x509.Certificate{
		SerialNumber:          serial(),
		Subject:               pkix.Name{Organization: []string{"FacePal test"}, CommonName: trustDomain},
		NotBefore:             time.Now().Add(-time.Minute),
		NotAfter:              time.Now().Add(24 * time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		URIs:                  []*url.URL{td},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	return &CA{TrustDomain: trustDomain, cert: cert, key: key}, nil
}

// BundlePEM is the trust bundle a workload checks its peers against.
func (c *CA) BundlePEM() []byte {
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: c.cert.Raw})
}

// Issue makes an X509-SVID for id (spiffe://...), valid for an hour, with no DNS names.
func (c *CA) Issue(id string) (SVID, error) { return c.IssueFor(id, time.Hour) }

// IssueFor is Issue with another lifetime (a long local load run outlives an hour).
func (c *CA) IssueFor(id string, life time.Duration) (SVID, error) {
	u, err := url.Parse(id)
	if err != nil {
		return SVID{}, err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return SVID{}, err
	}
	sn := serial()
	tmpl := &x509.Certificate{
		SerialNumber:          sn,
		Subject:               pkix.Name{Organization: []string{"FacePal test"}},
		NotBefore:             time.Now().Add(-time.Minute),
		NotAfter:              time.Now().Add(life),
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageKeyAgreement,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		URIs:                  []*url.URL{u},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, c.cert, &key.PublicKey, c.key)
	if err != nil {
		return SVID{}, err
	}
	kder, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return SVID{}, err
	}
	return SVID{
		ID:      id,
		CertPEM: pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
		KeyPEM:  pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: kder}),
		Serial:  sn,
	}, nil
}

// Write puts svid.pem, svid_key.pem and bundle.pem in dir, each by an atomic rename, the way
// spiffe-helper does. The key is written 0600.
func (c *CA) Write(dir string, s SVID) error {
	for _, f := range []struct {
		name string
		data []byte
	}{{"svid_key.pem", s.KeyPEM}, {"svid.pem", s.CertPEM}, {"bundle.pem", c.BundlePEM()}} {
		tmp := filepath.Join(dir, "."+f.name+".tmp")
		if err := os.WriteFile(tmp, f.data, 0o600); err != nil {
			return fmt.Errorf("write %s: %w", f.name, err)
		}
		if err := os.Rename(tmp, filepath.Join(dir, f.name)); err != nil {
			return err
		}
	}
	return nil
}

// StackTransport is a test runner's transport for the local stack over workload TLS (make e2e):
// it presents the SVID in dir and, for an https request to a host:port that servers names
// ("127.0.0.1:8098=spiffe://facepal.local/ns/cell-01/sa/transaction-engine,..."), accepts only
// that server. Any other https host is refused; plain http and other URLs go out as before. With
// no dir it is http.DefaultTransport.
func StackTransport(dir, servers string) (http.RoundTripper, error) {
	if dir == "" {
		return http.DefaultTransport, nil
	}
	w, err := workload.New(dir, nil, nil)
	if err != nil {
		return nil, err
	}
	byHost := map[string]workload.ID{}
	for _, pair := range strings.Split(servers, ",") {
		if pair = strings.TrimSpace(pair); pair == "" {
			continue
		}
		host, raw, _ := strings.Cut(pair, "=")
		id, ok := workload.ParseID(raw)
		if !ok {
			return nil, fmt.Errorf("servers: %q is not host:port=SPIFFE ID", pair)
		}
		byHost[host] = id
	}
	tls := w.TransportTo(func(r *http.Request) (workload.ID, error) {
		id, ok := byHost[r.URL.Host]
		if !ok {
			return workload.ID{}, fmt.Errorf("no workload named for %s", r.URL.Host)
		}
		return id, nil
	})
	return &stackTransport{tls: tls}, nil
}

type stackTransport struct{ tls http.RoundTripper }

// RoundTrip sends https requests to the named services with the SVID; the edge and the
// simulators keep their own TLS settings in the callers' clients.
func (t *stackTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.URL.Scheme == "https" {
		return t.tls.RoundTrip(r)
	}
	return http.DefaultTransport.RoundTrip(r)
}
