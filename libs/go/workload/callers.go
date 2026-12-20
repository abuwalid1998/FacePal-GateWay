// Package workload gives a Go service its SPIFFE identity between services (ADR-0052, finding
// W4-07): a TLS 1.3 API port that needs a client SVID, a check of each caller against
// contracts/callers.yaml, and clients that present the SVID and accept only the server they
// meant to call. It mirrors service-kit's example.facepal.kit.workload for Kotlin services.
package workload

import (
	"crypto/x509"
	"fmt"
	"net/url"
	"regexp"
	"strings"

	"github.com/abuwalid1998/facepal-gateway/contracts"
	"gopkg.in/yaml.v3"
)

// ID is a workload's SPIFFE ID, spiffe://<trust domain>/ns/<namespace>/sa/<service account>.
type ID struct {
	TrustDomain    string
	Namespace      string
	ServiceAccount string
}

func (id ID) String() string {
	return "spiffe://" + id.TrustDomain + "/ns/" + id.Namespace + "/sa/" + id.ServiceAccount
}

var (
	name     = regexp.MustCompile(`^[a-z0-9]([a-z0-9.-]{0,61}[a-z0-9])?$`)
	cellNS   = regexp.MustCompile(`^cell-[0-9]{2,}$`)
	entryRe  = regexp.MustCompile(`^(cell|pci|edge)/[a-z0-9-]+$`)
	zoneList = map[string]bool{"cell": true, "pci": true, "edge": true, "ml": true} // ml answers only (ADR-0054)
)

// ParseID reads a SPIFFE ID of FacePal's form; anything else is refused.
func ParseID(s string) (ID, bool) {
	if strings.ContainsAny(s, "#?%@") {
		return ID{}, false
	}
	u, err := url.Parse(s)
	if err != nil || u.Scheme != "spiffe" || u.Opaque != "" || u.User != nil || u.Port() != "" ||
		strings.Contains(u.Host, ":") {
		return ID{}, false
	}
	parts := strings.Split(u.Path, "/")
	if len(parts) != 5 || parts[0] != "" || parts[1] != "ns" || parts[3] != "sa" {
		return ID{}, false
	}
	for _, p := range []string{u.Host, parts[2], parts[4]} {
		if !name.MatchString(p) {
			return ID{}, false
		}
	}
	return ID{u.Host, parts[2], parts[4]}, true
}

// IDOf is the certificate's SPIFFE ID: exactly one URI name, and it must be one.
func IDOf(cert *x509.Certificate) (ID, bool) {
	if cert == nil || len(cert.URIs) != 1 {
		return ID{}, false
	}
	return ParseID(cert.URIs[0].String())
}

// Callers is contracts/callers.yaml: who may call which paths of each service.
type Callers struct {
	services map[string]service
}

type service struct {
	zone  string
	paths map[string][]string
}

// LoadCallers reads the callers file this binary was built with.
func LoadCallers() (*Callers, error) { return ParseCallers(contracts.CallersYAML) }

// ParseCallers reads and checks a callers file.
func ParseCallers(b []byte) (*Callers, error) {
	var doc struct {
		Services map[string]struct {
			Zone  string              `yaml:"zone"`
			Paths map[string][]string `yaml:"paths"`
		} `yaml:"services"`
	}
	if err := yaml.Unmarshal(b, &doc); err != nil {
		return nil, fmt.Errorf("callers file: %w", err)
	}
	if len(doc.Services) == 0 {
		return nil, fmt.Errorf("callers file: no services")
	}
	c := &Callers{services: map[string]service{}}
	for n, s := range doc.Services {
		if !zoneList[s.Zone] {
			return nil, fmt.Errorf("callers file: %s: zone %q", n, s.Zone)
		}
		for p, list := range s.Paths {
			if !strings.HasPrefix(p, "/") {
				return nil, fmt.Errorf("callers file: %s: path %q", n, p)
			}
			for _, e := range list {
				if !entryRe.MatchString(e) {
					return nil, fmt.Errorf("callers file: %s %s: caller %q", n, p, e)
				}
			}
		}
		c.services[n] = service{zone: s.Zone, paths: s.Paths}
	}
	return c, nil
}

// Zone is the service's zone (cell, pci, edge or ml).
func (c *Callers) Zone(svc string) (string, bool) {
	s, ok := c.services[svc]
	return s.zone, ok
}

// Allows says whether caller may call path of self. Unknown services and unlisted paths are refused.
func (c *Callers) Allows(self ID, path string, caller ID) bool {
	if caller.TrustDomain != self.TrustDomain {
		return false
	}
	s, ok := c.services[self.ServiceAccount]
	if !ok {
		return false
	}
	for p, list := range s.paths {
		if !Matches(p, path) {
			continue
		}
		for _, e := range list {
			if named(e, s.zone, self, caller) {
				return true
			}
		}
	}
	return false
}

// Listed says whether path is in the file for self at all (a test runner may call listed paths only).
func (c *Callers) Listed(self ID, path string) bool {
	for p := range c.services[self.ServiceAccount].paths {
		if Matches(p, path) {
			return true
		}
	}
	return false
}

func named(entry, zone string, self, caller ID) bool {
	z, account, _ := strings.Cut(entry, "/")
	if caller.ServiceAccount != account {
		return false
	}
	switch z {
	case "cell":
		if zone == "cell" {
			return caller.Namespace == self.Namespace
		}
		return cellNS.MatchString(caller.Namespace)
	case "pci", "edge":
		return caller.Namespace == z
	}
	return false
}

// Matches is service-kit's rule: `*` is one non-empty segment, a final `**` one or more segments.
func Matches(pattern, path string) bool {
	want, got := strings.Split(pattern, "/"), strings.Split(path, "/")
	seg := func(w, g string) bool { return (w == "*" && g != "") || w == g }
	if want[len(want)-1] == "**" {
		head := want[:len(want)-1]
		if len(got) <= len(head) {
			return false
		}
		for i := range head {
			if !seg(head[i], got[i]) {
				return false
			}
		}
		return true
	}
	if len(want) != len(got) {
		return false
	}
	for i := range want {
		if !seg(want[i], got[i]) {
			return false
		}
	}
	return true
}
