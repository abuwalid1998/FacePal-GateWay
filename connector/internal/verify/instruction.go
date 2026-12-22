package verify

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
)

// Claims of an instruction (contracts/connector/instruction-claims.schema.json).
type Claims struct {
	Issuer         string `json:"iss"`
	Audience       string `json:"aud"`
	IssuedAt       int64  `json:"iat"`
	Expires        int64  `json:"exp"`
	ID             string `json:"jti"`
	Action         string `json:"act"` // instruct, inquire, cancel, recall or messages
	IdempotencyKey string `json:"idempotency_key"`
	PaymentID      string `json:"payment_id"`
	// instruct only
	EndToEndID         string `json:"end_to_end_id,omitempty"`
	Amount             string `json:"amount,omitempty"`
	Currency           string `json:"currency,omitempty"`
	FpidBankRef        string `json:"fpid_bank_ref,omitempty"`
	MerchantIBAN       string `json:"merchant_iban,omitempty"`
	MerchantBIC        string `json:"merchant_bic,omitempty"`
	MerchantName       string `json:"merchant_name,omitempty"`
	StepUpConfirmed    bool   `json:"step_up_confirmed,omitempty"`
	OriginalEndToEndID string `json:"original_end_to_end_id,omitempty"` // a refund's or a recall's original transfer
	// recall only (ADR-0047): the ISO 20022 cancellation reason
	ReasonCode string `json:"reason_code,omitempty"`
}

// Instruction turns verified instruct claims into what the adapter takes.
func (c Claims) Instruction() adapter.Instruction {
	return adapter.Instruction{IdempotencyKey: c.IdempotencyKey, PaymentID: c.PaymentID, EndToEndID: c.EndToEndID,
		DebtorRef: c.FpidBankRef, CreditorIBAN: c.MerchantIBAN, CreditorBIC: c.MerchantBIC, CreditorName: c.MerchantName,
		Amount: c.Amount, Currency: c.Currency, StepUpConfirmed: c.StepUpConfirmed, OriginalEndToEndID: c.OriginalEndToEndID}
}

// Verifier checks an instruction for one bank.
type Verifier struct {
	Keys     KeySource
	Issuer   string // "facepal"
	Audience string // this bank's ID
	Now      func() time.Time
	// MaxLifetime bounds exp - iat; Skew is the clock difference tolerated.
	MaxLifetime, Skew time.Duration
}

var (
	// ErrInvalid: the instruction is not FacePal's, not for this bank, or not valid now.
	ErrInvalid = errors.New("invalid instruction")
	// ErrKeysUnavailable: FacePal's keys could not be fetched; try again.
	ErrKeysUnavailable = errors.New("signing keys unavailable")

	idForm       = regexp.MustCompile(`^[A-Za-z0-9_-]{16,80}$`)
	keyForm      = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,120}$`)
	paymentForm  = regexp.MustCompile(`^(pay|rf)_[0-9A-HJKMNP-TV-Z]{26}$`)
	e2eForm      = regexp.MustCompile(`^[A-Za-z0-9]{1,35}$`)
	amountForm   = regexp.MustCompile(`^(0|[1-9][0-9]{0,14})\.[0-9]{2}$`)
	currencyForm = regexp.MustCompile(`^[A-Z]{3}$`)
	ibanForm     = regexp.MustCompile(`^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$`)
	bicForm      = regexp.MustCompile(`^[A-Z0-9]{8}([A-Z0-9]{3})?$`)
	recallForm   = regexp.MustCompile(`^pay_[0-9A-HJKMNP-TV-Z]{26}$`)
	recallReason = map[string]bool{"DUPL": true, "FRAD": true, "TECH": true, "CUST": true, "AM09": true}
	refForm      = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,80}$`)
)

