package server

// Reconciliation files (ADR-0035): iBURAQ's file, as the bank's file transfer leaves it, and the
// bank's own records from the orchestrator, forwarded to FacePal's payment-v1 in parts over the
// connector's mutual TLS client. Each file is spooled to data_dir while its SHA-256 is worked
// out; keys are fixed by content, so a retry or a restart never makes a second file. Logs name
// the date, source, size and parts, never a row.

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

// ReconSettings turn forwarding on (a BIC) and say where the files are and when to send them.
type ReconSettings struct {
	BIC       string
	IburaqDir string
	DailyAt   string // HH:MM in Zone
	Zone      *time.Location
	SpoolDir  string // inside data_dir: private to the connector
	// RetryBase is the first wait between attempts of one call (default one second).
	RetryBase time.Duration

	mu        sync.Mutex
	nextTry   map[string]time.Time // date/source -> not before
	forwardMu sync.Mutex           // one file at a time
}

const maxReconFile = 512 << 20

var (
	errReconOff      = errors.New("reconciliation is off")
	errNoIburaqFile  = errors.New("iBURAQ's file is not there yet")
	errNoRecords     = errors.New("the adapter does not list records")
	errFacePalDown   = errors.New("FacePal unreachable")
	errFileTooLarge  = errors.New("file too large")
	reconSources     = map[string]bool{"iburaq": true, "bank": true}
	reconRetryLater  = 5 * time.Minute
	reconCallAttempt = 5 // the first call and four retries
)

// facePalRefused is FacePal's own answer to a call it will not take; passed on as it is.
type facePalRefused struct {
	status int
	body   []byte
}

func (e *facePalRefused) Error() string { return "FacePal refused: " + strconv.Itoa(e.status) }

type reconFile struct {
	ID       string `json:"file_id"`
	PartSize int64  `json:"part_size"`
	Parts    int    `json:"parts"`
	Status   string `json:"status"`
}

// ForwardReconciliation sends date's file from source to FacePal and returns FacePal's answer to
// the completion (or to the announcement, for a file FacePal already has).
func (s *Server) ForwardReconciliation(ctx context.Context, date, source string) ([]byte, error) {
	if s.Recon.BIC == "" {
		return nil, errReconOff
	}
	s.Recon.forwardMu.Lock()
	defer s.Recon.forwardMu.Unlock()
	src, err := s.openRecon(ctx, date, source)
	if err != nil {
		return nil, err
	}
	spool, err := os.CreateTemp(s.Recon.SpoolDir, "recon-*.csv") // 0600
	if err != nil {
		_ = src.Close()
		return nil, err
	}
	defer func() { _ = spool.Close(); _ = os.Remove(spool.Name()) }()
	h := sha256.New()
	size, err := io.Copy(io.MultiWriter(spool, h), io.LimitReader(src, maxReconFile+1))
	_ = src.Close()
	switch {
	case err != nil && source == "bank":
		return nil, fmt.Errorf("%w: reading the records: %v", adapter.ErrUnavailable, err)
	case err != nil:
		return nil, err
	case size > maxReconFile:
		return nil, errFileTooLarge
	}
	sum := hex.EncodeToString(h.Sum(nil))

	announce, _ := json.Marshal(map[string]any{"business_date": date, "source": source, "size": size, "sha256": sum})
	raw, err := s.reconCall(ctx, http.MethodPost, "/v1/reconciliation-files", "rcf-"+date+"-"+source+"-"+sum[:16],
		"application/json", nil, announce)
	if err != nil {
		return nil, err
	}
	var f reconFile
	if json.Unmarshal(raw, &f) != nil || f.ID == "" || f.PartSize <= 0 || f.Parts < 1 || f.Parts > 512 {
		return nil, fmt.Errorf("%w: unreadable announcement answer", errFacePalDown)
	}
	if f.Status != "LOADED" {
		part := make([]byte, f.PartSize)
		for n := 1; n <= f.Parts; n++ {
			got, err := spool.ReadAt(part, int64(n-1)*f.PartSize)
			if err != nil && !errors.Is(err, io.EOF) {
				return nil, err
			}
			d := sha256.Sum256(part[:got])
			digest := map[string]string{"Content-Digest": "sha-256=:" + base64.StdEncoding.EncodeToString(d[:]) + ":"}
			if _, err := s.reconCall(ctx, http.MethodPut, "/v1/reconciliation-files/"+f.ID+"/parts/"+strconv.Itoa(n),
				"rcp-"+f.ID+"-"+strconv.Itoa(n), "application/octet-stream", digest, part[:got]); err != nil {
				return nil, err
			}
		}
		if raw, err = s.reconCall(ctx, http.MethodPost, "/v1/reconciliation-files/"+f.ID+"/completion", "rcc-"+f.ID, "", nil, nil); err != nil {
			return nil, err
		}
	}
	if err := s.Store.MarkForwarded(ctx, date, source, sum, f.ID); err != nil {
		s.Log.ErrorContext(ctx, "forwarded file not remembered", "error", err.Error())
	}
	s.Log.InfoContext(ctx, "reconciliation file forwarded", "date", date, "source", source, "size", size, "parts", f.Parts)
	return raw, nil
}

