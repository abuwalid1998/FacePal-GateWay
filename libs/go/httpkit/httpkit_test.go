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
