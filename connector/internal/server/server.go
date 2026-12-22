// Package server is the connector's HTTP side (design 4.10, ADR-0019):
//
//   - the instruction API, over mutual TLS, for FacePal's engine only: verify, refuse replays,
//     hand to the adapter, answer with the bank's answer;
//   - the local API, on the bank's network: the orchestrator's results, and the bank app back
//     end's enrolments, revocations and switch-offs, forwarded to FacePal;
//   - the forwarder, which delivers results to FacePal until it has them;
//   - reconciliation files, iBURAQ's and the bank's, forwarded in parts once a day (ADR-0035).
package server

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
	"github.com/abuwalid1998/facepal-gateway/connector/adapter/rest"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/store"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/verify"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

type Server struct {
	Verifier *verify.Verifier
	Store    *store.Store
	Adapter  adapter.Adapter
	// Gateway reaches FacePal over mutual TLS with the HSM key; GatewayURL is its base.
	Gateway    *http.Client
	GatewayURL string
	Log        *slog.Logger
	Now        func() time.Time
	// FacePalClients are the client certificate common names allowed to send instructions.
	// Empty only in tests that call the handler without TLS.
	FacePalClients map[string]bool
	// ReplayKeep is how long a jti is kept after it expired (default 10 minutes).
	ReplayKeep time.Duration
	// Recon forwards reconciliation files (ADR-0035); off without a BIC.
	Recon ReconSettings
}

var (
	paymentID = regexp.MustCompile(`^(pay|rf)_[0-9A-HJKMNP-TV-Z]{26}$`)
	deviceID  = regexp.MustCompile(`^dev_[0-9A-HJKMNP-TV-Z]{26}$`)
	fpidForm  = regexp.MustCompile(`^fp_[0-9A-HJKMNP-TV-Z]{26}$`)
	cardForm  = regexp.MustCompile(`^ctr_[0-9A-HJKMNP-TV-Z]{26}$`)
	e2eForm   = regexp.MustCompile(`^[A-Za-z0-9]{1,35}$`)
	reason    = regexp.MustCompile(`^[A-Za-z0-9_]{1,35}$`)
	// The same rule as contracts/contracts_test.go: no field for face data or card numbers.
	forbidden = regexp.MustCompile(`(?i)^(face_?image|face_?template|template|selfie|embedding|photo|image|card_?number|pan|cvv|cvc|expiry_?date)$`)
)

// Instruction API --------------------------------------------------------------------------

func (s *Server) InstructionRoutes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/instructions", s.instruction)
	mux.HandleFunc("POST /v1/messages", s.messages)
	mux.HandleFunc("GET /healthz", s.health)
	return httpkit.Chain(mux, httpkit.Trace)
}

// health is connector-v1 getHealth for FacePal's heartbeat (ADR-0029), over the same mutual TLS as
// the instructions, so a bank opens no second way in.
func (s *Server) health(w http.ResponseWriter, r *http.Request) {
	if s.fromFacePal(w, r) {
		w.WriteHeader(http.StatusOK)
	}
}

// fromFacePal is false, and answered, when the caller's certificate is not FacePal's engine.
func (s *Server) fromFacePal(w http.ResponseWriter, r *http.Request) bool {
	if len(s.FacePalClients) == 0 {
		return true
	}
	if r.TLS == nil || len(r.TLS.VerifiedChains) == 0 || !s.FacePalClients[r.TLS.VerifiedChains[0][0].Subject.CommonName] {
		httpkit.Problem(w, http.StatusForbidden, "CLIENT_NOT_ALLOWED", "instructions come from FacePal's engine only")
		return false
	}
	return true
}