func (s *Server) openRecon(ctx context.Context, date, source string) (io.ReadCloser, error) {
	if source == "iburaq" {
		f, err := os.Open(filepath.Join(s.Recon.IburaqDir, "iburaq-recon-"+date+".csv"))
		if errors.Is(err, os.ErrNotExist) || (err == nil && s.Recon.IburaqDir == "") {
			return nil, errNoIburaqFile
		}
		return f, err
	}
	rec, ok := s.Adapter.(adapter.Records)
	if !ok {
		return nil, errNoRecords
	}
	return rec.Records(ctx, date, s.Recon.BIC)
}

// reconCall makes one payment-v1 call, retried on no answer or a 5xx with the same key.
func (s *Server) reconCall(ctx context.Context, method, path, key, contentType string, headers map[string]string, body []byte) ([]byte, error) {
	wait := s.Recon.RetryBase
	if wait == 0 {
		wait = time.Second
	}
	status := 0
	for attempt := 1; ; attempt++ {
		req, _ := http.NewRequestWithContext(ctx, method, s.GatewayURL+path, bytes.NewReader(body))
		if contentType != "" {
			req.Header.Set("Content-Type", contentType)
		}
		for k, v := range headers {
			req.Header.Set(k, v)
		}
		req.Header.Set("Idempotency-Key", key)
		req.Header.Set("traceparent", httpkit.NewTraceparent())
		resp, err := s.Gateway.Do(req)
		if err == nil {
			out, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
			_ = resp.Body.Close()
			status = resp.StatusCode
			switch {
			case status < 300:
				return out, nil
			case status < 500 && status != http.StatusTooManyRequests:
				return nil, &facePalRefused{status, out}
			}
		}
		if attempt == reconCallAttempt || ctx.Err() != nil {
			return nil, fmt.Errorf("%w: status %d", errFacePalDown, status)
		}
		select {
		case <-time.After(wait):
		case <-ctx.Done():
		}
		wait *= 2
	}
}

// ReconcileDue forwards yesterday's two files once the daily time has passed, unless FacePal has
// them. A file that is not there, or a failure, is tried again five minutes later.
func (s *Server) ReconcileDue(ctx context.Context) {
	if s.Recon.BIC == "" {
		return
	}
	now := s.Now().In(s.Recon.Zone)
	at, err := time.Parse("15:04", s.Recon.DailyAt)
	if err != nil || now.Hour()*60+now.Minute() < at.Hour()*60+at.Minute() {
		return
	}
	date := now.AddDate(0, 0, -1).Format("2006-01-02")
	for _, source := range []string{"bank", "iburaq"} {
		if done, err := s.Store.Forwarded(ctx, date, source); err != nil || done {
			continue
		}
		s.Recon.mu.Lock()
		if s.Recon.nextTry == nil {
			s.Recon.nextTry = map[string]time.Time{}
		}
		later := s.Recon.nextTry[date+"/"+source].After(now)
		s.Recon.mu.Unlock()
		if later {
			continue
		}
		if _, err := s.ForwardReconciliation(ctx, date, source); err != nil {
			s.Recon.mu.Lock()
			s.Recon.nextTry[date+"/"+source] = now.Add(reconRetryLater)
			s.Recon.mu.Unlock()
			s.Log.WarnContext(ctx, "reconciliation file not forwarded", "date", date, "source", source, "reason", reconReason(err))
		}
	}
}

