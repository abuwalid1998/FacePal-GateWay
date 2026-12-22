package main

import (
	"bytes"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
)

const tenantHeader = "X-FacePal-Tenant"

// Routes is token-v1. The network policy admits the FPID vault, the transaction engine and
// reconciliation to /internal/, and the scheme ingress (mutual TLS with the schemes' certificates) to /v1/schemes/.
func (s *Service) Routes() http.Handler {
	internal := http.NewServeMux()
	internal.HandleFunc("POST /internal/v1/cards", s.postCard)
	internal.HandleFunc("GET /internal/v1/cards/{cardRef}", s.getCard)
	internal.HandleFunc("DELETE /internal/v1/cards/{cardRef}", s.deleteCard)
	internal.HandleFunc("POST /internal/v1/card-instructions", s.postInstruction)
	internal.HandleFunc("POST /internal/v1/card-instructions/{paymentId}/status-requests", s.postStatusRequest)
	internal.HandleFunc("POST /internal/v1/card-instructions/{paymentId}/cancellations", s.postCancellation)
	internal.HandleFunc("GET /internal/v1/card-settlements/{date}", s.getCardSettlement)

	// Scheme notifications carry no Idempotency-Key: a status is set, not added (x-idempotent-by).
	root := http.NewServeMux()
	root.HandleFunc("POST /v1/schemes/mastercard/notifications", s.mdesNotification)
	root.HandleFunc("POST /v1/schemes/visa/notifications", s.vtsNotification)
	root.Handle("/internal/", httpkit.RequireIdempotencyKey(internal))
	return telemetry.Handler(httpkit.Trace(root), "token-service")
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
		httpkit.Problem(w, http.StatusServiceUnavailable, "TOKEN_SERVICE_UNAVAILABLE", "try again with the same Idempotency-Key")
	}
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	if err := httpkit.Decode(r, v); err != nil {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "body is not the expected JSON")
		return false
	}
	return true
}

func (s *Service) postCard(w http.ResponseWriter, r *http.Request) {
	var in TokeniseIn
	if !decode(w, r, &in) {
		return
	}
	status, body, err := s.Tokenise(r.Context(), r.Header.Get("Idempotency-Key"), in)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	if status >= 400 {
		w.Header().Set("Content-Type", "application/problem+json")
	} else {
		w.Header().Set("Content-Type", "application/json")
	}
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func (s *Service) getCard(w http.ResponseWriter, r *http.Request) {
	c, err := s.GetCard(r.Context(), r.Header.Get(tenantHeader), r.PathValue("cardRef"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, c)
}

func (s *Service) deleteCard(w http.ResponseWriter, r *http.Request) {
	if k := r.Header.Get("Idempotency-Key"); k == "" || len(k) > 255 {
		httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required")
		return
	}
	if err := s.DeleteCard(r.Context(), r.Header.Get(tenantHeader), r.PathValue("cardRef")); err != nil {
		s.fail(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Service) postInstruction(w http.ResponseWriter, r *http.Request) {
	var in InstructionIn
	if !decode(w, r, &in) {
		return
	}
	a, err := s.Instruct(r.Context(), in)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	status := http.StatusOK
	if a.Status == "SENT" {
		status = http.StatusAccepted
	}
	httpkit.JSON(w, status, a)
}

func (s *Service) postStatusRequest(w http.ResponseWriter, r *http.Request) {
	a, err := s.StatusRequest(r.Context(), r.PathValue("paymentId"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, a)
}

func (s *Service) postCancellation(w http.ResponseWriter, r *http.Request) {
	a, err := s.Cancel(r.Context(), r.PathValue("paymentId"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	httpkit.JSON(w, http.StatusOK, a)
}

// mdesNotification: Mastercard is authenticated by mutual TLS at the scheme ingress.
func (s *Service) mdesNotification(w http.ResponseWriter, r *http.Request) {
	var in struct {
		RequestID    string `json:"requestId"`
		ResponseHost string `json:"responseHost"`
		Tokens       []struct {
			Ref             string `json:"tokenUniqueReference"`
			Status          string `json:"status"`
			EventReasonCode string `json:"eventReasonCode"`
		} `json:"tokens"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.RequestID == "" || len(in.RequestID) > 64 || len(in.Tokens) == 0 || len(in.Tokens) > 100 {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "requestId and 1 to 100 tokens")
		return
	}
	for _, t := range in.Tokens {
		if err := s.SchemeStatus(r.Context(), "mastercard", t.Ref, t.Status); err != nil {
			s.fail(w, r, err)
			return
		}
	}
	s.Log.InfoContext(r.Context(), "mdes notification", "request_id", in.RequestID, "tokens", len(in.Tokens))
	httpkit.JSON(w, http.StatusOK, map[string]string{"responseId": in.RequestID})
}

// vtsNotification: Visa signs the body with x-pay-token and the shared secret.
func (s *Service) vtsNotification(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 64<<10))
	if err != nil {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "body")
		return
	}
	if schemeauth.VerifyXPayToken(s.VTSSecret, r.Header.Get("x-pay-token"), s.Now(), 5*time.Minute, r.URL.Path, r.URL.RawQuery, body) != nil {
		httpkit.Problem(w, http.StatusUnauthorized, "SIGNATURE_INVALID", "x-pay-token does not verify")
		return
	}
	var in struct {
		Ref         string `json:"vProvisionedTokenID"`
		EventType   string `json:"eventType"`
		TokenStatus string `json:"tokenStatus"`
		ReasonCode  string `json:"reasonCode"`
	}
	r.Body = io.NopCloser(bytes.NewReader(body))
	if !decode(w, r, &in) {
		return
	}
	if in.Ref == "" || in.EventType != "TOKEN_STATUS_UPDATED" {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "vProvisionedTokenID and eventType TOKEN_STATUS_UPDATED")
		return
	}
	if err := s.SchemeStatus(r.Context(), "visa", in.Ref, in.TokenStatus); err != nil {
		s.fail(w, r, err)
		return
	}
	w.WriteHeader(http.StatusOK)
}
