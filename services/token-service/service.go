package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/services/token-service/crypto"
)

// Service is the token service (component 13, ADR-0025).
type Service struct {
	DB       *pgxpool.Pool
	Log      *slog.Logger
	Now      func() time.Time
	Cipher   crypto.Cipher
	Schemes  map[string]Scheme // "visa", "mastercard"
	Acquirer *Acquirer
	// AcquirerURL is the merchant's bank's card-acquiring-v1 base URL ("" if it acquires no cards).
	AcquirerURL func(tenant string) string
	// Results is the engine's POST /internal/v1/card-results for a card of the given bank: the
	// engine in that bank's cell, where the payer's payments run (ADR-0014).
	Results     func(tenant string) string
	ResultsHTTP *http.Client
	// VTSSecret verifies Visa's notifications.
	VTSSecret []byte
	// Lease bounds one instruction attempt; longer than the scheme and acquirer timeouts.
	Lease time.Duration
}

// Problem is an answer other than success, as RFC 9457 problem details.
type Problem struct {
	Status       int
	Code, Detail string
}

func (p *Problem) Error() string { return p.Code }

var (
	fpidRe   = regexp.MustCompile(`^fp_[0-9A-HJKMNP-TV-Z]{26}$`)
	cardRe   = regexp.MustCompile(`^ctr_[0-9A-HJKMNP-TV-Z]{26}$`)
	payRe    = regexp.MustCompile(`^pay_[0-9A-HJKMNP-TV-Z]{26}$`)
	tenantRe = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,39}$`)
	last4Re  = regexp.MustCompile(`^[0-9]{4}$`)
)

// --- cards ---

// TokeniseIn is token-v1 TokeniseCard.
type TokeniseIn struct {
	TenantID            string `json:"tenant_id"`
	FPID                string `json:"fpid"`
	Scheme              string `json:"scheme"`
	ProvisioningPayload string `json:"provisioning_payload"`
}

// Card is token-v1 Card.
type Card struct {
	CardRef      string `json:"card_ref"`
	TenantID     string `json:"tenant_id"`
	Scheme       string `json:"scheme"`
	Last4        string `json:"last4"`
	Status       string `json:"status"`
	TokenExpires string `json:"token_expires,omitempty"`
}

func fingerprint(parts ...string) string {
	h := sha256.New()
	for _, p := range parts {
		h.Write([]byte(p))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}

// Tokenise asks the scheme for a network token. The payload is passed on and dropped: only
// its hash, as part of the idempotency fingerprint, is kept.
func (s *Service) Tokenise(ctx context.Context, key string, in TokeniseIn) (int, []byte, error) {
	switch {
	case !tenantRe.MatchString(in.TenantID), !fpidRe.MatchString(in.FPID):
		return 0, nil, &Problem{400, "INVALID_REQUEST", "tenant_id and fpid are required"}
	case s.Schemes[in.Scheme] == nil:
		return 0, nil, &Problem{400, "INVALID_REQUEST", "scheme is visa or mastercard"}
	case len(in.ProvisioningPayload) == 0 || len(in.ProvisioningPayload) > 8192:
		return 0, nil, &Problem{400, "INVALID_REQUEST", "provisioning_payload is 1 to 8192 characters"}
	}
	now := s.Now()
	return idempotent(ctx, s.DB, "tokenise", key, in.TenantID, fingerprint(in.TenantID, in.FPID, in.Scheme, in.ProvisioningPayload), now,
		func(tx pgx.Tx) (int, []byte, error) {
			ref := NewID("ctr", now)
			t, err := s.Schemes[in.Scheme].Tokenise(ctx, ref, in.ProvisioningPayload)
			switch {
			case errors.Is(err, errNotEligible):
				return problemBody(422, "CARD_NOT_ELIGIBLE", "the scheme will not tokenise this card")
			case errors.Is(err, errIssuerDeclined):
				return problemBody(422, "CARD_DECLINED_BY_ISSUER", "the issuer declined to tokenise this card")
			case errors.Is(err, errInvalidPayload):
				return problemBody(400, "INVALID_PROVISIONING_PAYLOAD", "the scheme refused the provisioning payload")
			case err != nil:
				return 0, nil, &Problem{503, "SCHEME_UNAVAILABLE", "try again with the same Idempotency-Key"}
			}
			if t.Ref == "" || !last4Re.MatchString(t.Last4) {
				return 0, nil, &Problem{503, "SCHEME_UNAVAILABLE", "the scheme's answer is incomplete"}
			}
			enc, err := s.Cipher.Encrypt(ctx, t.Ref, ref)
			if err != nil {
				return 0, nil, err
			}
			mac, err := s.Cipher.MAC(ctx, in.Scheme+":"+t.Ref)
			if err != nil {
				return 0, nil, err
			}
			c := Card{CardRef: ref, TenantID: in.TenantID, Scheme: in.Scheme, Last4: t.Last4, Status: "ACTIVE", TokenExpires: t.Expires}
			if !t.Active {
				c.Status = "SUSPENDED"
			}
			if _, err := tx.Exec(ctx, `INSERT INTO cards (card_ref, tenant_id, fpid, scheme, scheme_ref_enc, scheme_ref_mac, last4,
				status, token_expires, created_at, updated_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$10)`,
				ref, in.TenantID, in.FPID, in.Scheme, enc, mac, t.Last4, c.Status, nullable(t.Expires), now); err != nil {
				return 0, nil, err
			}
			s.Log.InfoContext(ctx, "card tokenised", "card_ref", ref, "scheme", in.Scheme, "tenant_id", in.TenantID)
			b, _ := json.Marshal(c)
			return http.StatusCreated, b, nil
		})
}

func problemBody(status int, code, detail string) (int, []byte, error) {
	b, _ := json.Marshal(map[string]any{"type": "https://errors.facepal.example/" + code, "title": code,
		"status": status, "detail": detail, "code": code})
	return status, b, nil
}

func nullable(s string) any {
	if s == "" {
		return nil
	}
	return s
}

type cardRow struct {
	Card
	fpid, schemeRefEnc string
}

func (s *Service) card(ctx context.Context, q interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}, ref string) (*cardRow, error) {
	var c cardRow
	var exp *string
	err := q.QueryRow(ctx, `SELECT card_ref, tenant_id, fpid, scheme, scheme_ref_enc, last4, status, token_expires
		FROM cards WHERE card_ref = $1`, ref).Scan(&c.CardRef, &c.TenantID, &c.fpid, &c.Scheme, &c.schemeRefEnc, &c.Last4, &c.Status, &exp)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if exp != nil {
		c.TokenExpires = *exp
	}
	return &c, err
}

var errCardNotFound = &Problem{404, "CARD_NOT_FOUND", "no such card for this bank"}

// GetCard answers only the card's own bank.
func (s *Service) GetCard(ctx context.Context, tenant, ref string) (Card, error) {
	if !cardRe.MatchString(ref) {
		return Card{}, errCardNotFound
	}
	c, err := s.card(ctx, s.DB, ref)
	if err != nil {
		return Card{}, err
	}
	if c == nil || c.TenantID != tenant {
		return Card{}, errCardNotFound
	}
	return c.Card, nil
}

// DeleteCard stops the card at once, then deletes the token at the scheme, now if it answers,
// else from the retry loop.
func (s *Service) DeleteCard(ctx context.Context, tenant, ref string) error {
	if _, err := s.GetCard(ctx, tenant, ref); err != nil {
		return err
	}
	now := s.Now()
	tag, err := s.DB.Exec(ctx, `UPDATE cards SET status = 'DELETED', scheme_delete_due = $2, updated_at = $2
		WHERE card_ref = $1 AND status <> 'DELETED'`, ref, now)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 1 {
		s.Log.InfoContext(ctx, "card deleted", "card_ref", ref, "tenant_id", tenant)
		s.deleteAtScheme(ctx, ref)
	}
	return nil
}

// deleteAtScheme makes one attempt; on failure the card stays due, with a backoff.
func (s *Service) deleteAtScheme(ctx context.Context, ref string) {
	c, err := s.card(ctx, s.DB, ref)
	if err != nil || c == nil {
		return
	}
	schemeRef, err := s.Cipher.Decrypt(ctx, c.schemeRefEnc, ref)
	if err == nil {
		err = s.Schemes[c.Scheme].Delete(ctx, schemeRef)
	}
	now := s.Now()
	if err == nil {
		_, _ = s.DB.Exec(ctx, `UPDATE cards SET scheme_delete_due = NULL, updated_at = $2 WHERE card_ref = $1`, ref, now)
		return
	}
	s.Log.WarnContext(ctx, "scheme deletion failed, will retry", "card_ref", ref, "error", redact(err))
	_, _ = s.DB.Exec(ctx, `UPDATE cards SET scheme_delete_tries = scheme_delete_tries + 1,
		scheme_delete_due = $2::timestamptz + make_interval(secs => LEAST(3600, 5 * power(2, LEAST(scheme_delete_tries, 10))))
		WHERE card_ref = $1`, ref, now)
}

// SchemeStatus applies a scheme's notification. A deleted card stays deleted; unknown tokens
// are ignored.
func (s *Service) SchemeStatus(ctx context.Context, scheme, schemeRef, status string) error {
	next := map[string]string{"ACTIVE": "ACTIVE", "SUSPENDED": "SUSPENDED", "DEACTIVATED": "DELETED"}[status]
	if next == "" {
		return &Problem{400, "INVALID_REQUEST", "status is ACTIVE, SUSPENDED or DEACTIVATED"}
	}
	mac, err := s.Cipher.MAC(ctx, scheme+":"+schemeRef)
	if err != nil {
		return err
	}
	var ref string
	err = s.DB.QueryRow(ctx, `UPDATE cards SET status = $2::text, updated_at = $3,
		scheme_delete_due = CASE WHEN $2::text = 'DELETED' THEN NULL ELSE scheme_delete_due END
		WHERE scheme_ref_mac = $1 AND status <> 'DELETED' RETURNING card_ref`, mac, next, s.Now()).Scan(&ref)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err == nil {
		s.Log.InfoContext(ctx, "card status from scheme", "card_ref", ref, "scheme", scheme, "status", next)
	}
	return err
}

// --- card instructions ---

// InstructionIn is token-v1 CardInstruction.
type InstructionIn struct {
	PaymentID     string `json:"payment_id"`
	EndToEndID    string `json:"end_to_end_id"`
	CardRef       string `json:"card_ref"`
	PayerTenantID string `json:"payer_tenant_id"`
	Merchant      struct {
		ID               string `json:"id"`
		Name             string `json:"name"`
		AcquirerTenantID string `json:"acquirer_tenant_id"`
		TerminalID       string `json:"terminal_id,omitempty"`
	} `json:"merchant"`
	Amount             string `json:"amount"`
	Currency           string `json:"currency"`
	OriginalEndToEndID string `json:"original_end_to_end_id,omitempty"`
}

// Answer is token-v1 CardAnswer.
type Answer struct {
	Status            string `json:"status"`
	ReasonCode        string `json:"reason_code,omitempty"`
	AuthorisationCode string `json:"authorisation_code,omitempty"`
}

type instruction struct {
	in                InstructionIn
	fingerprint       string
	status, reason    string
	authorisationCode string
	acquirerCalled    bool
}

func (i *instruction) answer() Answer {
	return Answer{Status: i.status, ReasonCode: i.reason, AuthorisationCode: i.authorisationCode}
}

func final(status string) bool {
	switch status {
	case "SENT", "CREDITED", "DECLINED", "REJECTED", "CANCELLED":
		return true
	}
	return false
}

var errBusy = &Problem{503, "INSTRUCTION_IN_PROGRESS", "another attempt is running; ask again with the same Idempotency-Key"}

func (s *Service) instruction(ctx context.Context, id string) (*instruction, error) {
	var i instruction
	var req string
	var reason, code *string
	err := s.DB.QueryRow(ctx, `SELECT request, fingerprint, status, reason_code, authorisation_code, acquirer_called
		FROM instructions WHERE payment_id = $1`, id).Scan(&req, &i.fingerprint, &i.status, &reason, &code, &i.acquirerCalled)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if reason != nil {
		i.reason = *reason
	}
	if code != nil {
		i.authorisationCode = *code
	}
	return &i, json.Unmarshal([]byte(req), &i.in)
}

// lease claims the instruction for one attempt, if it is in one of the given states.
func (s *Service) lease(ctx context.Context, id string, states ...string) (bool, error) {
	now := s.Now()
	tag, err := s.DB.Exec(ctx, `UPDATE instructions SET lease_until = $2 WHERE payment_id = $1 AND status = ANY($3)
		AND (lease_until IS NULL OR lease_until < $4)`, id, now.Add(s.Lease), states, now)
	return err == nil && tag.RowsAffected() == 1, err
}

// settle records an outcome and releases the lease. SENT is due to be reported as CREDITED.
func (s *Service) settle(ctx context.Context, id, status, reason, code string) (Answer, error) {
	now := s.Now()
	var due any
	if status == "SENT" {
		due = now
	}
	_, err := s.DB.Exec(ctx, `UPDATE instructions SET status = $2, reason_code = $3, authorisation_code = $4,
		lease_until = NULL, report_due = $5, updated_at = $6 WHERE payment_id = $1`,
		id, status, nullable(reason), nullable(code), due, now)
	s.Log.InfoContext(ctx, "card instruction", "payment_id", id, "status", status, "reason_code", reason)
	return Answer{Status: status, ReasonCode: reason, AuthorisationCode: code}, err
}

func (s *Service) release(ctx context.Context, id string, status string) {
	_, _ = s.DB.Exec(ctx, `UPDATE instructions SET status = $2, lease_until = NULL, updated_at = $3 WHERE payment_id = $1`, id, status, s.Now())
}

func (s *Service) validate(in InstructionIn) error {
	switch {
	case !payRe.MatchString(in.PaymentID), in.EndToEndID == "", len(in.EndToEndID) > 35, !cardRe.MatchString(in.CardRef),
		!tenantRe.MatchString(in.PayerTenantID), !tenantRe.MatchString(in.Merchant.AcquirerTenantID),
		in.Merchant.ID == "", len(in.Merchant.Name) > 70, in.Merchant.Name == "":
		return &Problem{400, "INVALID_REQUEST", "the instruction does not follow token-v1"}
	}
	if m, err := money.Parse(in.Amount, in.Currency); err != nil || m.Minor <= 0 {
		return &Problem{400, "INVALID_REQUEST", "amount and currency"}
	}
	return nil
}

// Instruct authorises a card payment through the merchant's acquirer. 200 DECLINED or 202 SENT
// (as Answer); a Problem 503 when nothing is known yet.
func (s *Service) Instruct(ctx context.Context, in InstructionIn) (Answer, error) {
	if err := s.validate(in); err != nil {
		return Answer{}, err
	}
	raw, _ := json.Marshal(in)
	fp := fingerprint(string(raw))
	status, reason := "PENDING", ""
	if in.OriginalEndToEndID != "" {
		status, reason = "DECLINED", "CARD_REFUND_NOT_SUPPORTED"
	}
	now := s.Now()
	if _, err := s.DB.Exec(ctx, `INSERT INTO instructions (payment_id, fingerprint, card_ref, tenant_id, acquirer_tenant_id,
		end_to_end_id, request, status, reason_code, created_at, updated_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$10)
		ON CONFLICT (payment_id) DO NOTHING`, in.PaymentID, fp, in.CardRef, in.PayerTenantID, in.Merchant.AcquirerTenantID,
		in.EndToEndID, string(raw), status, nullable(reason), now); err != nil {
		return Answer{}, err
	}
	i, err := s.instruction(ctx, in.PaymentID)
	if err != nil {
		return Answer{}, err
	}
	switch {
	case i.fingerprint != fp:
		return Answer{}, &Problem{409, "IDEMPOTENCY_CONFLICT", "another instruction for this payment"}
	case final(i.status):
		return i.answer(), nil
	case i.status == "CANCELLING":
		return Answer{}, errBusy
	}
	ok, err := s.lease(ctx, in.PaymentID, "PENDING", "UNKNOWN")
	if err != nil {
		return Answer{}, err
	}
	if !ok {
		return Answer{}, errBusy
	}
	return s.authorise(ctx, i)
}

// authorise runs one attempt under the lease.
func (s *Service) authorise(ctx context.Context, i *instruction) (Answer, error) {
	in, id := i.in, i.in.PaymentID
	base := s.AcquirerURL(in.Merchant.AcquirerTenantID)
	if base == "" {
		return s.settle(ctx, id, "DECLINED", "CARD_NOT_ACCEPTED", "")
	}
	if i.acquirerCalled { // an earlier attempt may have reached the acquirer: ask first
		a, err := s.Acquirer.Get(ctx, base, id)
		switch {
		case err == nil:
			return s.applyAuthorisation(ctx, id, a)
		case !errors.Is(err, errAcquirerUnknown):
			s.release(ctx, id, "UNKNOWN")
			return Answer{}, &Problem{503, "ACQUIRER_UNAVAILABLE", "ask with a status request"}
		}
	}
	c, err := s.card(ctx, s.DB, in.CardRef)
	if err != nil {
		s.release(ctx, id, i.status)
		return Answer{}, err
	}
	switch {
	case c == nil || c.TenantID != in.PayerTenantID:
		return s.settle(ctx, id, "DECLINED", "CARD_DECLINED:14", "")
	case c.Status == "DELETED":
		return s.settle(ctx, id, "DECLINED", "CARD_DELETED", "")
	case c.Status == "SUSPENDED":
		return s.settle(ctx, id, "DECLINED", "CARD_SUSPENDED", "")
	case c.TokenExpires != "" && c.TokenExpires < s.Now().UTC().Format("2006-01"):
		return s.settle(ctx, id, "DECLINED", "CARD_EXPIRED", "")
	}
	schemeRef, err := s.Cipher.Decrypt(ctx, c.schemeRefEnc, c.CardRef)
	if err != nil {
		s.release(ctx, id, i.status)
		return Answer{}, err
	}
	pt, err := s.Schemes[c.Scheme].Cryptogram(ctx, schemeRef, id)
	switch {
	case errors.Is(err, errTokenInactive):
		return s.settle(ctx, id, "DECLINED", "CARD_SUSPENDED", "")
	case errors.Is(err, errTokenUnknown):
		return s.settle(ctx, id, "DECLINED", "CARD_DELETED", "")
	case err != nil:
		s.release(ctx, id, i.status)
		return Answer{}, &Problem{503, "SCHEME_UNAVAILABLE", "nothing was sent to the acquirer; try again"}
	}
	if _, err := s.DB.Exec(ctx, `UPDATE instructions SET acquirer_called = true WHERE payment_id = $1`, id); err != nil {
		s.release(ctx, id, i.status)
		return Answer{}, err
	}
	a, err := s.Acquirer.Authorise(ctx, base, authorisationRequest{
		AuthorisationID: id,
		Merchant:        acquirerMerchant{ID: in.Merchant.ID, Name: in.Merchant.Name, TerminalID: in.Merchant.TerminalID},
		Amount:          in.Amount, Currency: in.Currency,
		PaymentToken: acquirerTokenJSON{Scheme: c.Scheme, Value: pt.Value, ExpiryMonth: pt.ExpiryMonth, ExpiryYear: pt.ExpiryYear,
			Cryptogram: pt.Cryptogram, ECI: pt.ECI},
	})
	if err != nil {
		s.release(ctx, id, "UNKNOWN")
		return Answer{}, &Problem{503, "ACQUIRER_UNAVAILABLE", "ask with a status request"}
	}
	return s.applyAuthorisation(ctx, id, a)
}

// applyAuthorisation records the acquirer's answer. (A status request reports a recorded
// decline as REJECTED: see inquiryAnswer.)
func (s *Service) applyAuthorisation(ctx context.Context, id string, a Authorisation) (Answer, error) {
	switch a.Status {
	case "APPROVED":
		return s.settle(ctx, id, "SENT", "", a.AuthorisationCode)
	case "DECLINED":
		return s.settle(ctx, id, "DECLINED", "CARD_DECLINED:"+a.ResponseCode, "")
	case "REVERSED":
		return s.settle(ctx, id, "CANCELLED", "", "")
	default:
		s.release(ctx, id, "UNKNOWN")
		return Answer{}, fmt.Errorf("acquirer: status %q", a.Status)
	}
}

var errInstructionNotFound = &Problem{404, "INSTRUCTION_NOT_FOUND", "no such card instruction"}

// StatusRequest answers the engine's inquiry: CREDITED or REJECTED when known, otherwise SENT
// (still unknown). It asks the acquirer when an earlier attempt may have reached it.
func (s *Service) StatusRequest(ctx context.Context, id string) (Answer, error) {
	i, err := s.instruction(ctx, id)
	if err != nil {
		return Answer{}, err
	}
	if i == nil {
		return Answer{}, errInstructionNotFound
	}
	if (i.status == "PENDING" || i.status == "UNKNOWN") && i.acquirerCalled {
		if ok, _ := s.lease(ctx, id, "PENDING", "UNKNOWN"); ok {
			a, err := s.Acquirer.Get(ctx, s.AcquirerURL(i.in.Merchant.AcquirerTenantID), id)
			if err == nil {
				if _, err := s.applyAuthorisation(ctx, id, a); err != nil {
					return Answer{}, err
				}
				if i, err = s.instruction(ctx, id); err != nil {
					return Answer{}, err
				}
			} else {
				s.release(ctx, id, i.status)
			}
		}
	}
	return inquiryAnswer(i), nil
}

func inquiryAnswer(i *instruction) Answer {
	switch i.status {
	case "SENT", "CREDITED":
		return Answer{Status: "CREDITED", AuthorisationCode: i.authorisationCode}
	case "DECLINED":
		return Answer{Status: "REJECTED", ReasonCode: i.reason}
	case "REJECTED", "CANCELLED":
		return i.answer()
	default:
		return Answer{Status: "SENT"}
	}
}

// Cancel reverses an authorisation whose outcome the engine does not know. CANCELLED only once
// the acquirer confirmed the reversal (or was never asked); otherwise the current outcome.
func (s *Service) Cancel(ctx context.Context, id string) (Answer, error) {
	i, err := s.instruction(ctx, id)
	if err != nil {
		return Answer{}, err
	}
	if i == nil {
		return Answer{}, errInstructionNotFound
	}
	if final(i.status) {
		if i.status == "SENT" {
			return Answer{Status: "CREDITED", AuthorisationCode: i.authorisationCode}, nil
		}
		return i.answer(), nil
	}
	ok, err := s.lease(ctx, id, "PENDING", "UNKNOWN", "CANCELLING")
	if err != nil {
		return Answer{}, err
	}
	if !ok {
		return Answer{}, errBusy
	}
	if !i.acquirerCalled {
		return s.settle(ctx, id, "CANCELLED", "", "")
	}
	// From here no attempt may authorise: Instruct refuses CANCELLING.
	if _, err := s.DB.Exec(ctx, `UPDATE instructions SET status = 'CANCELLING' WHERE payment_id = $1`, id); err != nil {
		return Answer{}, err
	}
	a, err := s.Acquirer.Reverse(ctx, s.AcquirerURL(i.in.Merchant.AcquirerTenantID), id)
	if err != nil || a.Status != "REVERSED" {
		s.release(ctx, id, "CANCELLING")
		return Answer{}, &Problem{503, "ACQUIRER_UNAVAILABLE", "the reversal is not confirmed; ask again"}
	}
	return s.settle(ctx, id, "CANCELLED", "", "")
}

// --- background work ---

// Run reports approved authorisations to the engine and retries scheme deletions until ctx
// ends.
func (s *Service) Run(ctx context.Context, every time.Duration) {
	t := time.NewTicker(every)
	defer t.Stop()
	for {
		s.Tick(ctx)
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// Tick does one round of each. Rows are claimed by pushing their due time forward first, so
// replicas do not work on the same row.
func (s *Service) Tick(ctx context.Context) {
	now := s.Now()
	rows, err := s.DB.Query(ctx, `UPDATE instructions SET report_due = $2 WHERE payment_id IN (
		SELECT payment_id FROM instructions WHERE report_due <= $1 ORDER BY report_due LIMIT 50 FOR UPDATE SKIP LOCKED)
		RETURNING payment_id, end_to_end_id, report_tries, tenant_id`, now, now.Add(time.Minute))
	type due struct {
		id, e2e, tenant string
		tries           int
	}
	var reports []due
	if err == nil {
		for rows.Next() {
			var d due
			if rows.Scan(&d.id, &d.e2e, &d.tries, &d.tenant) == nil {
				reports = append(reports, d)
			}
		}
		rows.Close()
	}
	for _, d := range reports {
		if err := s.report(ctx, d.id, d.e2e, d.tenant); err != nil {
			s.Log.WarnContext(ctx, "card result not delivered, will retry", "payment_id", d.id, "error", redact(err))
			_, _ = s.DB.Exec(ctx, `UPDATE instructions SET report_tries = report_tries + 1,
				report_due = $2::timestamptz + make_interval(secs => LEAST(300, 5 * power(2, LEAST(report_tries, 6))))
				WHERE payment_id = $1`, d.id, s.Now())
			continue
		}
		_, _ = s.DB.Exec(ctx, `UPDATE instructions SET status = 'CREDITED', report_due = NULL, updated_at = $2
			WHERE payment_id = $1 AND status = 'SENT'`, d.id, s.Now())
	}

	rows, err = s.DB.Query(ctx, `UPDATE cards SET scheme_delete_due = $2 WHERE card_ref IN (
		SELECT card_ref FROM cards WHERE scheme_delete_due <= $1 ORDER BY scheme_delete_due LIMIT 20 FOR UPDATE SKIP LOCKED)
		RETURNING card_ref`, now, now.Add(time.Minute))
	var refs []string
	if err == nil {
		for rows.Next() {
			var r string
			if rows.Scan(&r) == nil {
				refs = append(refs, r)
			}
		}
		rows.Close()
	}
	for _, r := range refs {
		s.deleteAtScheme(ctx, r)
	}
}

// report posts CREDITED to the engine's card results, keyed so a repeat is harmless.
func (s *Service) report(ctx context.Context, id, e2e, tenant string) error {
	target := s.Results(tenant)
	if target == "" {
		return fmt.Errorf("card results: no cell for the card's bank")
	}
	body, _ := json.Marshal(map[string]string{"payment_id": id, "end_to_end_id": e2e, "status": "CREDITED"})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", "crd-"+id)
	resp, err := s.ResultsHTTP.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("card results: status %d", resp.StatusCode)
	}
	return nil
}
