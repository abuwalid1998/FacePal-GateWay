package main

import (
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"

	"gopkg.in/yaml.v3"
)

// Op is one operation from a contract.
type Op struct {
	ID       string
	Method   string
	Template string // full path including the server base path, e.g. /v1/payments/{id}
	Public   bool   // security: [] in the contract
	re       *regexp.Regexp
	literals int
}

// Spec is the route table of one API (payment-v1, merchant-v1, gateway-v1).
type Spec struct {
	Name string
	Ops  []*Op
}

var regexpParam = regexp.MustCompile(`\{[^/}]+\}`)

// LoadSpecs reads every public OpenAPI file in dir; the API name is the file name without .yaml.
// A contract whose first server is not https (risk-v1, token-v1: in-cell and PCI segment APIs)
// is internal: the edge never routes to it, so it is skipped.
func LoadSpecs(dir string) (map[string]*Spec, error) {
	files, err := filepath.Glob(filepath.Join(dir, "*.yaml"))
	if err != nil {
		return nil, err
	}
	out := map[string]*Spec{}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			return nil, err
		}
		var doc struct {
			Servers []struct {
				URL string `yaml:"url"`
			} `yaml:"servers"`
			Paths map[string]map[string]yaml.Node `yaml:"paths"`
		}
		if err := yaml.Unmarshal(b, &doc); err != nil {
			return nil, fmt.Errorf("%s: %w", f, err)
		}
		base := ""
		if len(doc.Servers) > 0 {
			u, err := url.Parse(doc.Servers[0].URL)
			if err != nil {
				return nil, fmt.Errorf("%s: server URL: %w", f, err)
			}
			if u.Scheme != "https" {
				continue
			}
			base = strings.TrimRight(u.Path, "/")
		}
		name := strings.TrimSuffix(filepath.Base(f), ".yaml")
		spec := &Spec{Name: name}
		for path, ops := range doc.Paths {
			for method, node := range ops {
				m := strings.ToUpper(method)
				switch m {
				case http.MethodGet, http.MethodPost, http.MethodPut, http.MethodPatch, http.MethodDelete:
				default:
					continue
				}
				var op struct {
					OperationID string                 `yaml:"operationId"`
					Security    *[]map[string][]string `yaml:"security"`
				}
				if err := node.Decode(&op); err != nil {
					return nil, err
				}
				full := base + path
				pattern := templatePattern(full)
				spec.Ops = append(spec.Ops, &Op{
					ID: op.OperationID, Method: m, Template: full,
					Public:   op.Security != nil && len(*op.Security) == 0,
					re:       regexp.MustCompile(pattern),
					literals: strings.Count(full, "/") - len(regexpParam.FindAllString(full, -1)),
				})
			}
		}
		// Literal segments win over parameters: /payments/export before /payments/{id}.
		sort.SliceStable(spec.Ops, func(i, j int) bool {
			if spec.Ops[i].literals != spec.Ops[j].literals {
				return spec.Ops[i].literals > spec.Ops[j].literals
			}
			return spec.Ops[i].Template < spec.Ops[j].Template
		})
		out[name] = spec
	}
	return out, nil
}

// templatePattern turns /v1/payments/{id} into ^/v1/payments/[A-Za-z0-9_.~-]+$: literal parts
// are quoted, each parameter matches exactly one path segment.
func templatePattern(template string) string {
	var b strings.Builder
	b.WriteString("^")
	last := 0
	for _, loc := range regexpParam.FindAllStringIndex(template, -1) {
		b.WriteString(regexp.QuoteMeta(template[last:loc[0]]))
		b.WriteString(`[A-Za-z0-9_.~-]+`)
		last = loc[1]
	}
	b.WriteString(regexp.QuoteMeta(template[last:]))
	b.WriteString("$")
	return b.String()
}

// Match finds the operation for a method and path. pathKnown is true when the path exists
// under another method (405 rather than 404).
func (s *Spec) Match(method, path string) (op *Op, pathKnown bool) {
	for _, o := range s.Ops {
		if o.re.MatchString(path) {
			if o.Method == method {
				return o, true
			}
			pathKnown = true
		}
	}
	return nil, pathKnown
}
