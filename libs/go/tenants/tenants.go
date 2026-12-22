// Package tenants reads tenants/*.yaml: one file per bank. A bank is a configuration file
// (docs/design/techstack.md). The cell router, the seed job and the simulators share it.
package tenants

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"

	"gopkg.in/yaml.v3"
)

// Tenant is one bank and where its traffic goes.
type Tenant struct {
	ID         string     `yaml:"id" json:"id"`
	Name       string     `yaml:"name" json:"name"`
	Synthetic  bool       `yaml:"synthetic" json:"synthetic"`
	BankCode   string     `yaml:"bank_code" json:"bank_code"`
	BIC        string     `yaml:"bic" json:"bic"`
	Cell       string     `yaml:"cell" json:"cell"`
	Site       string     `yaml:"site" json:"site"`
	Suspended  bool       `yaml:"suspended" json:"suspended"`
	RateLimits RateLimits `yaml:"rate_limits" json:"rate_limits"`
	Clients    Clients    `yaml:"clients" json:"clients"`
	Cards      Cards      `yaml:"cards" json:"cards"`
	Dashboard  Dashboard  `yaml:"dashboard" json:"dashboard"`
	Operations Operations `yaml:"operations" json:"operations"`
}

// Operations is FacePal's own read access for the bank's pilot (stage Z, ADR-0087): an OAuth
// client that may read the aggregate reports the daily summary uses, and the rollout. Empty
// unless the bank has agreed in writing.
type Operations struct {
	ReportsClientID string `yaml:"reports_client_id" json:"reports_client_id,omitempty"`
}

// Dashboard is the bank's dashboard BFF as the gateway knows it (stage U, ADR-0026): its OAuth
// client, which alone may call gateway-v1 for this bank, and the public halves of its own Transit
// key `dashboard-bff-<tenant>`, which sign X-FacePal-Actor and X-FacePal-Checker. Written by
// libs/go/actor/cmd/actor-keys (ADR-0031).
type Dashboard struct {
	ClientID  string     `yaml:"client_id" json:"client_id,omitempty"`
	ActorKeys []ActorKey `yaml:"actor_keys" json:"actor_keys,omitempty"`
}

// ActorKey is one key version: kid "dashboard-bff-<tenant>-v<n>" and its PEM public key.
type ActorKey struct {
	Kid string `yaml:"kid" json:"kid"`
	PEM string `yaml:"pem" json:"pem"`
}

// Cards is the bank's card acquiring, for merchants it acquires (stage T, ADR-0025): the base
// URL of its card-acquiring-v1 API. Empty: its merchants take no card payments.
type Cards struct {
	AcquirerURL string `yaml:"acquirer_url" json:"acquirer_url,omitempty"`
}

// RateLimits is the tenant's share of the edge: a token bucket.
type RateLimits struct {
	PerSecond int `yaml:"per_second" json:"per_second"`
	Burst     int `yaml:"burst" json:"burst"`
}

// Clients lists who may call on the tenant's behalf. Identifiers only: no secrets.
type Clients struct {
	MTLSSubjects   []string `yaml:"mtls_subjects" json:"mtls_subjects"`
	OAuthClientIDs []string `yaml:"oauth_client_ids" json:"oauth_client_ids"`
}

// Load reads every *.yaml file in dir, sorted by name, and refuses duplicate IDs or clients.
func Load(dir string) ([]Tenant, error) {
	files, err := filepath.Glob(filepath.Join(dir, "*.yaml"))
	if err != nil {
		return nil, err
	}
	sort.Strings(files)
	out := make([]Tenant, 0, len(files))
	seen := map[string]string{}
	claim := func(kind, v, owner string) error {
		k := kind + ":" + v
		if prev, ok := seen[k]; ok {
			return fmt.Errorf("%s %q belongs to both %s and %s", kind, v, prev, owner)
		}
		seen[k] = owner
		return nil
	}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			return nil, err
		}
		var t Tenant
		if err := yaml.Unmarshal(b, &t); err != nil {
			return nil, fmt.Errorf("%s: %w", f, err)
		}
		if t.ID == "" || t.Cell == "" {
			return nil, fmt.Errorf("%s: id and cell are required", f)
		}
		if err := claim("tenant", t.ID, f); err != nil {
			return nil, err
		}
		for _, s := range t.Clients.MTLSSubjects {
			if err := claim("certificate subject", s, t.ID); err != nil {
				return nil, err
			}
		}
		for _, c := range t.Clients.OAuthClientIDs {
			if err := claim("client", c, t.ID); err != nil {
				return nil, err
			}
		}
		if c := t.Dashboard.ClientID; c != "" && !contains(t.Clients.OAuthClientIDs, c) {
			return nil, fmt.Errorf("%s: dashboard.client_id %q must be one of clients.oauth_client_ids", f, c)
		}
		if c := t.Operations.ReportsClientID; c != "" && (!contains(t.Clients.OAuthClientIDs, c) || c == t.Dashboard.ClientID) {
			return nil, fmt.Errorf("%s: operations.reports_client_id %q must be one of clients.oauth_client_ids and not the dashboard's", f, c)
		}
		out = append(out, t)
	}
	return out, nil
}

func contains(list []string, v string) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}
