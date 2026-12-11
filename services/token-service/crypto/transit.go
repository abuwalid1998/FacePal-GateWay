// Package crypto is the token service's use of Vault Transit (red zone: security lead). The
// scheme's token reference is the only secret-like value the service keeps; it is encrypted
// with a derived key bound to the card reference, and looked up by a Transit HMAC.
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

// Cipher encrypts a field bound to a context (a ciphertext made for one card does not decrypt
// as another's) and computes a keyed lookup hash.
type Cipher interface {
	Encrypt(ctx context.Context, plaintext, context string) (string, error)
	Decrypt(ctx context.Context, ciphertext, context string) (string, error)
	MAC(ctx context.Context, data string) (string, error)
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

// MAC is HMAC-SHA256 under the key's HMAC key (which Transit keeps apart from the encryption
// key): the same input gives the same value, so a scheme's notification finds its card.
func (t *Transit) MAC(ctx context.Context, data string) (string, error) {
	out, err := t.call(ctx, "hmac", map[string]string{
		"input":     base64.StdEncoding.EncodeToString([]byte(data)),
		"algorithm": "sha2-256",
	})
	if err != nil {
		return "", err
	}
	return out["hmac"], nil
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
