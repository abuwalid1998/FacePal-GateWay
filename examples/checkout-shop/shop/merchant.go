package shop

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// Auth adds the shop's identity to a merchant API call.
type Auth interface {
	Apply(r *http.Request) error
}

// OAuth is merchant-v1's client credentials flow (production and the sandbox through the edge).
// The token is cached until shortly before it expires. The secret comes from the shop's secret
// store; never put it in code or config.
type OAuth struct {
	TokenURL     string
	ClientID     string
	ClientSecret string
	HTTP         *http.Client

	mu     sync.Mutex
	token  string
	expiry time.Time
}

func (o *OAuth) Apply(r *http.Request) error {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.token == "" || time.Now().After(o.expiry) {
		form := url.Values{"grant_type": {"client_credentials"}}
		req, err := http.NewRequestWithContext(r.Context(), "POST", o.TokenURL, strings.NewReader(form.Encode()))
		if err != nil {
			return err
		}
		req.SetBasicAuth(url.QueryEscape(o.ClientID), url.QueryEscape(o.ClientSecret))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		c := o.HTTP
		if c == nil {
			c = http.DefaultClient
		}
		resp, err := c.Do(req)
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		var tok struct {
			AccessToken string `json:"access_token"`
			ExpiresIn   int    `json:"expires_in"`
		}
		if resp.StatusCode != 200 || json.NewDecoder(resp.Body).Decode(&tok) != nil || tok.AccessToken == "" {
			return fmt.Errorf("token endpoint answered %d", resp.StatusCode)
		}
		o.token = tok.AccessToken
		o.expiry = time.Now().Add(time.Duration(tok.ExpiresIn-30) * time.Second)
	}
	r.Header.Set("Authorization", "Bearer "+o.token)
	return nil
}

// LocalCell sends the headers the cell router adds for a merchant's OAuth client, for a local
// stack without the edge (make e2e). Refused for anything but a loopback merchant API.
type LocalCell struct {
	Tenant string
	Client string
}

func (l LocalCell) Apply(r *http.Request) error {
	if h := r.URL.Hostname(); h != "127.0.0.1" && h != "localhost" {
		return errors.New("router headers are for a local stack only")
	}
	r.Header.Set("X-FacePal-Tenant", l.Tenant)
	r.Header.Set("X-FacePal-Caller", "merchant")
	r.Header.Set("X-FacePal-Client", l.Client)
	return nil
}

// Merchant calls merchant-v1 for the shop.
type Merchant struct {
	Base string
	Auth Auth
	HTTP *http.Client
}

// Do sends one call and returns the status and raw JSON answer, which the shop passes to checkout.js unchanged.
func (m *Merchant) Do(ctx context.Context, method, path string, body any, key string) (int, []byte, error) {
	var rdr io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return 0, nil, err
		}
		rdr = strings.NewReader(string(raw))
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(m.Base, "/")+path, rdr)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	if err := m.Auth.Apply(req); err != nil {
		return 0, nil, err
	}
	c := m.HTTP
	if c == nil {
		c = &http.Client{Timeout: 40 * time.Second}
	}
	resp, err := c.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return resp.StatusCode, raw, err
}
