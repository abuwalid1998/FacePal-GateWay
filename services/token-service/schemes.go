package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
)

// What a scheme can say, beyond yes. Messages never carry a response body: a scheme's error
// body may echo what it was sent.
var (
	errNotEligible    = errors.New("scheme: card not eligible")
	errIssuerDeclined = errors.New("scheme: issuer declined")
	errInvalidPayload = errors.New("scheme: provisioning payload refused")
	errTokenInactive  = errors.New("scheme: token not active")
	errTokenUnknown   = errors.New("scheme: token unknown")
	errUnavailable    = errors.New("scheme: unavailable")
)

// Token is what a scheme returns for a tokenised card. Ref is the scheme's reference (stored
// encrypted); the token's digits are not returned here at all.
type Token struct {
	Ref     string
	Last4   string // the card's
	Expires string // the token's, YYYY-MM
	Active  bool
}

// PaymentToken is a network token with a one-time cryptogram: what the acquirer needs. It lives
// only in memory, for one authorisation, and never in a log or a row.
type PaymentToken struct {
	Value, ExpiryMonth, ExpiryYear, Cryptogram, ECI string
}

// Scheme is a token service provider: Visa Token Service or Mastercard MDES.
type Scheme interface {
	Tokenise(ctx context.Context, cardRef, payload string) (Token, error)
	Cryptogram(ctx context.Context, ref, paymentID string) (PaymentToken, error)
	Delete(ctx context.Context, ref string) error
}

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// post sends a JSON body, signed by sign, and decodes a 2xx answer into out. Any other status
// is returned with the decoded error body in errOut, for the caller to map.
func post(ctx context.Context, c *http.Client, u string, body any, sign func(*http.Request, []byte) error, out, errOut any) (int, error) {
	raw, err := json.Marshal(body)
	if err != nil {
		return 0, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(raw))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	if err := sign(req, raw); err != nil {
		return 0, err
	}
	resp, err := c.Do(req)
	if err != nil {
		return 0, errUnavailable
	}
	defer func() { _ = resp.Body.Close() }()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode/100 == 2 {
		if out != nil && json.Unmarshal(b, out) != nil {
			return resp.StatusCode, fmt.Errorf("scheme: answer does not parse")
		}
		return resp.StatusCode, nil
	}
	if errOut != nil {
		_ = json.Unmarshal(b, errOut)
	}
	if resp.StatusCode >= 500 || resp.StatusCode == http.StatusTooManyRequests {
		return resp.StatusCode, errUnavailable
	}
	return resp.StatusCode, nil
}

// --- Visa Token Service ---

// VTS is a token requestor's client for Visa Token Service: `apiKey` in the query and
// `x-pay-token` over the resource path, query and body (mutual TLS in the client's transport).
type VTS struct {
	BaseURL  string // e.g. https://sandbox.api.visa.com
	APIKey   string
	Secret   []byte
	ClientID string // clientAppID
	HTTP     *http.Client
	Now      func() time.Time
}

type vtsError struct {
	ErrorResponse struct {
		Reason string `json:"reason"`
	} `json:"errorResponse"`
}

type vtsDate struct {
	Month string `json:"month"`
	Year  string `json:"year"`
}

func (v *VTS) call(ctx context.Context, path string, body, out any) (int, string, error) {
	q := url.Values{"apiKey": {v.APIKey}}.Encode()
	var e vtsError
	status, err := post(ctx, v.HTTP, v.BaseURL+path+"?"+q, body, func(r *http.Request, raw []byte) error {
		r.Header.Set("x-pay-token", schemeauth.XPayToken(v.Secret, v.Now(), r.URL.Path, r.URL.RawQuery, raw))
		return nil
	}, out, &e)
	return status, e.ErrorResponse.Reason, err
}

