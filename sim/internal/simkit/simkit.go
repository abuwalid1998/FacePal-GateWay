// Package simkit holds what the simulators share: scenario switches and the HTTP shell.
//
// A scenario is chosen, in order, by the X-Sim-Scenario header on the request, or by a
// scenario armed in advance for a key (an IBAN or an end-to-end ID) through POST
// /admin/scenarios. Arming lets an end-to-end test set up a failure several hops away.
package simkit

import (
	"fmt"
	"net/http"
	"slices"
	"strings"
	"sync"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

const Header = "X-Sim-Scenario"

// Book holds armed scenarios: each key has a queue; times < 0 means "until cleared".
type Book struct {
	known []string
	mu    sync.Mutex
	armed map[string][]armed
}

type armed struct {
	scenario string
	times    int
}

func NewBook(known ...string) *Book { return &Book{known: known, armed: map[string][]armed{}} }

// Valid reports whether s is a scenario this simulator knows. "delay:<duration>" style
// scenarios are valid when their prefix is known as "delay:".
func (b *Book) Valid(s string) bool {
	if s == "" {
		return true
	}
	name, _, hasArg := strings.Cut(s, ":")
	if hasArg {
		return slices.Contains(b.known, name+":")
	}
	return slices.Contains(b.known, s)
}

func (b *Book) Arm(key, scenario string, times int) error {
	if !b.Valid(scenario) || key == "" {
		return fmt.Errorf("unknown scenario %q (known: %s)", scenario, strings.Join(b.known, ", "))
	}
	if times == 0 {
		times = 1
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.armed[key] = append(b.armed[key], armed{scenario, times})
	return nil
}

// Take returns the scenario for the first key that has one armed, consuming one use.
func (b *Book) Take(keys ...string) string {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, k := range keys {
		q := b.armed[k]
		if len(q) == 0 {
			continue
		}
		s := q[0].scenario
		if q[0].times > 0 {
			q[0].times--
			if q[0].times == 0 {
				q = q[1:]
			}
		}
		b.armed[k] = q
		return s
	}
	return ""
}

func (b *Book) Clear() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.armed = map[string][]armed{}
}

// Pick returns the header scenario, or else an armed one for the keys.
func (b *Book) Pick(r *http.Request, keys ...string) (string, error) {
	if s := r.Header.Get(Header); s != "" {
		if !b.Valid(s) {
			return "", fmt.Errorf("unknown scenario %q", s)
		}
		return s, nil
	}
	return b.Take(keys...), nil
}

// AdminHandler serves POST /admin/scenarios {"key","scenario","times"} and DELETE to clear.
func (b *Book) AdminHandler() http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodDelete {
			b.Clear()
			w.WriteHeader(http.StatusNoContent)
			return
		}
		var in struct {
			Key      string `json:"key"`
			Scenario string `json:"scenario"`
			Times    int    `json:"times"`
		}
		if err := httpkit.Decode(r, &in); err != nil {
			httpkit.Problem(w, 400, "INVALID_REQUEST", err.Error())
			return
		}
		if err := b.Arm(in.Key, in.Scenario, in.Times); err != nil {
			httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}

// Management serves /healthz and /readyz for the management port.
func Management() http.Handler {
	mux := http.NewServeMux()
	ok := func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) }
	mux.HandleFunc("GET /healthz", ok)
	mux.HandleFunc("GET /readyz", ok)
	return mux
}