// accept verifies the signed request and spends its jti; false when it has answered the refusal.
// Each path takes its own acts, so a request for messages can never be sent where money moves.
func (s *Server) accept(w http.ResponseWriter, r *http.Request, forMessages bool) (claims verify.Claims, ok bool) {
	ctx := r.Context()
	if !s.fromFacePal(w, r) {
		return claims, false
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 8193))
	if err != nil || len(raw) > 8192 {
		httpkit.Problem(w, http.StatusRequestEntityTooLarge, "INSTRUCTION_INVALID", "at most 8 KiB")
		return claims, false
	}
	claims, err = s.Verifier.Verify(ctx, strings.TrimSpace(string(raw)))
	switch {
	case errors.Is(err, verify.ErrKeysUnavailable):
		s.Log.WarnContext(ctx, "FacePal's keys unavailable", "error", err.Error())
		httpkit.Problem(w, http.StatusServiceUnavailable, "KEYS_UNAVAILABLE", "try again")
		return claims, false
	case err == nil && (claims.Action == "messages") != forMessages:
		err = fmt.Errorf("%w: act %s is not for this path", verify.ErrInvalid, claims.Action)
		fallthrough
	case err != nil:
		s.Log.WarnContext(ctx, "instruction refused", "reason", err.Error())
		httpkit.Problem(w, http.StatusUnauthorized, "INSTRUCTION_INVALID", "not a valid FacePal instruction for this bank")
		return claims, false
	}
	// The header repeats the signed key so every write carries one (contracts/connector); only the
	// signed copy counts, and a mismatch is refused before the jti is spent.
	if r.Header.Get("Idempotency-Key") != claims.IdempotencyKey {
		httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_MISMATCH", "Idempotency-Key must equal the instruction's idempotency_key")
		return claims, false
	}
	if err := s.Store.Accept(ctx, claims.ID, time.Unix(claims.Expires, 0)); errors.Is(err, store.ErrReplay) {
		s.Log.WarnContext(ctx, "replayed instruction refused", "payment_id", claims.PaymentID, "act", claims.Action)
		httpkit.Problem(w, http.StatusConflict, "INSTRUCTION_REPLAYED", "each instruction is accepted once")
		return claims, false
	} else if err != nil {
		s.Log.ErrorContext(ctx, "replay cache", "error", err.Error())
		httpkit.Problem(w, http.StatusServiceUnavailable, "CONNECTOR_UNAVAILABLE", "try again")
		return claims, false
	}
	return claims, true
}

func (s *Server) instruction(w http.ResponseWriter, r *http.Request) {
	claims, ok := s.accept(w, r, false)
	if !ok {
		return
	}
	ctx := r.Context()
	actx := rest.WithTraceparent(ctx, r.Header.Get("traceparent"))
	var ans adapter.Answer
	var err error
	switch claims.Action {
	case "instruct":
		ans, err = s.Adapter.Instruct(actx, claims.Instruction())
	case "inquire":
		ans, err = s.Adapter.Inquire(actx, claims.PaymentID, claims.IdempotencyKey)
	case "cancel":
		ans, err = s.Adapter.Cancel(actx, claims.PaymentID, claims.IdempotencyKey)
	case "recall": // ADR-0047: an orchestrator that cannot recall says so; FacePal shows the reason
		if rc, ok := s.Adapter.(adapter.Recaller); ok {
			ans, err = rc.Recall(actx, claims.PaymentID, claims.OriginalEndToEndID, claims.ReasonCode, claims.IdempotencyKey)
		} else {
			ans = adapter.Answer{Status: "DECLINED", ReasonCode: "NARR"}
		}
	}
	if err != nil {
		s.bankError(ctx, w, claims.PaymentID, claims.Action, err)
		return
	}
	s.Log.InfoContext(ctx, "instruction answered", "payment_id", claims.PaymentID, "act", claims.Action, "status", ans.Status)
	httpkit.JSON(w, http.StatusOK, ans)
}

