package server

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
)

// facepal plays payment-v1's reconciliation files (ADR-0035) with 64-byte parts.
type facepal struct {
	mu       sync.Mutex
	keys     []string
	uploads  map[string]*upload
	byKey    map[string]string
	fail     map[string]int // "METHOD suffix" -> 503s still to give
	complete int            // status for completion; 0: 200
}

type upload struct {
	id, date, source, sha string
	size, parts           int
	got                   map[int][]byte
	loaded                bool
}

const fakePart = 64

func newFacePal() *facepal {
	return &facepal{uploads: map[string]*upload{}, byKey: map[string]string{}, fail: map[string]int{}}
}

func (f *facepal) view(u *upload) map[string]any {
	status := "UPLOADING"
	if u.loaded {
		status = "LOADED"
	}
	return map[string]any{"file_id": u.id, "business_date": u.date, "source": u.source, "size": u.size, "sha256": u.sha,
		"part_size": fakePart, "parts": u.parts, "status": status, "expires_at": "2026-12-12T00:00:00Z"}
}

func (f *facepal) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	key := r.Header.Get("Idempotency-Key")
	f.keys = append(f.keys, r.Method+" "+key)
	for k, n := range f.fail {
		if m, suffix, _ := strings.Cut(k, " "); n > 0 && r.Method == m && strings.HasSuffix(r.URL.Path, suffix) {
			f.fail[k] = n - 1
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
	}
	reply := func(status int, v any) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(v)
	}
	parts := strings.Split(strings.TrimPrefix(r.URL.Path, "/v1/reconciliation-files"), "/")
	switch {
	case r.Method == http.MethodPost && r.URL.Path == "/v1/reconciliation-files":
		var req struct {
			Date   string `json:"business_date"`
			Source string `json:"source"`
			Size   int    `json:"size"`
			SHA    string `json:"sha256"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		if id, ok := f.byKey[key]; ok {
			reply(200, f.view(f.uploads[id]))
			return
		}
		u := &upload{id: fmt.Sprintf("rcf_%026d", len(f.uploads)+1), date: req.Date, source: req.Source, size: req.Size, sha: req.SHA,
			parts: (req.Size + fakePart - 1) / fakePart, got: map[int][]byte{}}
		f.uploads[u.id], f.byKey[key] = u, u.id
		reply(201, f.view(u))
	case r.Method == http.MethodPut && len(parts) == 4 && parts[2] == "parts":
		u := f.uploads[parts[1]]
		n, _ := strconv.Atoi(parts[3])
		b, _ := io.ReadAll(r.Body)
		d := sha256.Sum256(b)
		if u == nil || r.Header.Get("Content-Digest") != "sha-256=:"+base64.StdEncoding.EncodeToString(d[:])+":" ||
			r.Header.Get("Content-Type") != "application/octet-stream" {
			reply(400, map[string]string{"code": "DIGEST_MISMATCH"})
			return
		}
		u.got[n] = b
		w.WriteHeader(http.StatusNoContent)
	case r.Method == http.MethodPost && len(parts) == 3 && parts[2] == "completion":
		u := f.uploads[parts[1]]
		var all []byte
		for i := 1; i <= u.parts; i++ {
			all = append(all, u.got[i]...)
		}
		if d := sha256.Sum256(all); hex.EncodeToString(d[:]) != u.sha || len(all) != u.size {
			reply(422, map[string]string{"code": "FILE_DIGEST_MISMATCH"})
			return
		}
		if f.complete != 0 {
			reply(f.complete, map[string]string{"code": "FILE_ALREADY_RECONCILED"})
			return
		}
		u.loaded = true
		reply(200, f.view(u))
	default:
		reply(404, map[string]string{"code": "ROUTE_UNKNOWN"})
	}
}

func (f *facepal) file(date, source string) []byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, u := range f.uploads {
		if u.date == date && u.source == source && u.loaded {
			var all []byte
			for i := 1; i <= u.parts; i++ {
				all = append(all, u.got[i]...)
			}
			return all
		}
	}
	return nil
}

// recordsAdapter is the fake orchestrator with the optional records list.
type recordsAdapter struct {
	*fakeAdapter
	mu   sync.Mutex
	asks []string
	body string
	err  error
}

func (r *recordsAdapter) Records(_ context.Context, date, bic string) (io.ReadCloser, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.asks = append(r.asks, date+" "+bic)
	if r.err != nil {
		return nil, r.err
	}
	return io.NopCloser(strings.NewReader(r.body)), nil
}

const iburaqDay = "end_to_end_id,tx_id,debtor_bic,creditor_bic,amount,currency,status,reason,settled_at\n" +
	"FPL20261210090000AAAAAAAAAAAAAAAA,TX1,SBKBPS22,SBKAPS22,12.00,ILS,ACSC,,2026-12-10T09:00:01Z\n" +
	"FPL20261210090000BBBBBBBBBBBBBBBB,TX2,SBKBPS22,SBKAPS22,40.00,ILS,RJCT,AC04,2026-12-10T09:05:01Z\n"

const bankDay = "end_to_end_id,amount,currency,status,booked_at\n" +
	"FPL20261210090000AAAAAAAAAAAAAAAA,12.00,ILS,BOOKED,2026-12-10T09:00:01Z\n"

type reconWorld struct {
	*world
	fp     *facepal
	rec    *recordsAdapter
	iburaq string
	spool  string
}

func newReconWorld(t *testing.T) *reconWorld {
	w := newWorld(t)
	fp := newFacePal()
	srv := httptest.NewServer(fp)
	t.Cleanup(srv.Close)
	rw := &reconWorld{world: w, fp: fp, rec: &recordsAdapter{fakeAdapter: w.ad, body: bankDay},
		iburaq: t.TempDir(), spool: filepath.Join(t.TempDir(), "spool")}
	_ = os.Mkdir(rw.spool, 0o700)
	w.s.Adapter = rw.rec
	w.s.Gateway, w.s.GatewayURL = srv.Client(), srv.URL
	w.s.Recon = ReconSettings{BIC: "SBKBPS22", IburaqDir: rw.iburaq, DailyAt: "02:00", Zone: time.UTC, SpoolDir: rw.spool,
		RetryBase: time.Millisecond}
	return rw
}

func (rw *reconWorld) drop(date, body string) {
	_ = os.WriteFile(filepath.Join(rw.iburaq, "iburaq-recon-"+date+".csv"), []byte(body), 0o644)
}

func (rw *reconWorld) forward(date, source string, headers ...string) *httptest.ResponseRecorder {
	return post(rw.s.LocalRoutes(), "/local/v1/reconciliation-files", `{"business_date":"`+date+`","source":"`+source+`"}`, headers...)
}

func TestReconciliationFilesReachFacePalInPartsAndOnce(t *testing.T) {
	rw := newReconWorld(t)
	rw.drop("2026-12-10", iburaqDay)
	rw.fp.fail["PUT /parts/2"] = 1 // one part is lost on the way and sent again

	rec := rw.forward("2026-12-10", "iburaq")
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"status":"LOADED"`) {
		t.Fatalf("%d %s", rec.Code, rec.Body)
	}
	if got := rw.fp.file("2026-12-10", "iburaq"); string(got) != iburaqDay {
		t.Fatalf("FacePal has %q", got)
	}
	d := sha256.Sum256([]byte(iburaqDay))
	id := "rcf_00000000000000000000000001"
	want := []string{"POST rcf-2026-12-10-iburaq-" + hex.EncodeToString(d[:8])}
	for n := 1; n <= (len(iburaqDay)+fakePart-1)/fakePart; n++ {
		want = append(want, "PUT rcp-"+id+"-"+strconv.Itoa(n))
		if n == 2 {
			want = append(want, "PUT rcp-"+id+"-2") // the retry, same key
		}
	}
	want = append(want, "POST rcc-"+id)
	if strings.Join(rw.fp.keys, "|") != strings.Join(want, "|") {
		t.Fatalf("calls\n%s\nwant\n%s", strings.Join(rw.fp.keys, "\n"), strings.Join(want, "\n"))
	}

	if rec := rw.forward("2026-12-10", "bank"); rec.Code != 200 {
		t.Fatalf("bank: %d %s", rec.Code, rec.Body)
	}
	if got := rw.fp.file("2026-12-10", "bank"); string(got) != bankDay || rw.rec.asks[0] != "2026-12-10 SBKBPS22" {
		t.Fatalf("FacePal has %q; asked %v", got, rw.rec.asks)
	}

	// Again: FacePal answers the announcement with the loaded file, and no part is sent twice.
	n := len(rw.fp.keys)
	if rec := rw.forward("2026-12-10", "iburaq"); rec.Code != 200 || len(rw.fp.keys) != n+1 {
		t.Fatalf("again: %d %s, %v", rec.Code, rec.Body, rw.fp.keys[n:])
	}
	if left, _ := os.ReadDir(rw.spool); len(left) != 0 {
		t.Fatalf("spool files left behind: %v", left)
	}
	if strings.Contains(rw.logs.String(), "FPL2026") || strings.Contains(rw.logs.String(), "12.00") {
		t.Fatalf("a row reached the log: %s", rw.logs)
	}
	for _, f := range []string{"iburaq", "bank"} {
		if ok, err := rw.s.Store.Forwarded(t.Context(), "2026-12-10", f); !ok || err != nil {
			t.Fatalf("%s not remembered: %v", f, err)
		}
	}
}

