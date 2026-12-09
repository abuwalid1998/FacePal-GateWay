// Package crypto holds every signing and encryption step of the notification service.
// Red zone (services/*/crypto/): changes need the security lead (.github/CODEOWNERS).
package crypto

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"strconv"
	"time"
)

// SignatureHeader carries the webhook signature (merchant-v1 receivePaymentEvent, ADR-0017).
const SignatureHeader = "FacePal-Signature"

// SignWebhook returns `t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. The time is
// inside the MAC, so a captured delivery cannot be replayed with a fresh time.
func SignWebhook(secret string, at time.Time, body []byte) string {
	t := strconv.FormatInt(at.Unix(), 10)
	m := hmac.New(sha256.New, []byte(secret))
	m.Write([]byte(t + "."))
	m.Write(body)
	return "t=" + t + ",v1=" + hex.EncodeToString(m.Sum(nil))
}

// NewWebhookSecret is "whsec_" and 256 random bits, as the merchant API issued them in stage M.
func NewWebhookSecret() (string, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return "whsec_" + hex.EncodeToString(b), nil
}