// messages answers a payment's ISO 20022 messages as the bank keeps them (TX-05, ADR-0075). They
// name accounts and people: they are passed on and never logged or stored here.
func (s *Server) messages(w http.ResponseWriter, r *http.Request) {
	claims, ok := s.accept(w, r, true)
	if !ok {
		return
	}
	ctx, paymentID := r.Context(), claims.PaymentID
	mt, ok := s.Adapter.(adapter.Messages)
	if !ok {
		httpkit.Problem(w, http.StatusNotImplemented, "MESSAGES_NOT_OFFERED", "the bank's orchestrator does not list its messages")
		return
	}
	list, err := mt.Messages(rest.WithTraceparent(ctx, r.Header.Get("traceparent")), paymentID)
	if err != nil {
		s.bankError(ctx, w, paymentID, "messages", err)
		return
	}
	if list == nil {
		list = []adapter.Message{}
	}
	s.Log.InfoContext(ctx, "messages listed", "payment_id", paymentID, "count", len(list))
	httpkit.JSON(w, http.StatusOK, map[string]any{"messages": list})
}

func (s *Server) bankError(ctx context.Context, w http.ResponseWriter, paymentID, act string, err error) {
	switch {
	case errors.Is(err, adapter.ErrUnknownInstruction):
		httpkit.Problem(w, http.StatusNotFound, "UNKNOWN_INSTRUCTION", "the bank has never seen this payment")
	case errors.Is(err, adapter.ErrRefused):
		s.Log.ErrorContext(ctx, "orchestrator refused", "payment_id", paymentID, "act", act, "error", err.Error())
		httpkit.Problem(w, http.StatusBadGateway, "ORCHESTRATOR_REFUSED", "the bank refused the request")
	default:
		s.Log.WarnContext(ctx, "orchestrator unavailable", "payment_id", paymentID, "act", act, "error", err.Error())
		httpkit.Problem(w, http.StatusServiceUnavailable, "ORCHESTRATOR_UNAVAILABLE", "nothing is known; ask again")
	}
}

// Local API --------------------------------------------------------------------------------

func (s *Server) LocalRoutes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /local/v1/results", s.result)
	mux.HandleFunc("POST /local/v1/reconciliation-files", s.reconciliationFile)
	mux.HandleFunc("POST /local/v1/enrolments", func(w http.ResponseWriter, r *http.Request) {
		s.forward(w, r, http.MethodPost, "/v1/enrolments", true)
	})
	mux.HandleFunc("POST /local/v1/devices/{id}/revocations", func(w http.ResponseWriter, r *http.Request) {
		if !deviceID.MatchString(r.PathValue("id")) {
			httpkit.Problem(w, http.StatusNotFound, "DEVICE_NOT_FOUND", "")
			return
		}
		s.forward(w, r, http.MethodPost, "/v1/devices/"+r.PathValue("id")+"/revocations", true)
	})
	mux.HandleFunc("DELETE /local/v1/fpids/{fpid}", func(w http.ResponseWriter, r *http.Request) {
		if !fpidForm.MatchString(r.PathValue("fpid")) {
			httpkit.Problem(w, http.StatusNotFound, "FPID_NOT_FOUND", "")
			return
		}
		s.forward(w, r, http.MethodDelete, "/v1/fpids/"+r.PathValue("fpid"), false)
	})
	// Cards (ADR-0025): the bank, as issuer, sends the scheme's push-provisioning payload, never
	// a card number.
	mux.HandleFunc("POST /local/v1/fpids/{fpid}/cards", func(w http.ResponseWriter, r *http.Request) {
		if !fpidForm.MatchString(r.PathValue("fpid")) {
			httpkit.Problem(w, http.StatusNotFound, "FPID_NOT_FOUND", "")
			return
		}
		s.forward(w, r, http.MethodPost, "/v1/fpids/"+r.PathValue("fpid")+"/cards", true)
	})
	mux.HandleFunc("DELETE /local/v1/fpids/{fpid}/cards/{cardRef}", func(w http.ResponseWriter, r *http.Request) {
		if !fpidForm.MatchString(r.PathValue("fpid")) || !cardForm.MatchString(r.PathValue("cardRef")) {
			httpkit.Problem(w, http.StatusNotFound, "CARD_NOT_FOUND", "")
			return
		}
		if k := r.Header.Get("Idempotency-Key"); k == "" || len(k) > 255 {
			httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
			return
		}
		s.forward(w, r, http.MethodDelete, "/v1/fpids/"+r.PathValue("fpid")+"/cards/"+r.PathValue("cardRef"), false)
	})
	return httpkit.Chain(mux, httpkit.Trace)
}