func reconReason(err error) string {
	var refused *facePalRefused
	switch {
	case errors.As(err, &refused):
		return "FacePal refused it: " + strconv.Itoa(refused.status)
	case errors.Is(err, errNoIburaqFile):
		return "iBURAQ's file is not there yet"
	case errors.Is(err, adapter.ErrUnavailable):
		return "orchestrator unavailable"
	case errors.Is(err, errFacePalDown):
		return "FacePal unreachable"
	}
	return "error"
}

// reconciliationFile is the local POST /local/v1/reconciliation-files: forward one file now.
func (s *Server) reconciliationFile(w http.ResponseWriter, r *http.Request) {
	if k := r.Header.Get("Idempotency-Key"); k == "" || len(k) > 255 {
		httpkit.Problem(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
		return
	}
	var req struct {
		Date   string `json:"business_date"`
		Source string `json:"source"`
	}
	dec := json.NewDecoder(io.LimitReader(r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || !reconSources[req.Source] {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "business_date (YYYY-MM-DD) and source (iburaq or bank)")
		return
	}
	if _, err := time.Parse("2006-01-02", req.Date); err != nil {
		httpkit.Problem(w, http.StatusBadRequest, "INVALID_REQUEST", "business_date is YYYY-MM-DD")
		return
	}
	out, err := s.ForwardReconciliation(r.Context(), req.Date, req.Source)
	var refused *facePalRefused
	switch {
	case err == nil:
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(out)
	case errors.As(err, &refused):
		s.Log.WarnContext(r.Context(), "reconciliation file refused by FacePal", "date", req.Date, "source", req.Source, "status", refused.status)
		w.Header().Set("Content-Type", "application/problem+json")
		w.WriteHeader(refused.status)
		_, _ = w.Write(refused.body)
	case errors.Is(err, errReconOff):
		httpkit.Problem(w, http.StatusConflict, "RECONCILIATION_OFF", "set reconciliation.bic in connector.yaml")
	case errors.Is(err, errNoIburaqFile):
		httpkit.Problem(w, http.StatusNotFound, "FILE_NOT_FOUND", "iBURAQ's file for this date is not in reconciliation.iburaq_dir")
	case errors.Is(err, errNoRecords):
		httpkit.Problem(w, http.StatusConflict, "RECORDS_NOT_SUPPORTED", "this adapter does not list the bank's records")
	case errors.Is(err, errFileTooLarge):
		httpkit.Problem(w, http.StatusRequestEntityTooLarge, "FILE_TOO_LARGE", "at most 512 MiB")
	case errors.Is(err, adapter.ErrUnavailable):
		httpkit.Problem(w, http.StatusServiceUnavailable, "ORCHESTRATOR_UNAVAILABLE", "the bank's records could not be read; try again")
	case errors.Is(err, adapter.ErrRefused):
		httpkit.Problem(w, http.StatusBadGateway, "ORCHESTRATOR_REFUSED", "the bank refused the records request")
	case errors.Is(err, errFacePalDown):
		httpkit.Problem(w, http.StatusBadGateway, "FACEPAL_UNREACHABLE", "try again")
	default:
		s.Log.ErrorContext(r.Context(), "reconciliation file", "error", err.Error())
		httpkit.Problem(w, http.StatusInternalServerError, "CONNECTOR_ERROR", "")
	}
}
