package main

import (
	"errors"
	"regexp"
	"strings"
)

// Caller classes. Which class may use which operation is in policy.go.
const (
	CallerOAuth = "oauth" // merchants' servers and the dashboard BFF: client credentials
	CallerMTLS  = "mtls"  // bank connectors and POS terminals: client certificate
	CallerPhone = "phone" // the bank's app on the customer's phone: app attestation
	CallerNone  = "none"  // public operations only (JWKS)
)

// AttestationVerifier checks the phone app's attestation token (Play Integrity / App Attest).
// The real one arrives with the SDK in stage P.
type AttestationVerifier interface {
	// Verify returns the tenant whose app produced the token and an installation identifier.
	Verify(token string) (tenant, install string, err error)
}

// StubAttestation accepts "stub.<tenant>.<install>". Sandbox and local only (ATTESTATION_MODE=stub).
type StubAttestation struct{}

var stubToken = regexp.MustCompile(`^stub\.([a-z0-9-]+)\.([A-Za-z0-9_-]{1,64})$`)

func (StubAttestation) Verify(token string) (string, string, error) {
	m := stubToken.FindStringSubmatch(token)
	if m == nil {
		return "", "", errors.New("not a stub attestation token")
	}
	return m[1], m[2], nil
}

// RefuseAttestation is the default outside sandbox until stage P: every phone call is refused.
type RefuseAttestation struct{}

func (RefuseAttestation) Verify(string) (string, string, error) {
	return "", "", errors.New("app attestation is not available yet")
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