func (v *VTS) Tokenise(ctx context.Context, cardRef, payload string) (Token, error) {
	var out struct {
		ID                string `json:"vProvisionedTokenID"`
		PaymentInstrument struct {
			Last4 string `json:"last4"`
		} `json:"paymentInstrument"`
		TokenInfo struct {
			Status         string  `json:"tokenStatus"`
			ExpirationDate vtsDate `json:"expirationDate"`
		} `json:"tokenInfo"`
	}
	status, reason, err := v.call(ctx, "/vts/provisionedTokens", map[string]any{
		"clientAppID":           v.ClientID,
		"clientWalletAccountID": cardRef,
		"encPaymentInstrument":  payload,
		"protectionType":        "CLOUD",
		"presentationType":      []string{"ECOM"},
	}, &out)
	switch {
	case err != nil:
		return Token{}, err
	case status == http.StatusOK || status == http.StatusCreated:
		return Token{Ref: out.ID, Last4: out.PaymentInstrument.Last4, Active: out.TokenInfo.Status == "ACTIVE",
			Expires: out.TokenInfo.ExpirationDate.Year + "-" + out.TokenInfo.ExpirationDate.Month}, nil
	case reason == "cardNotEligible":
		return Token{}, errNotEligible
	case status == http.StatusForbidden:
		return Token{}, errIssuerDeclined
	default:
		return Token{}, errInvalidPayload
	}
}

func (v *VTS) Cryptogram(ctx context.Context, ref, paymentID string) (PaymentToken, error) {
	var out struct {
		TokenInfo struct {
			Token          string  `json:"token"`
			ExpirationDate vtsDate `json:"expirationDate"`
		} `json:"tokenInfo"`
		CryptogramInfo struct {
			Cryptogram string `json:"cryptogram"`
			ECI        string `json:"eci"`
		} `json:"cryptogramInfo"`
	}
	status, _, err := v.call(ctx, "/vts/provisionedTokens/"+url.PathEscape(ref)+"/payment",
		map[string]string{"clientPaymentDataID": paymentID}, &out)
	switch {
	case err != nil:
		return PaymentToken{}, err
	case status == http.StatusOK:
		return PaymentToken{Value: out.TokenInfo.Token, ExpiryMonth: out.TokenInfo.ExpirationDate.Month,
			ExpiryYear: out.TokenInfo.ExpirationDate.Year, Cryptogram: out.CryptogramInfo.Cryptogram, ECI: out.CryptogramInfo.ECI}, nil
	case status == http.StatusNotFound:
		return PaymentToken{}, errTokenUnknown
	case status == http.StatusForbidden:
		return PaymentToken{}, errTokenInactive
	default:
		return PaymentToken{}, fmt.Errorf("vts payment: status %d", status)
	}
}

func (v *VTS) Delete(ctx context.Context, ref string) error {
	status, _, err := v.call(ctx, "/vts/provisionedTokens/"+url.PathEscape(ref)+"/delete", map[string]any{
		"updateReason": map[string]string{"reasonCode": "CUSTOMER_CONFIRMED", "reasonDesc": "unlinked from FacePal"},
	}, nil)
	switch {
	case err != nil:
		return err
	case status == http.StatusOK || status == http.StatusNotFound: // gone either way
		return nil
	default:
		return fmt.Errorf("vts delete: status %d", status)
	}
}

// --- Mastercard Digital Enablement Service ---

// MDES is a token requestor's client for MDES: every request signed with OAuth 1.0a
// (RSA-SHA256, body hash) with the token requestor's signing key.
type MDES struct {
	BaseURL          string // e.g. https://sandbox.api.mastercard.com
	Signer           schemeauth.OAuth1
	TokenRequestorID string
	HTTP             *http.Client
}

type mdesError struct {
	ErrorCode string `json:"errorCode"`
}

