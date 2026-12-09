// Command go-service is the template every Go service starts from (`make new-service LANG=go`).
// It shows the shared conventions: masked JSON logs, trace context, Idempotency-Key on writes,
// RFC 9457 problems, OpenTelemetry traces and metrics, health and readiness on a separate
// management port, and graceful shutdown.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
)

const serviceName = "go-service"

// Server holds the service's state.
type Server struct {
	log   *slog.Logger
	idem  *httpkit.Idempotency
	seq   atomic.Int64
	ready atomic.Bool
}

// Management returns health and readiness on the management port, which only the cluster
// (kubelet, Prometheus) reaches.
func (s *Server) Management() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if !s.ready.Load() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	return mux
}

// Routes returns the service's API handler, traced with OpenTelemetry.
func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/hello", func(w http.ResponseWriter, r *http.Request) {
		httpkit.JSON(w, 200, map[string]string{"service": serviceName, "message": "hello from FacePal"})
	})
	mux.HandleFunc("POST /v1/echo", s.echo)
	return telemetry.Handler(httpkit.Chain(mux, httpkit.Trace, httpkit.RequireIdempotencyKey), serviceName)
}

func (s *Server) echo(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Message string `json:"message"`
	}
	if err := httpkit.Decode(r, &in); err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "body must be {\"message\": string}")
		return
	}
	status, body, ok := s.idem.Do("echo", r.Header.Get("Idempotency-Key"), in.Message, func() (int, []byte) {
		b, _ := json.Marshal(map[string]any{"message": in.Message, "sequence": s.seq.Add(1)})
		return 200, b
	})
	if !ok {
		httpkit.Problem(w, 409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
		return
	}
	s.log.InfoContext(r.Context(), "echo", "sequence", s.seq.Load())
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func main() {
	log := logging.New(os.Stdout, serviceName)
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	flush, err := telemetry.Setup(ctx, serviceName)
	if err != nil {
		log.Error("telemetry", "error", err.Error())
		os.Exit(1)
	}
	s := &Server{log: log, idem: httpkit.NewIdempotency(24 * time.Hour)}
	addr := ":" + envOr("PORT", "8080")
	srv := &http.Server{Addr: addr, Handler: s.Routes(), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + envOr("MANAGEMENT_PORT", "8081"), Handler: s.Management(), ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmt.ListenAndServe() }()
	go func() {
		s.ready.Store(true)
		log.Info("listening", "addr", addr)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Error("server failed", "error", err.Error())
			os.Exit(1)
		}
	}()
	<-ctx.Done()
	s.ready.Store(false)
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdown)
	_ = mgmt.Shutdown(shutdown)
	_ = flush(shutdown)
}

func envOr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
