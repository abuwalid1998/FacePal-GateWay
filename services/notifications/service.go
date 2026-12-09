package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

const (
	ChannelWebhook = "webhook"
	ChannelPush    = "push"

	TopicDLQ      = "facepal.notification_dlq.v1"
	TopicMerchant = "facepal.merchant.v1"
)

// WebhookBackoff is the wait after each failed attempt (ADR-0017): nine attempts over about
// four hours, then the delivery is FAILED and goes to the dead-letter topic.
var WebhookBackoff = []time.Duration{10 * time.Second, 30 * time.Second, time.Minute, 5 * time.Minute,
	15 * time.Minute, 30 * time.Minute, time.Hour, 2 * time.Hour}

// PushBackoff: a push is useful only while the cashier waits; after PushWindow the POS falls
// back to tap or QR (customer journey, "push notification not delivered"), so stop trying.
var PushBackoff = []time.Duration{time.Second, 2 * time.Second, 4 * time.Second}

const (
	PushWindow = 15 * time.Second
	Lease      = 30 * time.Second
	MaxBody    = 64 << 10
)

var (
	endpointID  = regexp.MustCompile(`^(merchant|bank):[A-Za-z0-9_-]{1,64}$`)
	tenantID    = regexp.MustCompile(`^[a-z0-9-]{1,32}$`)
	eventID     = regexp.MustCompile(`^[A-Za-z0-9_-]{1,80}$`)
	deviceID    = regexp.MustCompile(`^dev_[0-9A-HJKMNP-TV-Z]{26}$`)
	requestID   = regexp.MustCompile(`^rq_[0-9A-HJKMNP-TV-Z]{26}$`)
	paymentID   = regexp.MustCompile(`^pay_[0-9A-HJKMNP-TV-Z]{26}$`)
	secretForm  = regexp.MustCompile(`^whsec_[0-9a-f]{64}$`)
	bankEvent   = regexp.MustCompile(`^[a-z]+(\.[a-z_]+){1,3}$`)
	pushToken   = regexp.MustCompile(`^[A-Za-z0-9_:.\-]{8,1000}$`) // FCM tokens are ~160, APNs 64 hex
	amountShape = regexp.MustCompile(`\p{Nd}[\p{Nd}\s.,'’٫٬]*\p{Nd}`)
)

// MerchantWebhookTypes are the event types of merchant-v1's receivePaymentEvent.
var MerchantWebhookTypes = map[string]bool{
	"merchant.credited": true, "payment.final": true, "bank.rejected": true, "iburaq.rejected": true,
	"payment.blocked": true, "payment.expired": true, "payment.cancelled": true, "refund.created": true,
}

// Problem is an answer the API turns into RFC 9457.
type Problem struct {
	Status       int
	Code, Detail string
}

func (p *Problem) Error() string { return p.Code }

func problem(status int, code, detail string) *Problem { return &Problem{status, code, detail} }

// Service owns every message that leaves FacePal (stage N): webhooks, pushes, and the
// dashboard's live stream (Hub).
type Service struct {
	DB         *pgxpool.Pool
	Log        *slog.Logger
	Now        func() time.Time
	Cipher     crypto.Cipher
	Webhooks   WebhookSender
	Push       map[string]PushSender // "fcm", "apns"; a missing platform fails its pushes
	AllowLocal bool                  // webhook URLs on loopback and plain HTTP: local tests only

	wakeOnce sync.Once
	wake     chan struct{}
}

func (s *Service) wakeup() chan struct{} {
	s.wakeOnce.Do(func() { s.wake = make(chan struct{}, 1) })
	return s.wake
}

// Endpoint registration (N.2) --------------------------------------------------------------

type EndpointIn struct {
	TenantID string `json:"tenant_id"`
	URL      string `json:"url"`
	Secret   string `json:"secret"`
}

type EndpointView struct {
	ID       string `json:"id"`
	Kind     string `json:"kind"`
	TenantID string `json:"tenant_id"`
	URL      string `json:"url"`
}

