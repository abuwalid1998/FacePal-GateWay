package main

import (
	"bytes"
	"context"
	"crypto/rsa"
	"encoding/json"
	"errors"
	"fmt"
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

// FCM sends through the Firebase Cloud Messaging HTTP v1 API. The service account key comes from
// Vault (rendered to a file by the Vault agent); the access token is fetched with an RS256
// assertion (RFC 7523) and cached until a minute before it expires.
type FCM struct {
	BaseURL string // https://fcm.googleapis.com
	Client  *http.Client
	Now     func() time.Time

	project, email, keyID, tokenURI string
	key                             *rsa.PrivateKey

	mu      sync.Mutex
	access  string
	expires time.Time
}

// LoadFCM reads a Google service account JSON key.
func LoadFCM(path, baseURL string) (*FCM, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var sa struct {
		ProjectID    string `json:"project_id"`
		PrivateKeyID string `json:"private_key_id"`
		PrivateKey   string `json:"private_key"`
		ClientEmail  string `json:"client_email"`
		TokenURI     string `json:"token_uri"`
	}
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, fmt.Errorf("FCM credentials: %w", err)
	}
	k, err := crypto.ParsePKCS8([]byte(sa.PrivateKey))
	if err != nil {
		return nil, fmt.Errorf("FCM credentials: %w", err)
	}
	rk, ok := k.(*rsa.PrivateKey)
	if !ok || sa.ProjectID == "" || sa.ClientEmail == "" || sa.TokenURI == "" {
		return nil, errors.New("FCM credentials: need an RSA key, project_id, client_email and token_uri")
	}
	if baseURL == "" {
		baseURL = "https://fcm.googleapis.com"
	}
	return &FCM{BaseURL: strings.TrimRight(baseURL, "/"), Client: &http.Client{Timeout: 5 * time.Second}, Now: time.Now,
		project: sa.ProjectID, email: sa.ClientEmail, keyID: sa.PrivateKeyID, tokenURI: sa.TokenURI, key: rk}, nil
}

func (f *FCM) token(ctx context.Context, refresh bool) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	now := f.Now()
	if !refresh && f.access != "" && now.Before(f.expires) {
		return f.access, nil
	}
	assertion, err := crypto.SignRS256(f.key, f.keyID, map[string]any{
		"iss": f.email, "scope": "https://www.googleapis.com/auth/firebase.messaging",
		"aud": f.tokenURI, "iat": now.Unix(), "exp": now.Add(time.Hour).Unix(),
	})
	if err != nil {
		return "", err
	}
	form := url.Values{"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"}, "assertion": {assertion}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.tokenURI, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := f.Client.Do(req)
	if err != nil {
		return "", err
	}
	defer func() { _ = resp.Body.Close() }()
	var out struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if resp.StatusCode != http.StatusOK || json.NewDecoder(resp.Body).Decode(&out) != nil || out.AccessToken == "" {
		return "", fmt.Errorf("FCM token endpoint: status %d", resp.StatusCode)
	}
	f.access = out.AccessToken
	f.expires = now.Add(time.Duration(out.ExpiresIn)*time.Second - time.Minute)
	return f.access, nil
}

func (f *FCM) Push(ctx context.Context, token string, m PushMessage, expires time.Time) (PushOutcome, int, error) {
	ttl := int(time.Until(expires).Seconds())
	if f.Now != nil {
		ttl = int(expires.Sub(f.Now()).Seconds())
	}
	if ttl < 1 {
		ttl = 1
	}
	body, _ := json.Marshal(map[string]any{"message": map[string]any{
		"token":        token,
		"notification": map[string]string{"body": m.Display},
		"data":         map[string]string{"request_id": m.RequestID},
		"android":      map[string]any{"priority": "high", "ttl": strconv.Itoa(ttl) + "s"},
	}})
	for attempt := 0; attempt < 2; attempt++ {
		access, err := f.token(ctx, attempt > 0)
		if err != nil {
			return PushRetry, 0, err
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.BaseURL+"/v1/projects/"+url.PathEscape(f.project)+"/messages:send", bytes.NewReader(body))
		if err != nil {
			return PushRejected, 0, err
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+access)
		resp, err := f.Client.Do(req)
		if err != nil {
			return PushRetry, 0, err
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 16<<10))
		_ = resp.Body.Close()
		var e struct {
			Error struct {
				Status  string `json:"status"`
				Details []struct {
					ErrorCode string `json:"errorCode"`
				} `json:"details"`
			} `json:"error"`
		}
		_ = json.Unmarshal(raw, &e)
		code := e.Error.Status
		for _, d := range e.Error.Details {
			if d.ErrorCode != "" {
				code = d.ErrorCode
			}
		}
		switch {
		case resp.StatusCode == http.StatusOK:
			return PushDelivered, resp.StatusCode, nil
		case resp.StatusCode == http.StatusUnauthorized && attempt == 0:
			continue // the access token was revoked: fetch a new one once
		case code == "UNREGISTERED" || resp.StatusCode == http.StatusNotFound:
			return PushUnregistered, resp.StatusCode, statusError(resp.StatusCode, code)
		case resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500 || resp.StatusCode == http.StatusUnauthorized:
			return PushRetry, resp.StatusCode, statusError(resp.StatusCode, code)
		default:
			return PushRejected, resp.StatusCode, statusError(resp.StatusCode, code)
		}
	}
	return PushRetry, http.StatusUnauthorized, statusError(http.StatusUnauthorized, "")
}