// result takes the orchestrator's final word on a transfer and queues it for FacePal; the
// orchestrator may repeat it, which changes nothing.
func (s *Server) result(w http.ResponseWriter, r *http.Request) {
	if k := r.Header.Get("Idempotency-Key"); k == "" || len(k) > 255 {
		httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
		return
	}
	var res adapter.Result
	dec := json.NewDecoder(io.LimitReader(r.Body, 16<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&res); err != nil || !paymentID.MatchString(res.PaymentID) ||
		(res.Status != "CREDITED" && res.Status != "REJECTED") ||
		(res.EndToEndID != "" && !e2eForm.MatchString(res.EndToEndID)) || (res.ReasonCode != "" && !reason.MatchString(res.ReasonCode)) {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_RESULT", "payment_id, status CREDITED or REJECTED, end_to_end_id, reason_code")
		return
	}
	body, _ := json.Marshal(res)
	if err := s.Store.AddResult(r.Context(), res.PaymentID+":"+res.Status, string(body)); err != nil {
		s.Log.ErrorContext(r.Context(), "result not stored", "error", err.Error())
		httpkit.Problem(w, http.StatusServiceUnavailable, "CONNECTOR_UNAVAILABLE", "report it again")
		return
	}
	s.Log.InfoContext(r.Context(), "bank result queued", "payment_id", res.PaymentID, "status", res.Status)
	w.WriteHeader(http.StatusAccepted)
}

// forward sends an enrolment, revocation or switch-off to FacePal and returns FacePal's answer.
func (s *Server) forward(w http.ResponseWriter, r *http.Request, method, path string, withBody bool) {
	ctx := r.Context()
	key := r.Header.Get("Idempotency-Key")
	if method != http.MethodDelete && (key == "" || len(key) > 255) {
		httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
		return
	}
	var body io.Reader
	if withBody {
		raw, err := io.ReadAll(io.LimitReader(r.Body, 64<<10+1))
		if err != nil || len(raw) > 64<<10 {
			httpkit.Problem(w, http.StatusRequestEntityTooLarge, "INVALID_REQUEST", "at most 64 KiB")
			return
		}
		var doc any
		if json.Unmarshal(raw, &doc) != nil {
			httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "not JSON")
			return
		}
		if name := forbiddenField(doc); name != "" {
			s.Log.WarnContext(ctx, "forbidden field refused", "path", path)
			httpkit.Problem(w, http.StatusBadRequest, "FORBIDDEN_FIELD", "face images, templates and card data never leave the bank")
			return
		}
		body = bytes.NewReader(raw)
	}
	req, _ := http.NewRequestWithContext(ctx, method, s.GatewayURL+path, body)
	if withBody {
		req.Header.Set("Content-Type", "application/json")
	}
	if key != "" {
		req.Header.Set("Idempotency-Key", key)
	}
	req.Header.Set("traceparent", r.Header.Get("traceparent"))
	resp, err := s.Gateway.Do(req)
	if err != nil {
		s.Log.WarnContext(ctx, "FacePal unreachable", "path", path, "error", err.Error())
		httpkit.Problem(w, http.StatusBadGateway, "FACEPAL_UNREACHABLE", "try again with the same Idempotency-Key")
		return
	}
	defer func() { _ = resp.Body.Close() }()
	out, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if ct := resp.Header.Get("Content-Type"); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = w.Write(out)
	s.Log.InfoContext(ctx, "forwarded to FacePal", "path", strings.SplitN(path, "/", 4)[2], "status", resp.StatusCode)
}