// PutEndpoint creates or replaces an endpoint; a new secret takes effect for the next attempt.
func (s *Service) PutEndpoint(ctx context.Context, id string, in EndpointIn) (EndpointView, error) {
	if !endpointID.MatchString(id) || !tenantID.MatchString(in.TenantID) || !secretForm.MatchString(in.Secret) {
		return EndpointView{}, problem(400, "INVALID_REQUEST", "endpoint id, tenant_id or secret is malformed")
	}
	if err := checkURL(ctx, in.URL, s.AllowLocal); err != nil {
		return EndpointView{}, problem(400, "WEBHOOK_URL_INVALID", err.Error())
	}
	enc, err := s.Cipher.Encrypt(ctx, in.Secret, id)
	if err != nil {
		return EndpointView{}, problem(503, "VAULT_UNAVAILABLE", "try again")
	}
	kind, _, _ := strings.Cut(id, ":")
	now := s.Now()
	var tenant string
	err = s.DB.QueryRow(ctx, `INSERT INTO endpoints (id, kind, tenant_id, url, secret_enc, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $6, $6)
		ON CONFLICT (id) DO UPDATE SET url = EXCLUDED.url, secret_enc = EXCLUDED.secret_enc, updated_at = EXCLUDED.updated_at
		RETURNING tenant_id`, id, kind, in.TenantID, in.URL, enc, now).Scan(&tenant)
	if err != nil {
		return EndpointView{}, err
	}
	if tenant != in.TenantID {
		return EndpointView{}, problem(409, "ENDPOINT_OF_ANOTHER_BANK", "this endpoint belongs to another bank")
	}
	return EndpointView{id, kind, tenant, in.URL}, nil
}

// Push targets (N.1) -----------------------------------------------------------------------

type PushTargetIn struct {
	TenantID string `json:"tenant_id"`
	Platform string `json:"platform"`
	Token    string `json:"token"`
}

func (s *Service) PutPushTarget(ctx context.Context, device string, in PushTargetIn) error {
	if !deviceID.MatchString(device) || !tenantID.MatchString(in.TenantID) || !pushToken.MatchString(in.Token) ||
		(in.Platform != "fcm" && in.Platform != "apns") {
		return problem(400, "INVALID_REQUEST", "device, tenant_id, platform (fcm, apns) or token is malformed")
	}
	enc, err := s.Cipher.Encrypt(ctx, in.Token, "push:"+device)
	if err != nil {
		return problem(503, "VAULT_UNAVAILABLE", "try again")
	}
	var tenant string
	err = s.DB.QueryRow(ctx, `INSERT INTO push_targets (device_id, tenant_id, platform, token_enc, updated_at)
		VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (device_id) DO UPDATE SET platform = EXCLUDED.platform, token_enc = EXCLUDED.token_enc, updated_at = EXCLUDED.updated_at
		RETURNING tenant_id`, device, in.TenantID, in.Platform, enc, s.Now()).Scan(&tenant)
	if err != nil {
		return err
	}
	if tenant != in.TenantID {
		return problem(409, "DEVICE_OF_ANOTHER_BANK", "this device belongs to another bank")
	}
	return nil
}

// Enqueueing -------------------------------------------------------------------------------

type WebhookIn struct {
	ID        string          `json:"id"`
	Endpoint  string          `json:"endpoint"`
	Type      string          `json:"type"`
	PaymentID string          `json:"payment_id"`
	Body      json.RawMessage `json:"body"`
}

type PushIn struct {
	ID        string `json:"id"`
	DeviceID  string `json:"device_id"`
	RequestID string `json:"request_id"`
	Display   string `json:"display"`
}

type Accepted struct {
	DeliveryID string `json:"delivery_id"`
	Status     string `json:"status"`
}

// EnqueueWebhook accepts one event for one endpoint. The event ID makes it idempotent: the same
// event again returns the first delivery; another body under the same ID is a conflict.
func (s *Service) EnqueueWebhook(ctx context.Context, in WebhookIn) (Accepted, error) {
	if !eventID.MatchString(in.ID) || !endpointID.MatchString(in.Endpoint) || (in.PaymentID != "" && !paymentID.MatchString(in.PaymentID)) {
		return Accepted{}, problem(400, "INVALID_REQUEST", "id, endpoint or payment_id is malformed")
	}
	if strings.HasPrefix(in.Endpoint, "merchant:") && !MerchantWebhookTypes[in.Type] || !bankEvent.MatchString(in.Type) {
		return Accepted{}, problem(400, "INVALID_REQUEST", "unknown event type")
	}
	var head struct {
		ID   string `json:"id"`
		Type string `json:"type"`
	}
	var body bytes.Buffer
	if len(in.Body) > MaxBody || json.Compact(&body, in.Body) != nil || json.Unmarshal(in.Body, &head) != nil ||
		head.ID != in.ID || head.Type != in.Type {
		return Accepted{}, problem(400, "INVALID_REQUEST", "body must be the event object, with the same id and type")
	}
	var tenant string
	if err := s.DB.QueryRow(ctx, `SELECT tenant_id FROM endpoints WHERE id = $1`, in.Endpoint).Scan(&tenant); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return Accepted{}, problem(404, "ENDPOINT_UNKNOWN", "no endpoint registered under this id")
		}
		return Accepted{}, err
	}
	return s.enqueue(ctx, ChannelWebhook, in.ID, in.Endpoint, tenant, in.PaymentID, in.Type, body.String(), time.Time{})
}