func TestReconciliationRefusalsAndFailures(t *testing.T) {
	rw := newReconWorld(t)
	cases := []struct {
		name, date, source string
		headers            []string
		status             int
		code               string
	}{
		{"no key", "2026-12-10", "iburaq", []string{"X-None", "1"}, 400, "IDEMPOTENCY_KEY_REQUIRED"},
		{"unknown source", "2026-12-10", "ledger", nil, 400, "INVALID_REQUEST"},
		{"bad date", "10/12/2026", "iburaq", nil, 400, "INVALID_REQUEST"},
		{"no iBURAQ file yet", "2026-12-09", "iburaq", nil, 404, "FILE_NOT_FOUND"},
	}
	for _, c := range cases {
		rec := rw.forward(c.date, c.source, c.headers...)
		if rec.Code != c.status || !strings.Contains(rec.Body.String(), c.code) {
			t.Errorf("%s: %d %s, want %d %s", c.name, rec.Code, rec.Body, c.status, c.code)
		}
	}

	rw.rec.err = fmt.Errorf("%w: down", adapter.ErrUnavailable)
	if rec := rw.forward("2026-12-10", "bank"); rec.Code != 503 || !strings.Contains(rec.Body.String(), "ORCHESTRATOR_UNAVAILABLE") {
		t.Errorf("orchestrator down: %d %s", rec.Code, rec.Body)
	}
	rw.rec.err = nil

	rw.drop("2026-12-10", iburaqDay)
	rw.fp.complete = 409
	if rec := rw.forward("2026-12-10", "iburaq"); rec.Code != 409 || !strings.Contains(rec.Body.String(), "FILE_ALREADY_RECONCILED") {
		t.Errorf("FacePal's refusal is passed on: %d %s", rec.Code, rec.Body)
	}
	if ok, _ := rw.s.Store.Forwarded(t.Context(), "2026-12-10", "iburaq"); ok {
		t.Error("a refused file was remembered as forwarded")
	}

	rw.fp.complete = 0
	rw.fp.fail["POST /reconciliation-files"] = 10 // FacePal stays down
	if rec := rw.forward("2026-12-11", "bank"); rec.Code != 502 || !strings.Contains(rec.Body.String(), "FACEPAL_UNREACHABLE") {
		t.Errorf("FacePal down: %d %s", rec.Code, rec.Body)
	}

	rw.s.Adapter = rw.ad // an adapter without the records list
	if rec := rw.forward("2026-12-10", "bank"); rec.Code != 409 || !strings.Contains(rec.Body.String(), "RECORDS_NOT_SUPPORTED") {
		t.Errorf("no records: %d %s", rec.Code, rec.Body)
	}
	rw.s.Recon = ReconSettings{}
	if rec := rw.forward("2026-12-10", "iburaq"); rec.Code != 409 || !strings.Contains(rec.Body.String(), "RECONCILIATION_OFF") {
		t.Errorf("off: %d %s", rec.Code, rec.Body)
	}
}