func forbiddenField(v any) string {
	switch t := v.(type) {
	case string:
		if cardLike(t) {
			return "a card number"
		}
	case map[string]any:
		for k, child := range t {
			if forbidden.MatchString(k) {
				return k
			}
			if n := forbiddenField(child); n != "" {
				return n
			}
		}
	case []any:
		for _, child := range t {
			if n := forbiddenField(child); n != "" {
				return n
			}
		}
	}
	return ""
}

// Forwarder --------------------------------------------------------------------------------

// Forward delivers due results once; Run calls it every second.
func (s *Server) Forward(ctx context.Context) error {
	due, err := s.Store.DueResults(ctx, 50)
	if err != nil {
		return err
	}
	for _, res := range due {
		h := sha256.Sum256([]byte(res.ID))
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, s.GatewayURL+"/v1/bank-results", strings.NewReader(res.Body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Idempotency-Key", "res-"+hex.EncodeToString(h[:16]))
		req.Header.Set("traceparent", httpkit.NewTraceparent())
		status := 0
		if resp, err := s.Gateway.Do(req); err == nil {
			status = resp.StatusCode
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
			_ = resp.Body.Close()
		}
		pid, _, _ := strings.Cut(res.ID, ":")
		switch {
		case status >= 200 && status < 300:
			_ = s.Store.Delivered(ctx, res.ID, status)
			s.Log.InfoContext(ctx, "bank result delivered", "payment_id", pid)
		case status == 400 || status == 404 || status == 409 || status == 422:
			// FacePal will never take it: a bug or a result for a transfer it does not know.
			_ = s.Store.Delivered(ctx, res.ID, status)
			s.Log.ErrorContext(ctx, "bank result refused by FacePal", "payment_id", pid, "status", status)
		default:
			wait := time.Duration(math.Min(math.Pow(2, float64(res.Attempts)), 60)) * time.Second
			_ = s.Store.Retry(ctx, res.ID, status, wait)
			s.Log.WarnContext(ctx, "bank result not delivered", "payment_id", pid, "status", status, "retry_in", wait.String())
		}
	}
	return nil
}

// Run forwards results every second, looks for due reconciliation files every minute and purges
// the replay cache hourly until ctx ends.
func (s *Server) Run(ctx context.Context) {
	keep := s.ReplayKeep
	if keep == 0 {
		keep = 10 * time.Minute
	}
	tick, purge, recon := time.NewTicker(time.Second), time.NewTicker(time.Hour), time.NewTicker(time.Minute)
	defer tick.Stop()
	defer purge.Stop()
	defer recon.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-recon.C:
			go s.ReconcileDue(ctx) // a big file must not hold up results
		case <-tick.C:
			if err := s.Forward(ctx); err != nil && ctx.Err() == nil {
				s.Log.ErrorContext(ctx, "forwarder", "error", err.Error())
			}
		case <-purge.C:
			if err := s.Store.Purge(ctx, keep); err != nil {
				s.Log.ErrorContext(ctx, "purge", "error", err.Error())
			}
		}
	}
}

// cardLike: 13 to 19 digits (spaces and dashes ignored) passing the Luhn check, a card number in
// any field, whatever its name.
func cardLike(v string) bool {
	digits := strings.NewReplacer(" ", "", "-", "").Replace(v)
	if len(digits) < 13 || len(digits) > 19 {
		return false
	}
	sum := 0
	for i := len(digits) - 1; i >= 0; i-- {
		d := int(digits[i] - '0')
		if d < 0 || d > 9 {
			return false
		}
		if (len(digits)-1-i)%2 == 1 {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return sum%10 == 0
}