// EnqueuePush accepts a wake-up for one device: the request ID and a line to show, nothing else.
func (s *Service) EnqueuePush(ctx context.Context, in PushIn) (Accepted, error) {
	if !eventID.MatchString(in.ID) || !deviceID.MatchString(in.DeviceID) || !requestID.MatchString(in.RequestID) {
		return Accepted{}, problem(400, "INVALID_REQUEST", "id, device_id or request_id is malformed")
	}
	if n := utf8.RuneCountInString(in.Display); n == 0 || n > 80 || !utf8.ValidString(in.Display) {
		return Accepted{}, problem(400, "INVALID_REQUEST", "display is 1 to 80 characters")
	}
	if amountShape.MatchString(in.Display) {
		return Accepted{}, problem(400, "DISPLAY_NOT_ALLOWED", "a push shows no amounts or numbers; the app fetches the request")
	}
	var tenant string
	if err := s.DB.QueryRow(ctx, `SELECT tenant_id FROM push_targets WHERE device_id = $1`, in.DeviceID).Scan(&tenant); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return Accepted{}, problem(404, "PUSH_TARGET_UNKNOWN", "the device has no push token")
		}
		return Accepted{}, err
	}
	body, _ := json.Marshal(PushMessage{RequestID: in.RequestID, Display: in.Display})
	a, err := s.enqueue(ctx, ChannelPush, in.ID, in.DeviceID, tenant, "", "payment_request", string(body), s.Now().Add(PushWindow))
	if err == nil {
		select {
		case s.wakeup() <- struct{}{}:
		default:
		}
	}
	return a, err
}

func (s *Service) enqueue(ctx context.Context, channel, event, target, tenant, payment, typ, body string, giveUp time.Time) (Accepted, error) {
	now := s.Now()
	id := NewID("dlv", now)
	var pay, until any
	if payment != "" {
		pay = payment
	}
	if !giveUp.IsZero() {
		until = giveUp
	}
	_, err := s.DB.Exec(ctx, `INSERT INTO deliveries (id, channel, event_id, target, tenant_id, payment_id, event_type, body,
		status, next_attempt_at, give_up_at, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, 'PENDING', $9, $10, $9, $9)`,
		id, channel, event, target, tenant, pay, typ, body, now, until)
	if err == nil {
		return Accepted{id, "PENDING"}, nil
	}
	if !isUniqueViolation(err) {
		return Accepted{}, err
	}
	var a Accepted
	var oldBody string
	if err := s.DB.QueryRow(ctx, `SELECT id, status, body FROM deliveries WHERE channel = $1 AND event_id = $2 AND target = $3
		AND resend_of IS NULL`, channel, event, target).Scan(&a.DeliveryID, &a.Status, &oldBody); err != nil {
		return Accepted{}, err
	}
	if oldBody != body {
		return Accepted{}, problem(409, "EVENT_CONFLICT", "this event id was accepted before with another body")
	}
	return a, nil
}

// Delivery (N.4) ---------------------------------------------------------------------------

type claimed struct {
	ID, Event, Target, Tenant, Type, Body string
	Payment                               *string
	Attempts                              int
	GiveUp                                *time.Time
}

