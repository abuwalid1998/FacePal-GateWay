package main

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
)

// Routes: the in-cell API (not in any contract the cell router serves; the network policy admits
// only the services that call it) and two gateway-v1 operations the router sends here
// (services/cell-router/owners.yaml).
func (s *Service) Routes(stream *Stream) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("PUT /internal/v1/endpoints/{id}", s.putEndpoint)
	mux.HandleFunc("PUT /internal/v1/push-targets/{device}", s.putPushTarget)
	mux.HandleFunc("POST /internal/v1/webhooks", s.postWebhook)
	mux.HandleFunc("POST /internal/v1/pushes", s.postPush)
	mux.HandleFunc("GET /internal/v1/deliveries/{id}", s.getDelivery)
	mux.HandleFunc("POST /v1/payments/{id}/merchant-notifications", s.resend) // gateway-v1 resendMerchantWebhook
	api := telemetry.Handler(httpkit.Chain(mux, httpkit.Trace, httpkit.RequireIdempotencyKey), "notifications")

	// The stream is long-lived: no telemetry wrapper buffering it, no idempotency (GET).
	root := http.NewServeMux()
	root.Handle("GET /v1/events/stream", httpkit.Chain(stream, httpkit.Trace)) // gateway-v1 streamEvents
	root.Handle("/", api)
	return root
}

func (s *Service) fail(w http.ResponseWriter, r *http.Request, err error) {
	var p *Problem
	switch {
	case errors.As(err, &p):
		httpkit.Problem(w, p.Status, p.Code, p.Detail)
	case errors.Is(err, errConflict):
		httpkit.Problem(w, http.StatusConflict, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
	default:
		s.Log.ErrorContext(r.Context(), "request failed", "error", redact(err))
		httpkit.Problem(w, http.StatusServiceUnavailable, "NOTIFICATIONS_UNAVAILABLE", "try again with the same Idempotency-Key")
	}
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 2*MaxBody)
	if err := httpkit.Decode(r, v); err != nil {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "body is not the expected JSON")
		return false
	}
	return true
}

func (s *Service) putEndpoint(w http.ResponseWriter, r *http.Request) {
	var in EndpointIn
	if !decode(w, r, &in) {
		return
	}
	v, err := s.PutEndpoint(r.Context(), r.PathValue("id"), in)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, v)
}

func (s *Service) putPushTarget(w http.ResponseWriter, r *http.Request) {
	var in PushTargetIn
	if !decode(w, r, &in) {
		return
	}
	if err := s.PutPushTarget(r.Context(), r.PathValue("device"), in); err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, map[string]string{"device_id": r.PathValue("device"), "platform": in.Platform})
}

func (s *Service) postWebhook(w http.ResponseWriter, r *http.Request) {
	var in WebhookIn
	if !decode(w, r, &in) {
		return
	}
	a, err := s.EnqueueWebhook(r.Context(), in)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusAccepted, a)
}

func (s *Service) postPush(w http.ResponseWriter, r *http.Request) {
	var in PushIn
	if !decode(w, r, &in) {
		return
	}
	a, err := s.EnqueuePush(r.Context(), in)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusAccepted, a)
}

func (s *Service) getDelivery(w http.ResponseWriter, r *http.Request) {
	v, err := s.Delivery(r.Context(), r.PathValue("id"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, v)
}

func (s *Service) resend(w http.ResponseWriter, r *http.Request) {
	tenant := r.Header.Get("X-FacePal-Tenant")
	if !tenantID.MatchString(tenant) {
		httpkit.Problem(w, http.StatusBadRequest, "TENANT_REQUIRED", "X-FacePal-Tenant is set by the cell router")
		return
	}
	status, body, err := s.Resend(r.Context(), tenant, r.PathValue("id"), r.Header.Get("Idempotency-Key"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

// Run sends due deliveries until ctx ends: pushes at once when one is queued, then every 100 ms
// (the phone should ring within two seconds); webhooks every 500 ms.
func (s *Service) Run(ctx context.Context) {
	push := time.NewTicker(100 * time.Millisecond)
	hooks := time.NewTicker(500 * time.Millisecond)
	defer push.Stop()
	defer hooks.Stop()
	tick := func(channel string, limit int) {
		for {
			n, err := s.Tick(ctx, channel, limit)
			if err != nil {
				s.Log.ErrorContext(ctx, "worker", "channel", channel, "error", redact(err))
				return
			}
			if n < limit {
				return
			}
		}
	}
	for {
		select {
		case <-ctx.Done():
			return
		case <-s.wakeup():
			tick(ChannelPush, 50)
		case <-push.C:
			tick(ChannelPush, 50)
		case <-hooks.C:
			tick(ChannelWebhook, 20)
		}
	}
}
