// Package idplus simulates iDplus, the digital identity service banks use to confirm who is
// enrolling. It answers identity verifications from the synthetic seed customers only.
package idplus

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

// Scenarios: no-match (identity not confirmed), suspended (identity suspended or revoked),
// unavailable (503).
var scenarios = []string{"no-match", "suspended", "unavailable"}

type Verification struct {
	ID             string `json:"verification_id"`
	Result         string `json:"result"` // VERIFIED | NOT_VERIFIED | SUSPENDED
	AssuranceLevel string `json:"assurance_level,omitempty"`
}

type Sim struct {
	book   *simkit.Book
	mu     sync.Mutex
	people map[string]string // national ID -> name
}

func New() *Sim { return &Sim{book: simkit.NewBook(scenarios...), people: map[string]string{}} }

func (s *Sim) Load(d seed.Data) error {
	if err := d.Validate(); err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.people = map[string]string{}
	for _, c := range d.Customers {
		s.people[c.NationalID] = c.Name
	}
	return nil
}

func (s *Sim) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.Handle("POST /v1/identity-verifications", httpkit.RequireIdempotencyKey(http.HandlerFunc(s.verify)))
	mux.HandleFunc("POST /admin/seed", func(w http.ResponseWriter, r *http.Request) {
		var d seed.Data
		if err := json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(&d); err != nil {
			httpkit.Problem(w, 400, "INVALID_REQUEST", err.Error())
			return
		}
		if err := s.Load(d); err != nil {
			httpkit.Problem(w, 422, "INVALID_SEED", err.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("POST /admin/scenarios", s.book.AdminHandler())
	mux.HandleFunc("DELETE /admin/scenarios", s.book.AdminHandler())
	return httpkit.Chain(mux, httpkit.Trace)
}

func (s *Sim) verify(w http.ResponseWriter, r *http.Request) {
	var in struct {
		NationalID string `json:"national_id"`
		FullName   string `json:"full_name"`
	}
	if err := httpkit.Decode(r, &in); err != nil || in.NationalID == "" {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "national_id and full_name are required")
		return
	}
	scenario, err := s.book.Pick(r, in.NationalID)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	if scenario == "unavailable" {
		httpkit.Problem(w, 503, "IDPLUS_UNAVAILABLE", "simulated outage")
		return
	}
	s.mu.Lock()
	name, known := s.people[in.NationalID]
	s.mu.Unlock()
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	v := Verification{ID: "idv_" + hex.EncodeToString(b), Result: "NOT_VERIFIED"}
	switch {
	case scenario == "suspended":
		v.Result = "SUSPENDED"
	case scenario == "no-match":
	case known && strings.EqualFold(strings.TrimSpace(in.FullName), name):
		v.Result, v.AssuranceLevel = "VERIFIED", "substantial"
	}
	httpkit.JSON(w, 200, v)
}
