package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
)

func newServer() *httptest.Server {
	s := &Server{log: logging.New(io.Discard, "test"), idem: httpkit.NewIdempotency(time.Hour)}
	s.ready.Store(true)
	return httptest.NewServer(s.Routes())
}

func TestHelloAndHealth(t *testing.T) {
	ts := newServer()
	defer ts.Close()
	for _, p := range []string{"/healthz", "/readyz", "/v1/hello"} {
		res, err := http.Get(ts.URL + p)
		if err != nil || res.StatusCode != 200 {
			t.Fatalf("%s: %v %v", p, err, res)
		}
	}
}

func TestEchoIsIdempotent(t *testing.T) {
	ts := newServer()
	defer ts.Close()
	var bodies []string
	for i := 0; i < 2; i++ {
		req, _ := http.NewRequest("POST", ts.URL+"/v1/echo", strings.NewReader(`{"message":"hi"}`))
		req.Header.Set("Idempotency-Key", "same")
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(res.Body)
		bodies = append(bodies, string(b))
	}
	if bodies[0] != bodies[1] || !strings.Contains(bodies[0], `"sequence":1`) {
		t.Fatalf("not idempotent: %v", bodies)
	}
}
