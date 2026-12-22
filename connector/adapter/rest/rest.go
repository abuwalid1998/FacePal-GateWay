// Package rest is the REST adapter: FacePal's reference orchestrator API, which the bank
// simulator speaks (sim/README.md). A bank whose orchestrator offers another API writes its own
// adapter against the same interface and contract tests (adapter/adaptertest).
package rest

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
)

type Adapter struct {
	BaseURL string // the orchestrator, e.g. https://payments.internal.bank/api
	// CallbackURL is where the orchestrator reports results: the connector's local API.
	CallbackURL string
	Client      *http.Client
}

func New(baseURL, callbackURL string) *Adapter {
	return &Adapter{BaseURL: strings.TrimRight(baseURL, "/"), CallbackURL: callbackURL, Client: &http.Client{Timeout: 10 * time.Second}}
}

type instruction struct {
	PaymentID          string `json:"payment_id"`
	EndToEndID         string `json:"end_to_end_id"`
	DebtorAccountRef   string `json:"debtor_account_ref,omitempty"`
	CreditorIBAN       string `json:"creditor_iban,omitempty"`
	CreditorBIC        string `json:"creditor_bic,omitempty"`
	CreditorName       string `json:"creditor_name,omitempty"`
	Amount             string `json:"amount"`
	Currency           string `json:"currency"`
	StepUpConfirmed    bool   `json:"step_up_confirmed"`
	CallbackURL        string `json:"callback_url"`
	OriginalEndToEndID string `json:"original_end_to_end_id,omitempty"`
}

func (a *Adapter) Instruct(ctx context.Context, in adapter.Instruction) (adapter.Answer, error) {
	return a.post(ctx, "/v1/instructions", in.IdempotencyKey, instruction{
		PaymentID: in.PaymentID, EndToEndID: in.EndToEndID, DebtorAccountRef: in.DebtorRef,
		CreditorIBAN: in.CreditorIBAN, CreditorBIC: in.CreditorBIC, CreditorName: in.CreditorName,
		Amount: in.Amount, Currency: in.Currency, StepUpConfirmed: in.StepUpConfirmed,
		CallbackURL: a.CallbackURL, OriginalEndToEndID: in.OriginalEndToEndID,
	})
}

func (a *Adapter) Inquire(ctx context.Context, paymentID, key string) (adapter.Answer, error) {
	return a.post(ctx, "/v1/instructions/"+url.PathEscape(paymentID)+"/status-requests", key, struct{}{})
}

func (a *Adapter) Cancel(ctx context.Context, paymentID, key string) (adapter.Answer, error) {
	return a.post(ctx, "/v1/instructions/"+url.PathEscape(paymentID)+"/cancellations", key, struct{}{})
}

// Recall asks the orchestrator to recall a credited transfer (adapter.Recaller, ADR-0047).
func (a *Adapter) Recall(ctx context.Context, paymentID, originalE2E, reasonCode, key string) (adapter.Answer, error) {
	return a.post(ctx, "/v1/instructions/"+url.PathEscape(paymentID)+"/recalls", key, struct {
		OriginalEndToEndID string `json:"original_end_to_end_id"`
		ReasonCode         string `json:"reason_code"`
	}{originalE2E, reasonCode})
}

