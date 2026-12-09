package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

// APNs sends through Apple's HTTP/2 provider API with a token-based (ES256) provider token,
// renewed every 50 minutes (Apple accepts 20 to 60).
type APNs struct {
	BaseURL string // https://api.push.apple.com, or api.sandbox.push.apple.com
	Topic   string // the bank app's bundle ID
	Client  *http.Client
	Now     func() time.Time

	keyID, teamID string
	key           *ecdsa.PrivateKey

	mu     sync.Mutex
	jwt    string
	issued time.Time
}

// LoadAPNs reads the .p8 signing key. caFile is for the sandbox simulator only.
func LoadAPNs(keyFile, keyID, teamID, topic, baseURL, caFile string) (*APNs, error) {
	raw, err := os.ReadFile(keyFile)
	if err != nil {
		return nil, err
	}
	k, err := crypto.ParsePKCS8(raw)
	if err != nil {
		return nil, err
	}
	ek, ok := k.(*ecdsa.PrivateKey)
	if !ok || keyID == "" || teamID == "" || topic == "" {
		return nil, errors.New("APNs: need a P-256 key, key ID, team ID and topic")
	}
	tlsCfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if caFile != "" {
		pem, err := os.ReadFile(caFile)
		if err != nil {
			return nil, err
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			return nil, errors.New("APNs: CA file has no certificate")
		}
		tlsCfg.RootCAs = pool
	}
	if baseURL == "" {
		baseURL = "https://api.push.apple.com"
	}
	tr := &http.Transport{TLSClientConfig: tlsCfg, ForceAttemptHTTP2: true, TLSHandshakeTimeout: 5 * time.Second}
	return &APNs{BaseURL: strings.TrimRight(baseURL, "/"), Topic: topic, Client: &http.Client{Transport: tr, Timeout: 5 * time.Second},
		Now: time.Now, keyID: keyID, teamID: teamID, key: ek}, nil
}

func (a *APNs) providerToken(refresh bool) (string, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.Now()
	if !refresh && a.jwt != "" && now.Sub(a.issued) < 50*time.Minute {
		return a.jwt, nil
	}
	t, err := crypto.SignES256(a.key, a.keyID, map[string]any{"iss": a.teamID, "iat": now.Unix()})
	if err != nil {
		return "", err
	}
	a.jwt, a.issued = t, now
	return t, nil
}

func (a *APNs) Push(ctx context.Context, token string, m PushMessage, expires time.Time) (PushOutcome, int, error) {
	body, _ := json.Marshal(map[string]any{
		"aps":        map[string]any{"alert": map[string]string{"body": m.Display}, "sound": "default"},
		"request_id": m.RequestID,
	})
	for attempt := 0; attempt < 2; attempt++ {
		jwt, err := a.providerToken(attempt > 0)
		if err != nil {
			return PushRejected, 0, err
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, a.BaseURL+"/3/device/"+url.PathEscape(token), bytes.NewReader(body))
		if err != nil {
			return PushRejected, 0, err
		}
		req.Header.Set("authorization", "bearer "+jwt)
		req.Header.Set("apns-topic", a.Topic)
		req.Header.Set("apns-push-type", "alert")
		req.Header.Set("apns-priority", "10")
		req.Header.Set("apns-expiration", strconv.FormatInt(expires.Unix(), 10))
		resp, err := a.Client.Do(req)
		if err != nil {
			return PushRetry, 0, err
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<10))
		_ = resp.Body.Close()
		var e struct {
			Reason string `json:"reason"`
		}
		_ = json.Unmarshal(raw, &e)
		switch {
		case resp.StatusCode == http.StatusOK:
			return PushDelivered, resp.StatusCode, nil
		case resp.StatusCode == http.StatusForbidden && e.Reason == "ExpiredProviderToken" && attempt == 0:
			continue
		case resp.StatusCode == http.StatusGone || e.Reason == "BadDeviceToken" || e.Reason == "Unregistered":
			return PushUnregistered, resp.StatusCode, statusError(resp.StatusCode, e.Reason)
		case resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500:
			return PushRetry, resp.StatusCode, statusError(resp.StatusCode, e.Reason)
		default:
			return PushRejected, resp.StatusCode, statusError(resp.StatusCode, e.Reason)
		}
	}
	return PushRetry, http.StatusForbidden, statusError(http.StatusForbidden, "ExpiredProviderToken")
}