func TestYesterdaysFilesAreForwardedOnceFromTheDailyTime(t *testing.T) {
	rw := newReconWorld(t)
	rw.now = time.Date(2026, 12, 11, 1, 59, 0, 0, time.UTC)
	rw.s.ReconcileDue(t.Context())
	if len(rw.fp.keys) != 0 {
		t.Fatalf("forwarded before 02:00: %v", rw.fp.keys)
	}

	rw.now = rw.now.Add(2 * time.Minute) // 02:01, iBURAQ's file not here yet
	rw.s.ReconcileDue(t.Context())
	if rw.fp.file("2026-12-10", "bank") == nil || rw.fp.file("2026-12-10", "iburaq") != nil {
		t.Fatal("the bank's records go, the missing iBURAQ file waits")
	}
	rw.drop("2026-12-10", iburaqDay)
	rw.now = rw.now.Add(2 * time.Minute) // too soon to look again
	n := len(rw.fp.keys)
	rw.s.ReconcileDue(t.Context())
	if len(rw.fp.keys) != n {
		t.Fatalf("retried within five minutes: %v", rw.fp.keys[n:])
	}
	rw.now = rw.now.Add(4 * time.Minute)
	rw.s.ReconcileDue(t.Context())
	if string(rw.fp.file("2026-12-10", "iburaq")) != iburaqDay {
		t.Fatal("the iBURAQ file was not forwarded once it arrived")
	}
	n = len(rw.fp.keys)
	rw.now = rw.now.Add(time.Hour)
	rw.s.ReconcileDue(t.Context())
	if len(rw.fp.keys) != n || len(rw.rec.asks) != 1 {
		t.Fatalf("forwarded twice: %v, asks %v", rw.fp.keys[n:], rw.rec.asks)
	}
}
