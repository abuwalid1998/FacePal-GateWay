// Package httpkit holds the HTTP conventions every FacePal Go service shares: W3C trace
// context, Idempotency-Key on writes, RFC 9457 problem details and JSON helpers.
package httpkit

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
)

var traceparentRe = regexp.MustCompile(`^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$`)

// NewTraceparent returns a fresh W3C traceparent.
func NewTraceparent() string {
	return "00-" + randHex(16) + "-" + randHex(8) + "-01"
}

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// Trace reads or creates the traceparent, puts the trace ID in the request context for
// logging, and echoes the header.
func Trace(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		tp := r.Header.Get("traceparent")
		if !traceparentRe.MatchString(tp) {
			tp = NewTraceparent()
			r.Header.Set("traceparent", tp)
		}
		w.Header().Set("traceparent", tp)
		ctx := logging.WithTrace(r.Context(), strings.Split(tp, "-")[1])
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

// RequireIdempotencyKey refuses POST, PUT and PATCH without an Idempotency-Key.
func RequireIdempotencyKey(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.Method {
		case http.MethodPost, http.MethodPut, http.MethodPatch:
			k := r.Header.Get("Idempotency-Key")
			if k == "" || len(k) > 255 {
				Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required")
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

// DefaultMaxBody is the largest request body a service reads (ASVS 12.1.1): a reconciliation
// part is 1 MiB, everything else is far smaller.
const DefaultMaxBody = 2 << 20

// Harden is the outermost middleware of every service port (stage W, W.4): it answers every
// request with X-Content-Type-Options: nosniff (ASVS 14.4.4), refuses a body whose Content-Length
// is over limit with 413 before any handler reads it, and cuts a body without a length off at
// limit (ASVS 12.1.1). Paths starting with one of streamed stream a file to disk under their own
// limit and are left to it.
func Harden(limit int64, streamed []string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("X-Content-Type-Options", "nosniff")
			for _, p := range streamed {
				if strings.HasPrefix(r.URL.Path, p) {
					next.ServeHTTP(w, r)
					return
				}
			}
			if r.ContentLength > limit {
				r.Close = true // the rest of the body is never read
				Problem(w, http.StatusRequestEntityTooLarge, "PAYLOAD_TOO_LARGE", "the request body is over the limit")
				return
			}
			r.Body = http.MaxBytesReader(w, r.Body, limit)
			next.ServeHTTP(w, r)
		})
	}
}

// BodyProblem answers a body that could not be read: 413 when it was over the limit, 400
// otherwise. The decoder's own message is not echoed.
func BodyProblem(w http.ResponseWriter, err error) {
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		Problem(w, http.StatusRequestEntityTooLarge, "PAYLOAD_TOO_LARGE", "the request body is over the limit")
		return
	}
	Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "the request body is not valid JSON for this operation")
}

// Problem writes an RFC 9457 problem with a FacePal error code.
func Problem(w http.ResponseWriter, status int, code, detail string) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"type":   "https://errors.facepal.example/" + strings.ToLower(strings.ReplaceAll(code, "_", "-")),
		"title":  code,
		"status": status,
		"detail": detail,
		"code":   code,
	})
}

// JSON writes v as JSON with status.
func JSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// Decode reads a JSON body into v, refusing unknown fields.
func Decode(r *http.Request, v any) error {
	dec := json.NewDecoder(http.MaxBytesReader(nil, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	return dec.Decode(v)
}

// Idempotency remembers the first response body for each key for ttl.
type Idempotency struct {
	mu      sync.Mutex
	ttl     time.Duration
	entries map[string]idemEntry
	now     func() time.Time
}

type idemEntry struct {
	fingerprint string
	status      int
	body        []byte
	at          time.Time
}

// NewIdempotency returns an in-memory store (cells use Redis).
func NewIdempotency(ttl time.Duration) *Idempotency {
	return &Idempotency{ttl: ttl, entries: map[string]idemEntry{}, now: time.Now}
}

// Do runs fn once per (scope, key); repeats return the stored status and body. A different
// fingerprint for the same key returns ok=false (conflict).
func (s *Idempotency) Do(scope, key, fingerprint string, fn func() (int, []byte)) (status int, body []byte, ok bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	id := scope + ":" + key
	if e, found := s.entries[id]; found && s.now().Sub(e.at) < s.ttl {
		if e.fingerprint != fingerprint {
			return 0, nil, false
		}
		return e.status, e.body, true
	}
	st, b := fn()
	s.entries[id] = idemEntry{fingerprint: fingerprint, status: st, body: b, at: s.now()}
	return st, b, true
}

// Chain applies middleware in order.
func Chain(h http.Handler, mw ...func(http.Handler) http.Handler) http.Handler {
	for i := len(mw) - 1; i >= 0; i-- {
		h = mw[i](h)
	}
	return h
}