func (a *Adapter) post(ctx context.Context, path, key string, body any) (adapter.Answer, error) {
	raw, err := json.Marshal(body)
	if err != nil {
		return adapter.Answer{}, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, a.BaseURL+path, bytes.NewReader(raw))
	if err != nil {
		return adapter.Answer{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", key)
	if tp, ok := ctx.Value(traceparentKey{}).(string); ok {
		req.Header.Set("traceparent", tp)
	}
	resp, err := a.Client.Do(req)
	if err != nil {
		return adapter.Answer{}, fmt.Errorf("%w: %v", adapter.ErrUnavailable, err)
	}
	defer func() { _ = resp.Body.Close() }()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	switch {
	case resp.StatusCode == http.StatusNotFound:
		return adapter.Answer{}, adapter.ErrUnknownInstruction
	case resp.StatusCode >= 500 || resp.StatusCode == http.StatusTooManyRequests:
		return adapter.Answer{}, fmt.Errorf("%w: status %d", adapter.ErrUnavailable, resp.StatusCode)
	case resp.StatusCode >= 300:
		return adapter.Answer{}, fmt.Errorf("%w: status %d", adapter.ErrRefused, resp.StatusCode)
	}
	var ans adapter.Answer
	if err := json.Unmarshal(data, &ans); err != nil || ans.Status == "" {
		return adapter.Answer{}, fmt.Errorf("%w: unreadable answer", adapter.ErrUnavailable)
	}
	return ans, nil
}

// messagesLimit bounds one payment's message trail.
const messagesLimit = 1 << 20

// Messages lists a transfer's ISO 20022 messages (adapter.Messages, ADR-0075): GET
// /v1/instructions/{id}/messages.
func (a *Adapter) Messages(ctx context.Context, paymentID string) ([]adapter.Message, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, a.BaseURL+"/v1/instructions/"+url.PathEscape(paymentID)+"/messages", nil)
	if err != nil {
		return nil, err
	}
	if tp, ok := ctx.Value(traceparentKey{}).(string); ok {
		req.Header.Set("traceparent", tp)
	}
	resp, err := a.Client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", adapter.ErrUnavailable, err)
	}
	defer func() { _ = resp.Body.Close() }()
	data, err := io.ReadAll(io.LimitReader(resp.Body, messagesLimit+1))
	switch {
	case err != nil:
		return nil, fmt.Errorf("%w: %v", adapter.ErrUnavailable, err)
	case resp.StatusCode == http.StatusNotFound:
		return nil, adapter.ErrUnknownInstruction
	case resp.StatusCode >= 500 || resp.StatusCode == http.StatusTooManyRequests:
		return nil, fmt.Errorf("%w: status %d", adapter.ErrUnavailable, resp.StatusCode)
	case resp.StatusCode != http.StatusOK || len(data) > messagesLimit:
		return nil, fmt.Errorf("%w: status %d, %d bytes", adapter.ErrRefused, resp.StatusCode, len(data))
	}
	var out struct {
		Messages []adapter.Message `json:"messages"`
	}
	if json.Unmarshal(data, &out) != nil {
		return nil, fmt.Errorf("%w: unreadable answer", adapter.ErrUnavailable)
	}
	return out.Messages, nil
}

// Records lists what the bank debited on date (adapter.Records): GET
// /v1/reconciliation/records/{date}?bic=. A day's list can be large, so only ctx bounds the
// call, not the client's timeout for instructions.
func (a *Adapter) Records(ctx context.Context, date, bic string) (io.ReadCloser, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet,
		a.BaseURL+"/v1/reconciliation/records/"+url.PathEscape(date)+"?bic="+url.QueryEscape(bic), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "text/csv")
	if tp, ok := ctx.Value(traceparentKey{}).(string); ok {
		req.Header.Set("traceparent", tp)
	}
	resp, err := (&http.Client{Transport: a.Client.Transport}).Do(req)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", adapter.ErrUnavailable, err)
	}
	switch {
	case resp.StatusCode >= 500 || resp.StatusCode == http.StatusTooManyRequests:
		_ = resp.Body.Close()
		return nil, fmt.Errorf("%w: status %d", adapter.ErrUnavailable, resp.StatusCode)
	case resp.StatusCode != http.StatusOK:
		_ = resp.Body.Close()
		return nil, fmt.Errorf("%w: status %d", adapter.ErrRefused, resp.StatusCode)
	}
	return resp.Body, nil
}

type traceparentKey struct{}

// WithTraceparent passes the W3C trace context on to the orchestrator.
func WithTraceparent(ctx context.Context, tp string) context.Context {
	return context.WithValue(ctx, traceparentKey{}, tp)
}