// Verify returns the claims of a valid instruction. Errors wrap ErrInvalid or ErrKeysUnavailable;
// their text names the check that failed and never repeats the token.
func (v *Verifier) Verify(ctx context.Context, token string) (Claims, error) {
	c, err := parseCompact(token, 8192)
	if err != nil {
		return Claims{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	key, err := v.Keys.Key(ctx, c.kid)
	if errors.Is(err, errUnknownKey) {
		return Claims{}, fmt.Errorf("%w: unknown kid", ErrInvalid)
	}
	if err != nil {
		return Claims{}, fmt.Errorf("%w: %v", ErrKeysUnavailable, err)
	}
	if !c.signedBy(key) {
		return Claims{}, fmt.Errorf("%w: bad signature", ErrInvalid)
	}
	if _, err := uniqueObject(c.payload); err != nil {
		return Claims{}, fmt.Errorf("%w: claims: %v", ErrInvalid, err)
	}
	var cl Claims
	dec := json.NewDecoder(bytes.NewReader(c.payload))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cl); err != nil {
		return Claims{}, fmt.Errorf("%w: claims do not follow the contract", ErrInvalid)
	}
	if err := v.check(cl); err != nil {
		return Claims{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	return cl, nil
}

func (v *Verifier) check(c Claims) error {
	now := v.Now()
	iat, exp := time.Unix(c.IssuedAt, 0), time.Unix(c.Expires, 0)
	switch {
	case c.Issuer != v.Issuer:
		return errors.New("iss")
	case c.Audience != v.Audience:
		return errors.New("aud: not for this bank")
	case c.IssuedAt == 0 || c.Expires == 0 || !exp.After(iat) || exp.Sub(iat) > v.MaxLifetime:
		return errors.New("iat/exp")
	case iat.After(now.Add(v.Skew)):
		return errors.New("iat in the future")
	case !now.Before(exp.Add(v.Skew)):
		return errors.New("expired")
	case !idForm.MatchString(c.ID) || !keyForm.MatchString(c.IdempotencyKey) || !paymentForm.MatchString(c.PaymentID):
		return errors.New("jti, idempotency_key or payment_id")
	}
	instructOnly := c.EndToEndID != "" || c.Amount != "" || c.Currency != "" || c.FpidBankRef != "" || c.MerchantIBAN != "" ||
		c.MerchantBIC != "" || c.MerchantName != "" || c.StepUpConfirmed || c.OriginalEndToEndID != ""
	switch c.Action {
	case "inquire", "cancel", "messages":
		if instructOnly || c.ReasonCode != "" {
			return errors.New("an inquiry, cancellation or message request carries no transfer")
		}
		return nil
	case "recall": // names only the original transfer and why; the bank finds the money
		withoutOriginal := c.EndToEndID != "" || c.Amount != "" || c.Currency != "" || c.FpidBankRef != "" ||
			c.MerchantIBAN != "" || c.MerchantBIC != "" || c.MerchantName != "" || c.StepUpConfirmed
		if withoutOriginal || !e2eForm.MatchString(c.OriginalEndToEndID) || !recallReason[c.ReasonCode] || !recallForm.MatchString(c.PaymentID) {
			return errors.New("a recall names only the original transfer and a reason")
		}
		return nil
	case "instruct":
		if c.ReasonCode != "" {
			return errors.New("reason_code")
		}
	default:
		return errors.New("act")
	}
	if !e2eForm.MatchString(c.EndToEndID) || !amountForm.MatchString(c.Amount) || !currencyForm.MatchString(c.Currency) {
		return errors.New("end_to_end_id, amount or currency")
	}
	if c.OriginalEndToEndID != "" { // a refund: the bank finds both accounts
		if !e2eForm.MatchString(c.OriginalEndToEndID) || c.FpidBankRef != "" || c.MerchantIBAN != "" || c.MerchantBIC != "" ||
			c.MerchantName != "" || c.StepUpConfirmed {
			return errors.New("a refund names only the original transfer")
		}
		return nil
	}
	if !refForm.MatchString(c.FpidBankRef) || !ibanForm.MatchString(c.MerchantIBAN) || !bicForm.MatchString(c.MerchantBIC) ||
		c.MerchantName == "" || len(c.MerchantName) > 140 {
		return errors.New("fpid_bank_ref or merchant account")
	}
	return nil
}

// KeySource finds FacePal's public key by kid; *JWKS is one.
type KeySource interface {
	Key(ctx context.Context, kid string) (*ecdsa.PublicKey, error)
}