// Tick claims due deliveries of one channel and sends them in parallel. A claim is a 30-second
// lease, so another replica picks the delivery up if this one dies mid-send.
func (s *Service) Tick(ctx context.Context, channel string, limit int) (int, error) {
	now := s.Now()
	rows, err := s.DB.Query(ctx, `UPDATE deliveries SET next_attempt_at = $3, updated_at = $1
		WHERE id IN (SELECT id FROM deliveries WHERE status = 'PENDING' AND channel = $2 AND next_attempt_at <= $1
		             ORDER BY next_attempt_at LIMIT $4 FOR UPDATE SKIP LOCKED)
		RETURNING id, event_id, target, tenant_id, payment_id, event_type, body, attempts, give_up_at`,
		now, channel, now.Add(Lease), limit)
	if err != nil {
		return 0, err
	}
	var due []claimed
	for rows.Next() {
		var c claimed
		if err := rows.Scan(&c.ID, &c.Event, &c.Target, &c.Tenant, &c.Payment, &c.Type, &c.Body, &c.Attempts, &c.GiveUp); err != nil {
			rows.Close()
			return 0, err
		}
		due = append(due, c)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	var wg sync.WaitGroup
	for _, c := range due {
		wg.Add(1)
		go func(c claimed) {
			defer wg.Done()
			var err error
			if channel == ChannelWebhook {
				err = s.sendWebhook(ctx, c)
			} else {
				err = s.sendPush(ctx, c)
			}
			if err != nil {
				s.Log.ErrorContext(ctx, "delivery not recorded", "delivery_id", c.ID, "error", redact(err))
			}
		}(c)
	}
	wg.Wait()
	return len(due), nil
}

func (s *Service) sendWebhook(ctx context.Context, c claimed) error {
	var url, enc string
	if err := s.DB.QueryRow(ctx, `SELECT url, secret_enc FROM endpoints WHERE id = $1`, c.Target).Scan(&url, &enc); err != nil {
		return s.record(ctx, c, 0, "ENDPOINT_GONE", false, true)
	}
	secret, err := s.Cipher.Decrypt(ctx, enc, c.Target)
	if err != nil {
		return s.retryLater(ctx, c, 0, "VAULT_UNAVAILABLE") // not the merchant's fault: no attempt counted
	}
	send, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	body := []byte(c.Body)
	status, err := s.Webhooks.Send(send, url, body, crypto.SignWebhook(secret, s.Now(), body))
	ok := err == nil && status/100 == 2
	reason := ""
	switch {
	case errors.Is(err, errBlockedAddress):
		reason = "ADDRESS_NOT_ALLOWED"
	case err != nil:
		reason = "NO_ANSWER"
	case !ok:
		reason = fmt.Sprintf("HTTP_%d", status)
	}
	last := c.Attempts+1 > len(WebhookBackoff)
	if ok || last {
		return s.record(ctx, c, status, reason, ok, true)
	}
	return s.record(ctx, c, status, reason, false, false)
}

func (s *Service) sendPush(ctx context.Context, c claimed) error {
	var platform, enc string
	err := s.DB.QueryRow(ctx, `SELECT platform, token_enc FROM push_targets WHERE device_id = $1`, c.Target).Scan(&platform, &enc)
	if err != nil {
		return s.record(ctx, c, 0, "PUSH_TARGET_GONE", false, true)
	}
	sender := s.Push[platform]
	if sender == nil {
		return s.record(ctx, c, 0, "PLATFORM_NOT_CONFIGURED", false, true)
	}
	token, err := s.Cipher.Decrypt(ctx, enc, "push:"+c.Target)
	if err != nil {
		return s.retryLater(ctx, c, 0, "VAULT_UNAVAILABLE")
	}
	var m PushMessage
	_ = json.Unmarshal([]byte(c.Body), &m)
	deadline := s.Now().Add(PushWindow)
	if c.GiveUp != nil {
		deadline = *c.GiveUp
	}
	send, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	outcome, status, err := sender.Push(send, token, m, deadline)
	switch outcome {
	case PushDelivered:
		return s.record(ctx, c, status, "", true, true)
	case PushUnregistered:
		if _, err := s.DB.Exec(ctx, `DELETE FROM push_targets WHERE device_id = $1`, c.Target); err != nil {
			return err
		}
		return s.record(ctx, c, status, "UNREGISTERED", false, true)
	case PushRejected:
		return s.record(ctx, c, status, "REJECTED "+redact(err), false, true)
	}
	wait := PushBackoff[min(c.Attempts, len(PushBackoff)-1)]
	if s.Now().Add(wait).After(deadline) {
		return s.record(ctx, c, status, "NO_ANSWER_IN_TIME", false, true)
	}
	return s.record(ctx, c, status, "RETRY "+redact(err), false, false)
}

// retryLater gives the lease back without counting an attempt (our own dependency failed).
func (s *Service) retryLater(ctx context.Context, c claimed, status int, reason string) error {
	_, err := s.DB.Exec(ctx, `UPDATE deliveries SET next_attempt_at = $2, last_error = $3, updated_at = $4
		WHERE id = $1 AND status = 'PENDING' AND attempts = $5`, c.ID, s.Now().Add(5*time.Second), reason, s.Now(), c.Attempts)
	return err
}

// record applies the outcome of one attempt. A final failure writes the dead-letter event, and
// every final outcome for a merchant writes MERCHANT_NOTIFIED, in the same transaction.
func (s *Service) record(ctx context.Context, c claimed, status int, reason string, delivered, final bool) error {
	now := s.Now()
	attempts := c.Attempts + 1
	newStatus, next := "PENDING", any(nil)
	switch {
	case delivered:
		newStatus = "DELIVERED"
	case final:
		newStatus = "FAILED"
	default:
		if c.GiveUp == nil {
			next = now.Add(WebhookBackoff[min(c.Attempts, len(WebhookBackoff)-1)])
		} else {
			next = now.Add(PushBackoff[min(c.Attempts, len(PushBackoff)-1)])
		}
	}
	var st, rs any
	if status != 0 {
		st = status
	}
	if reason != "" {
		rs = reason
	}
	channel := ChannelWebhook
	if c.GiveUp != nil {
		channel = ChannelPush
	}
	return pgx.BeginFunc(ctx, s.DB, func(tx pgx.Tx) error {
		tag, err := tx.Exec(ctx, `UPDATE deliveries SET status = $2, attempts = $3, last_status = $4, last_error = $5,
			next_attempt_at = $6, updated_at = $7 WHERE id = $1 AND status = 'PENDING' AND attempts = $8`,
			c.ID, newStatus, attempts, st, rs, next, now, c.Attempts)
		if err != nil || tag.RowsAffected() == 0 {
			return err // another replica recorded this attempt already
		}
		if newStatus == "FAILED" {
			if err := s.deadLetter(ctx, tx, c, channel, attempts, status, reason, now); err != nil {
				return err
			}
		}
		if newStatus != "PENDING" && strings.HasPrefix(c.Target, "merchant:") {
			if err := s.merchantNotified(ctx, tx, c, attempts, delivered, now); err != nil {
				return err
			}
		}
		if newStatus != "PENDING" {
			s.Log.InfoContext(ctx, "delivery ended", "delivery_id", c.ID, "channel", channel, "status", newStatus, "attempts", attempts)
		}
		return nil
	})
}

func (s *Service) deadLetter(ctx context.Context, tx pgx.Tx, c claimed, channel string, attempts, status int, reason string, now time.Time) error {
	typ := "WEBHOOK_FAILED"
	if channel == ChannelPush {
		typ = "PUSH_FAILED"
	}
	var st, rs any
	if status != 0 {
		st = status
	}
	if reason != "" {
		rs = reason
	}
	payload, _ := json.Marshal(map[string]any{
		"id": NewID("evt", now), "occurred_at": now.UnixMilli(), "tenant_id": c.Tenant, "traceparent": nil,
		"type": typ, "delivery_id": c.ID, "channel": channel, "target": c.Target, "event_id": c.Event,
		"event_type": c.Type, "payment_id": c.Payment, "attempts": attempts, "last_status": st, "last_error": rs,
	})
	return outbox(ctx, tx, TopicDLQ, c.Tenant, c.Target, typ, payload, now)
}

func (s *Service) merchantNotified(ctx context.Context, tx pgx.Tx, c claimed, attempts int, delivered bool, now time.Time) error {
	var station any
	if delivered {
		station = "merchant"
	}
	payload, _ := json.Marshal(map[string]any{
		"id": NewID("evt", now), "occurred_at": now.UnixMilli(), "tenant_id": c.Tenant, "traceparent": nil,
		"type": "MERCHANT_NOTIFIED", "payment_id": c.Payment, "end_to_end_id": nil, "station": station,
		"duration_ms": nil, "amount": nil, "currency": nil,
		"merchant_id": strings.TrimPrefix(c.Target, "merchant:"), "webhook_attempts": attempts,
	})
	agg := strings.TrimPrefix(c.Target, "merchant:")
	return outbox(ctx, tx, TopicMerchant, c.Tenant, agg, "MERCHANT_NOTIFIED", payload, now)
}

// Records and resends ----------------------------------------------------------------------

type DeliveryView struct {
	ID         string  `json:"id"`
	Channel    string  `json:"channel"`
	EventID    string  `json:"event_id"`
	EventType  string  `json:"event_type"`
	Target     string  `json:"target"`
	PaymentID  *string `json:"payment_id,omitempty"`
	Status     string  `json:"status"`
	Attempts   int     `json:"attempts"`
	LastStatus *int    `json:"last_status,omitempty"`
	LastError  *string `json:"last_error,omitempty"`
	ResendOf   *string `json:"resend_of,omitempty"`
	CreatedAt  string  `json:"created_at"`
	UpdatedAt  string  `json:"updated_at"`
}

// Delivery returns a delivery record without its body.
func (s *Service) Delivery(ctx context.Context, id string) (DeliveryView, error) {
	var v DeliveryView
	var created, updated time.Time
	err := s.DB.QueryRow(ctx, `SELECT id, channel, event_id, event_type, target, payment_id, status, attempts, last_status,
		last_error, resend_of, created_at, updated_at FROM deliveries WHERE id = $1`, id).Scan(&v.ID, &v.Channel, &v.EventID,
		&v.EventType, &v.Target, &v.PaymentID, &v.Status, &v.Attempts, &v.LastStatus, &v.LastError, &v.ResendOf, &created, &updated)
	if errors.Is(err, pgx.ErrNoRows) {
		return v, problem(404, "DELIVERY_NOT_FOUND", "no such delivery")
	}
	v.CreatedAt, v.UpdatedAt = created.UTC().Format(time.RFC3339Nano), updated.UTC().Format(time.RFC3339Nano)
	return v, err
}

// Notification is gateway-v1's view of a merchant webhook.
type Notification struct {
	ID        string `json:"id"`
	PaymentID string `json:"payment_id"`
	Delivered bool   `json:"delivered"`
	Attempts  int    `json:"attempts"`
}

// Resend queues the payment's latest merchant webhook again (gateway-v1 resendMerchantWebhook):
// same event ID and bytes, so a merchant that already has it ignores the copy.
func (s *Service) Resend(ctx context.Context, tenant, payment, key string) (int, []byte, error) {
	if !paymentID.MatchString(payment) {
		return 0, nil, problem(404, "NOTIFICATION_NOT_FOUND", "no merchant webhook for this payment")
	}
	return idempotent(ctx, s.DB, "resend", key, tenant, payment, s.Now(), func(tx pgx.Tx) (int, []byte, error) {
		var orig, event, target, typ, body string
		err := tx.QueryRow(ctx, `SELECT id, event_id, target, event_type, body FROM deliveries
			WHERE channel = 'webhook' AND payment_id = $1 AND tenant_id = $2 AND target LIKE 'merchant:%' AND resend_of IS NULL
			ORDER BY created_at DESC, id DESC LIMIT 1`, payment, tenant).Scan(&orig, &event, &target, &typ, &body)
		if errors.Is(err, pgx.ErrNoRows) {
			return 0, nil, problem(404, "NOTIFICATION_NOT_FOUND", "no merchant webhook for this payment")
		}
		if err != nil {
			return 0, nil, err
		}
		var pending bool
		if err := tx.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM deliveries WHERE channel = 'webhook' AND event_id = $1
			AND target = $2 AND status = 'PENDING')`, event, target).Scan(&pending); err != nil {
			return 0, nil, err
		}
		if pending {
			return 0, nil, problem(409, "DELIVERY_IN_PROGRESS", "this webhook is still being delivered")
		}
		now := s.Now()
		id := NewID("dlv", now)
		if _, err := tx.Exec(ctx, `INSERT INTO deliveries (id, channel, event_id, target, tenant_id, payment_id, event_type, body,
			status, resend_of, next_attempt_at, created_at, updated_at)
			VALUES ($1, 'webhook', $2, $3, $4, $5, $6, $7, 'PENDING', $8, $9, $9, $9)`,
			id, event, target, tenant, payment, typ, body, orig, now); err != nil {
			return 0, nil, err
		}
		out, _ := json.Marshal(Notification{ID: id, PaymentID: payment})
		return 200, out, nil
	})
}
