// Package webhook checks and de-duplicates FacePal merchant webhooks (merchant-v1, ADR-0017).
//
// Every delivery carries
//
//	FacePal-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + raw body)>
//
// Check the signature on the raw bytes before parsing them, refuse signatures more than five
// minutes from your clock, and answer 2xx only once the event is safely stored. FacePal retries
// for about four hours, so the same event id can arrive more than once: act on it once.
package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"sync"
	"time"
)

// Header is the signature header name.
const Header = "FacePal-Signature"

// Tolerance is how far a signature's time may be from the receiver's clock.
const Tolerance = 5 * time.Minute

// MaxBody is the largest body the receiver reads; events are far smaller.
const MaxBody = 64 << 10

var format = regexp.MustCompile(`^t=([0-9]{1,12}),v1=([0-9a-f]{64})$`)

// Errors Verify returns. Tell the caller only "401"; the reason is for your own logs.
var (
	ErrMalformed = errors.New("signature header is malformed")
	ErrStale     = errors.New("signature is older than five minutes or in the future")
	ErrMismatch  = errors.New("signature does not match")
)

// Sign makes a signature header. FacePal signs; receivers use it only in tests.
func Sign(secret string, at time.Time, body []byte) string {
	t := at.Unix()
	return "t=" + strconv.FormatInt(t, 10) + ",v1=" + hex.EncodeToString(mac(secret, t, body))
}

// Verify checks header against the raw body. The comparison takes the same time whatever
// the bytes, so a forger learns nothing from timing.
func Verify(secret, header string, body []byte, now time.Time) error {
	m := format.FindStringSubmatch(header)
	if m == nil {
		return ErrMalformed
	}
	t, err := strconv.ParseInt(m[1], 10, 64)
	if err != nil {
		return ErrMalformed
	}
	if d := now.Sub(time.Unix(t, 0)); d > Tolerance || d < -Tolerance {
		return ErrStale
	}
	got, err := hex.DecodeString(m[2])
	if err != nil {
		return ErrMalformed
	}
	if !hmac.Equal(got, mac(secret, t, body)) {
		return ErrMismatch
	}
	return nil
}

func mac(secret string, t int64, body []byte) []byte {
	h := hmac.New(sha256.New, []byte(secret))
	h.Write([]byte(strconv.FormatInt(t, 10) + "."))
	h.Write(body)
	return h.Sum(nil)
}

// Event is a webhook body. Amounts are decimal strings: never parse them into floats.
type Event struct {
	ID             string `json:"id"`
	Type           string `json:"type"`
	OccurredAt     string `json:"occurred_at"`
	PaymentID      string `json:"payment_id"`
	RequestID      string `json:"request_id,omitempty"`
	OrderReference string `json:"order_reference,omitempty"`
	Status         string `json:"status"`
	Amount         string `json:"amount,omitempty"`
	Currency       string `json:"currency,omitempty"`
	EndToEndID     string `json:"end_to_end_id,omitempty"`
	RefundID       string `json:"refund_id,omitempty"`
}

// Receiver is an http.Handler for webhook deliveries.
//
// It keeps the ids it has seen in memory for Remember. A real receiver records them in its
// own database, in the same transaction as the effect of the event.
type Receiver struct {
	Secret   string
	Handle   func(Event) error // called once per event id; an error answers 500 so FacePal retries
	Now      func() time.Time  // defaults to time.Now
	Remember time.Duration     // defaults to 24 hours, longer than FacePal's last retry

	mu   sync.Mutex
	seen map[string]time.Time
}

func (rc *Receiver) now() time.Time {
	if rc.Now != nil {
		return rc.Now()
	}
	return time.Now()
}

func (rc *Receiver) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, MaxBody+1))
	if err != nil || len(body) > MaxBody {
		w.WriteHeader(http.StatusRequestEntityTooLarge)
		return
	}
	now := rc.now()
	if Verify(rc.Secret, r.Header.Get(Header), body, now) != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	var ev Event
	if err := json.Unmarshal(body, &ev); err != nil || ev.ID == "" {
		w.WriteHeader(http.StatusBadRequest) // signed but unreadable: retries will not help
		return
	}

	rc.mu.Lock()
	defer rc.mu.Unlock() // one event at a time keeps "act once" simple in this example
	rc.forget(now)
	if _, dup := rc.seen[ev.ID]; dup {
		w.WriteHeader(http.StatusOK)
		return
	}
	if rc.Handle != nil {
		if err := rc.Handle(ev); err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
	}
	rc.seen[ev.ID] = now
	w.WriteHeader(http.StatusOK)
}

func (rc *Receiver) forget(now time.Time) {
	if rc.seen == nil {
		rc.seen = map[string]time.Time{}
	}
	keep := rc.Remember
	if keep == 0 {
		keep = 24 * time.Hour
	}
	for id, at := range rc.seen {
		if now.Sub(at) > keep {
			delete(rc.seen, id)
		}
	}
}