func (m *MDES) call(ctx context.Context, path string, body, out any) (int, string, error) {
	var e mdesError
	status, err := post(ctx, m.HTTP, m.BaseURL+path, body, func(r *http.Request, raw []byte) error {
		h, err := m.Signer.Header(r.Method, r.URL.String(), raw)
		if err != nil {
			return err
		}
		r.Header.Set("Authorization", h)
		return nil
	}, out, &e)
	return status, e.ErrorCode, err
}

func (m *MDES) Tokenise(ctx context.Context, cardRef, payload string) (Token, error) {
	var out struct {
		Decision  string `json:"decision"`
		Ref       string `json:"tokenUniqueReference"`
		TokenInfo struct {
			AccountPanSuffix string `json:"accountPanSuffix"`
			TokenExpiry      string `json:"tokenExpiry"` // MMYY
		} `json:"tokenInfo"`
	}
	status, code, err := m.call(ctx, "/mdes/digitization/static/1/0/tokenize", map[string]any{
		"requestId":          randHex(12),
		"responseHost":       "facepal",
		"tokenType":          "CLOUD",
		"tokenRequestorId":   m.TokenRequestorID,
		"taskId":             cardRef,
		"fundingAccountInfo": map[string]string{"pushAccountReceipt": payload},
		"consumerLanguage":   "en",
	}, &out)
	switch {
	case err != nil:
		return Token{}, err
	case status == http.StatusOK && out.Decision == "APPROVED":
		exp := out.TokenInfo.TokenExpiry
		if len(exp) != 4 {
			return Token{}, fmt.Errorf("mdes tokenize: token expiry")
		}
		return Token{Ref: out.Ref, Last4: out.TokenInfo.AccountPanSuffix, Expires: "20" + exp[2:] + "-" + exp[:2], Active: true}, nil
	case status == http.StatusOK:
		return Token{}, errIssuerDeclined
	case code == "CARD_NOT_ELIGIBLE":
		return Token{}, errNotEligible
	default:
		return Token{}, errInvalidPayload
	}
}

func (m *MDES) Cryptogram(ctx context.Context, ref, paymentID string) (PaymentToken, error) {
	var out struct {
		TransactionData struct {
			AccountNumber string `json:"accountNumber"`
			Expiry        string `json:"applicationExpiryDate"` // YYMMDD
			Cryptogram    string `json:"de48se43Data"`
			ECI           string `json:"eci"`
		} `json:"transactionData"`
	}
	status, code, err := m.call(ctx, "/mdes/remotetransaction/static/1/0/transact", map[string]string{
		"requestId":            paymentID,
		"tokenUniqueReference": ref,
		"dsrpType":             "UCAF",
		"unpredictableNumber":  randHex(4),
	}, &out)
	td := out.TransactionData
	switch {
	case err != nil:
		return PaymentToken{}, err
	case status == http.StatusOK && len(td.Expiry) == 6:
		return PaymentToken{Value: td.AccountNumber, ExpiryMonth: td.Expiry[2:4], ExpiryYear: "20" + td.Expiry[:2],
			Cryptogram: td.Cryptogram, ECI: td.ECI}, nil
	case code == "INVALID_TOKEN_STATUS":
		return PaymentToken{}, errTokenInactive
	case code == "INVALID_TOKEN_UNIQUE_REFERENCE":
		return PaymentToken{}, errTokenUnknown
	default:
		return PaymentToken{}, fmt.Errorf("mdes transact: status %d", status)
	}
}

func (m *MDES) Delete(ctx context.Context, ref string) error {
	status, code, err := m.call(ctx, "/mdes/digitization/static/1/0/delete", map[string]any{
		"requestId":             randHex(12),
		"responseHost":          "facepal",
		"tokenUniqueReferences": []string{ref},
		"causedBy":              "CARDHOLDER",
		"reasonCode":            "OTHER",
	}, nil)
	switch {
	case err != nil:
		return err
	case status == http.StatusOK || code == "INVALID_TOKEN_UNIQUE_REFERENCE": // gone either way
		return nil
	default:
		return fmt.Errorf("mdes delete: status %d", status)
	}
}
