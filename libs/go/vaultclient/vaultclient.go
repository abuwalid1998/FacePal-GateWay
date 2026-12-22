// Package vaultclient makes the HTTP client that carries a service's Vault token (ADR-0090).
package vaultclient

import (
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"net/http"
	"os"
	"time"
)

// New trusts only the CA in caFile (VAULT_CACERT, the platform's CA for Vault), not the
// machine's. An empty name leaves the machine's trust, for local runs; a file that is named but
// missing or empty is an error, so the service does not start.
func New(caFile string) (*http.Client, error) {
	c := &http.Client{Timeout: 5 * time.Second}
	if caFile == "" {
		return c, nil
	}
	pem, err := os.ReadFile(caFile)
	if err != nil {
		return nil, fmt.Errorf("vault CA: %w", err)
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("vault CA: no certificate in %s", caFile)
	}
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.TLSClientConfig = &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
	c.Transport = t
	return c, nil
}
