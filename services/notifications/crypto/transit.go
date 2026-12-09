package crypto

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"
)

// Cipher encrypts a field bound to a context: a ciphertext made for one context does not decrypt
// under another, so it cannot be moved to another row (ADR-0015).
type Cipher interface {
	Encrypt(ctx context.Context, plaintext, context string) (string, error)
	Decrypt(ctx context.Context, ciphertext, context string) (string, error)
}

// Transit is Vault's Transit engine with a derived, non-exportable key. The token is read from
// a file on every call, so the Vault agent can renew it underneath.
type Transit struct {
	Address   string
	TokenFile string
	Key       string
	Client    *http.Client
}

func (t *Transit) Encrypt(ctx context.Context, plaintext, context string) (string, error) {
	out, err := t.call(ctx, "encrypt", map[string]string{
		"plaintext": base64.StdEncoding.EncodeToString([]byte(plaintext)),
		"context":   base64.StdEncoding.EncodeToString([]byte(context)),
	})
	if err != nil {
		return "", err
	}
	return out["ciphertext"], nil
}

func (t *Transit) Decrypt(ctx context.Context, ciphertext, context string) (string, error) {
	out, err := t.call(ctx, "decrypt", map[string]string{
		"ciphertext": ciphertext,
		"context":    base64.StdEncoding.EncodeToString([]byte(context)),
	})
	if err != nil {
		return "", err
	}
	b, err := base64.StdEncoding.DecodeString(out["plaintext"])
	if err != nil {
		return "", fmt.Errorf("transit: plaintext is not base64")
	}
	return string(b), nil
}

func (t *Transit) call(ctx context.Context, op string, body map[string]string) (map[string]string, error) {
	tok, err := os.ReadFile(t.TokenFile)
	if err != nil {
		return nil, fmt.Errorf("transit: token: %w", err)
	}
	raw, _ := json.Marshal(body)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, t.Address+"/v1/transit/"+op+"/"+t.Key, bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Vault-Token", strings.TrimSpace(string(tok)))
	c := t.Client
	if c == nil {
		c = &http.Client{Timeout: 5 * time.Second}
	}
	resp, err := c.Do(req)
	if err != nil {
		return nil, fmt.Errorf("transit %s: %w", op, err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("transit %s: status %d", op, resp.StatusCode) // the body may echo input: not logged
	}
	var out struct {
		Data map[string]any `json:"data"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return nil, fmt.Errorf("transit %s: %w", op, err)
	}
	strs := map[string]string{}
	for k, v := range out.Data {
		if s, ok := v.(string); ok {
			strs[k] = s
		}
	}
	return strs, nil
}
