package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
)

// Authorisation is the acquirer's answer (contracts/pci/card-acquiring-v1.yaml).
type Authorisation struct {
	AuthorisationID   string `json:"authorisation_id"`
	Status            string `json:"status"` // APPROVED, DECLINED, REVERSED
	ResponseCode      string `json:"response_code"`
	AuthorisationCode string `json:"authorisation_code"`
}

var (
	errAcquirerUnavailable = errors.New("acquirer: unavailable")
	errAcquirerUnknown     = errors.New("acquirer: no such authorisation")
)

// Acquirer speaks card-acquiring-v1 to the merchant's bank. The HTTP client carries the
// mutual TLS certificate. The request body holds the network token and the cryptogram: it is
// built here, sent once, and never logged.
type Acquirer struct {
	HTTP *http.Client
}

type authorisationRequest struct {
	AuthorisationID string            `json:"authorisation_id"`
	Merchant        acquirerMerchant  `json:"merchant"`
	Amount          string            `json:"amount"`
	Currency        string            `json:"currency"`
	PaymentToken    acquirerTokenJSON `json:"payment_token"`
}

type acquirerMerchant struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	TerminalID string `json:"terminal_id,omitempty"`
}

type acquirerTokenJSON struct {
	Scheme      string `json:"scheme"`
	Value       string `json:"value"`
	ExpiryMonth string `json:"expiry_month"`
	ExpiryYear  string `json:"expiry_year"`
	Cryptogram  string `json:"cryptogram"`
	ECI         string `json:"eci"`
}

func (a *Acquirer) Authorise(ctx context.Context, base string, in authorisationRequest) (Authorisation, error) {
	raw, err := json.Marshal(in)
	if err != nil {
		return Authorisation{}, err
	}
	return a.do(ctx, http.MethodPost, base+"/v1/authorisations", "auth-"+in.AuthorisationID, raw)
}

func (a *Acquirer) Get(ctx context.Context, base, id string) (Authorisation, error) {
	return a.do(ctx, http.MethodGet, base+"/v1/authorisations/"+url.PathEscape(id), "", nil)
}

// Reverse asks the acquirer to reverse an authorisation. One it never received is recorded as
// reversed, so a late arrival is refused.
func (a *Acquirer) Reverse(ctx context.Context, base, id string) (Authorisation, error) {
	return a.do(ctx, http.MethodPost, base+"/v1/authorisations/"+url.PathEscape(id)+"/reversals", "rev-"+id, []byte("{}"))
}

func (a *Acquirer) do(ctx context.Context, method, u, key string, body []byte) (Authorisation, error) {
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, u, rd)
	if err != nil {
		return Authorisation{}, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	resp, err := a.HTTP.Do(req)
	if err != nil {
		return Authorisation{}, errAcquirerUnavailable // the request may have arrived
	}
	defer func() { _ = resp.Body.Close() }()
	switch {
	case resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusCreated:
		var out Authorisation
		if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<16)).Decode(&out); err != nil || out.Status == "" {
			return Authorisation{}, errAcquirerUnavailable
		}
		return out, nil
	case resp.StatusCode == http.StatusNotFound:
		return Authorisation{}, errAcquirerUnknown
	default: // 409 (another body for this authorisation), 5xx: nothing is known
		return Authorisation{}, errAcquirerUnavailable
	}
}
