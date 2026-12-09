package webhook

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func newSecret(t *testing.T) string {
	t.Helper()
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	return "whsec_" + hex.EncodeToString(b) // generated per test, never committed
}

const body = `{"id":"wh_01JF8Q2M7Y3N","type":"merchant.credited","occurred_at":"2026-12-09T10:00:00Z",` +
	`"payment_id":"pay_01JF8Q2K9D4X7M5N3P2R6S8T0A","status":"CREDITED","amount":"57.50","currency":"JOD"}`

func TestVerify(t *testing.T) {
	secret := newSecret(t)
	now := time.Unix(1765000000, 0)
	good := Sign(secret, now, []byte(body))
	cases := []struct {
		name   string
		secret string
		header string
		body   string
		now    time.Time
		want   error
	}{
		{"valid", secret, good, body, now, nil},
		{"four minutes later", secret, good, body, now.Add(4 * time.Minute), nil},
		{"six minutes later", secret, good, body, now.Add(6 * time.Minute), ErrStale},
		{"from the future", secret, good, body, now.Add(-6 * time.Minute), ErrStale},
		{"other secret", newSecret(t), good, body, now, ErrMismatch},
		{"body changed", secret, good, strings.Replace(body, "57.50", "5750.00", 1), now, ErrMismatch},
		{"time changed", secret, strings.Replace(good, "t=1765000000", "t=1765000001", 1), body, now, ErrMismatch},
		{"empty", secret, "", body, now, ErrMalformed},
		{"unknown version", secret, strings.Replace(good, "v1=", "v0=", 1), body, now, ErrMalformed},
		{"short mac", secret, good[:len(good)-2], body, now, ErrMalformed},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if err := Verify(c.secret, c.header, []byte(c.body), c.now); !errors.Is(err, c.want) {
				t.Fatalf("got %v, want %v", err, c.want)
			}
		})
	}
}

func TestReceiverActsOnceAndRefusesForgeries(t *testing.T) {
	secret := newSecret(t)
	now := time.Unix(1765000000, 0)
	var got []Event
	fail := false
	rc := &Receiver{Secret: secret, Now: func() time.Time { return now }, Handle: func(e Event) error {
		if fail {
			return errors.New("database down")
		}
		got = append(got, e)
		return nil
	}}
	post := func(sig, b string) int {
		req := httptest.NewRequest(http.MethodPost, "/hooks", strings.NewReader(b))
		req.Header.Set(Header, sig)
		rec := httptest.NewRecorder()
		rc.ServeHTTP(rec, req)
		return rec.Code
	}

	fail = true
	if c := post(Sign(secret, now, []byte(body)), body); c != 500 {
		t.Fatalf("failed handling answered %d; FacePal must retry", c)
	}
	fail = false
	for i := 0; i < 3; i++ { // the retry and two duplicates
		if c := post(Sign(secret, now, []byte(body)), body); c != 200 {
			t.Fatalf("delivery %d answered %d", i, c)
		}
	}
	if len(got) != 1 || got[0].Amount != "57.50" || got[0].Type != "merchant.credited" {
		t.Fatalf("handled %+v", got)
	}
	if c := post(Sign(newSecret(t), now, []byte(body)), body); c != 401 {
		t.Fatalf("forgery answered %d", c)
	}
	if c := post(Sign(secret, now.Add(-10*time.Minute), []byte(body)), body); c != 401 {
		t.Fatalf("replay answered %d", c)
	}
	big := strings.Repeat("x", MaxBody+1)
	if c := post(Sign(secret, now, []byte(big)), big); c != 413 {
		t.Fatalf("oversized body answered %d", c)
	}
	if c := post(Sign(secret, now, []byte("[]")), "[]"); c != 400 {
		t.Fatalf("unreadable body answered %d", c)
	}

	now = now.Add(25 * time.Hour) // ids are forgotten after a day
	if c := post(Sign(secret, now, []byte(body)), body); c != 200 || len(got) != 2 {
		t.Fatalf("after a day: %d, %d events", c, len(got))
	}
}
