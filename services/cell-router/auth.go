package main

import (
	"errors"
	"net/http"
	"regexp"
	"strings"
)

// merchantClient is the OAuth client ID the merchant API registers for a merchant (ADR-0017):
// "mer.<bank>.<merchant>". The bank comes from the name, so no tenant file lists merchants.
var merchantClient = regexp.MustCompile(`^mer\.([a-z0-9-]{1,32})\.([A-Za-z0-9_-]{1,64})$`)

// merchantTenant returns the bank of a merchant client ID, or false.
func merchantTenant(client string) (string, bool) {
	m := merchantClient.FindStringSubmatch(client)
	if m == nil {
		return "", false
	}
	return m[1], true
}

// Caller classes. Which class may use which operation is in policy.go.
const (
	CallerOAuth    = "oauth"    // the dashboard BFF and banks' servers: client credentials
	CallerMerchant = "merchant" // a merchant's server: client credentials, client "mer.<bank>.<merchant>"
	CallerMTLS     = "mtls"     // bank connectors and POS terminals: client certificate
	CallerPhone    = "phone"    // the bank's app on the customer's phone: device proof (ADR-0020)
	CallerNone     = "none"     // public operations only (JWKS)
)

// AttestationVerifier checks the phone's X-FacePal-App-Attestation header. Since stage P it is
// a device proof signed with the enrolled, hardware-attested device key (DeviceProof, ADR-0020).
type AttestationVerifier interface {
	// Verify returns the tenant whose app produced the token and an installation identifier.
	Verify(r *http.Request, token string) (tenant, install string, err error)
}

// StubAttestation accepts "stub.<tenant>.<install>". Sandbox and local only (ATTESTATION_MODE=stub).
type StubAttestation struct{}

var stubToken = regexp.MustCompile(`^stub\.([a-z0-9-]+)\.([A-Za-z0-9_-]{1,64})$`)

func (StubAttestation) Verify(_ *http.Request, token string) (string, string, error) {
	m := stubToken.FindStringSubmatch(token)
	if m == nil {
		return "", "", errors.New("not a stub attestation token")
	}
	return m[1], m[2], nil
}

// RefuseAttestation refuses every phone call: the router's default when no device directory is configured.
type RefuseAttestation struct{}

func (RefuseAttestation) Verify(*http.Request, string) (string, string, error) {
	return "", "", errors.New("no device directory is configured")
}

// subjectFromXFCC reads the client certificate subject that Envoy put in
// X-Forwarded-Client-Cert. Envoy strips this header on the public listener, so it can only
// arrive from the mTLS listener. Only the first element (the direct client) counts. Values may
// be quoted and contain commas and semicolons (subjects do), so split outside quotes only.
func subjectFromXFCC(xfcc string) string {
	var field strings.Builder
	quoted := false
	flush := func() (string, bool) {
		k, v, ok := strings.Cut(field.String(), "=")
		field.Reset()
		if ok && strings.EqualFold(strings.TrimSpace(k), "Subject") {
			return strings.Trim(v, `"`), true
		}
		return "", false
	}
	for _, r := range xfcc {
		switch {
		case r == '"':
			quoted = !quoted
			field.WriteRune(r)
		case !quoted && r == ';':
			if s, ok := flush(); ok {
				return s
			}
		case !quoted && r == ',':
			s, _ := flush()
			return s // end of the first element
		default:
			field.WriteRune(r)
		}
	}
	s, _ := flush()
	return s
}
