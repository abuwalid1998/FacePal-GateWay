package httpkit

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestWritesNeedIdempotencyKey(t *testing.T) {
	h := Chain(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) }), Trace, RequireIdempotencyKey)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("POST", "/x", nil))
	if rec.Code != 400 || !strings.Contains(rec.Body.String(), "IDEMPOTENCY_KEY_REQUIRED") {
		t.Fatalf("got %d %s", rec.Code, rec.Body.String())
	}
	if rec.Header().Get("Content-Type") != "application/problem+json" {
		t.Fatal("not a problem response")
	}
	req := httptest.NewRequest("POST", "/x", nil)
	req.Header.Set("Idempotency-Key", "k")
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 204 {
		t.Fatalf("got %d", rec.Code)
	}
}

func TestTraceparentEchoedOrCreated(t *testing.T) {
	h := Trace(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	tp := "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	req := httptest.NewRequest("GET", "/", nil)
	req.Header.Set("traceparent", tp)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Header().Get("traceparent") != tp {
		t.Fatal("not echoed")
	}
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if !traceparentRe.MatchString(rec.Header().Get("traceparent")) {
		t.Fatal("not created")
	}
}

func TestIdempotencyReturnsFirstResult(t *testing.T) {
	s := NewIdempotency(time.Hour)
	n := 0
	fn := func() (int, []byte) { n++; return 201, []byte{byte(n)} }
	_, b1, _ := s.Do("x", "k", "f", fn)
	_, b2, _ := s.Do("x", "k", "f", fn)
	if n != 1 || b1[0] != b2[0] {
		t.Fatal("ran twice")
	}
	if _, _, ok := s.Do("x", "k", "other", fn); ok {
		t.Fatal("conflict not detected")
	}
}

// ASVS 14.4.4: every answer, error or not, tells the browser not to guess the content type.
func TestASVS14_4_4HardenSaysNosniffOnEveryAnswer(t *testing.T) {
	h := Harden(1<<10, nil)(http.NotFoundHandler())
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("GET", "/missing", nil))
	if rec.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("headers %v", rec.Header())
	}
}

// ASVS 12.1.1: a body over the limit is refused from its Content-Length, before the handler
// runs, and a body with no length stops at the limit.
func TestASVS12_1_1HardenRefusesABodyOverTheLimit(t *testing.T) {
	ran := false
	h := Harden(1<<10, nil)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ran = true
		var v map[string]any
		if err := Decode(r, &v); err != nil {
			BodyProblem(w, err)
			return
		}
		w.WriteHeader(204)
	}))
	req := httptest.NewRequest("POST", "/x", strings.NewReader(`{}`))
	req.ContentLength = 64 << 20
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 413 || ran || !strings.Contains(rec.Body.String(), "PAYLOAD_TOO_LARGE") {
		t.Fatalf("announced 64 MiB: %d ran=%v %s", rec.Code, ran, rec.Body.String())
	}

	req = httptest.NewRequest("POST", "/x", strings.NewReader(`{"a":"`+strings.Repeat("a", 4<<10)+`"}`))
	req.ContentLength = -1 // chunked
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 413 {
		t.Fatalf("an unannounced 4 KiB body: %d %s", rec.Code, rec.Body.String())
	}

	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("POST", "/x", strings.NewReader(`{"a":1}`)))
	if rec.Code != 204 {
		t.Fatalf("a small body: %d %s", rec.Code, rec.Body.String())
	}
}

// Routes that stream a file to disk under their own limit are named and left alone.
func TestHardenLeavesStreamedRoutesToTheirOwnLimit(t *testing.T) {
	h := Harden(1<<10, []string{"/files/"})(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) }))
	req := httptest.NewRequest("PUT", "/files/a", strings.NewReader("x"))
	req.ContentLength = 64 << 20
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 204 || rec.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("%d %v", rec.Code, rec.Header())
	}
}
