package contracts

import (
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"
)

// The callers file (ADR-0052, finding W4-07): every name is real, and every hop the cell router
// and gateway-api make today is allowed, so turning on workload TLS refuses no legitimate call.

type callersFile struct {
	Services map[string]struct {
		Zone  string
		Paths map[string][]string
	}
}

var callerName = regexp.MustCompile(`^(cell|pci|edge)/[a-z0-9-]+$`)

func loadCallers(t *testing.T) callersFile {
	t.Helper()
	var c callersFile
	doc := load(t, "callers.yaml")
	raw, _ := doc["services"].(map[string]any)
	if len(raw) == 0 {
		t.Fatal("callers.yaml has no services")
	}
	c.Services = map[string]struct {
		Zone  string
		Paths map[string][]string
	}{}
	for name, v := range raw {
		m, _ := v.(map[string]any)
		zone, _ := m["zone"].(string)
		paths := map[string][]string{}
		pm, _ := m["paths"].(map[string]any)
		for p, list := range pm {
			items, ok := list.([]any)
			if !ok {
				t.Fatalf("%s %s: callers must be a list ([] for none)", name, p)
			}
			paths[p] = []string{}
			for _, it := range items {
				s, _ := it.(string)
				paths[p] = append(paths[p], s)
			}
		}
		c.Services[name] = struct {
			Zone  string
			Paths map[string][]string
		}{zone, paths}
	}
	return c
}

// matches is the same rule as service-kit's Callers.matches: `*` is one segment, a final `**`
// is one or more segments.
func matches(pattern, path string) bool {
	ps, xs := strings.Split(strings.Trim(pattern, "/"), "/"), strings.Split(strings.Trim(path, "/"), "/")
	for i, p := range ps {
		if p == "**" && i == len(ps)-1 {
			return len(xs) > i
		}
		if i >= len(xs) || (p != "*" && p != xs[i]) {
			return false
		}
	}
	return len(ps) == len(xs)
}

func (c callersFile) allows(service, path, caller string) bool {
	for p, list := range c.Services[service].Paths {
		if !matches(p, path) {
			continue
		}
		for _, x := range list {
			if x == caller {
				return true
			}
		}
	}
	return false
}

// platformWorkloads are callers that are not FacePal services: they run from platform charts,
// outside the zones' namespaces, with an ID SPIRE gives them by name (ADR-0053). Each maps to the
// file that deploys it. The FacePal-chart admission policy does not cover them: Envoy's pods are
// in envoy-gateway-system, the models' and the feature server's in ml.
var platformWorkloads = map[string]string{
	"envoy":                "../platform/edge/manifests/gateway.yaml",
	"risk-model":           "../platform/charts/risk-model/templates/inferenceservice.yaml",
	"feast-feature-server": "../platform/images/workload-proxy/Dockerfile",
}

// workloads are the service accounts that exist: one per service folder, plus the cell router.
func workloads(t *testing.T) map[string]bool {
	t.Helper()
	entries, err := os.ReadDir("../services")
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]bool{}
	for _, e := range entries {
		if e.IsDir() {
			out[e.Name()] = true
		}
	}
	for name, file := range platformWorkloads {
		if _, err := os.Stat(file); err != nil {
			t.Errorf("platform workload %s: %v", name, err)
		}
		out[name] = true
	}
	return out
}

func TestW4_07EveryCallerAndServiceInTheCallersFileExists(t *testing.T) {
	c, known := loadCallers(t), workloads(t)
	for name, s := range c.Services {
		if _, platform := platformWorkloads[name]; !known[name] || platform && s.Zone != "ml" {
			t.Errorf("callers.yaml names service %s, which has no folder in services/", name)
		}
		if s.Zone != "cell" && s.Zone != "pci" && s.Zone != "edge" && s.Zone != "ml" {
			t.Errorf("%s: zone %q is not cell, pci, edge or ml", name, s.Zone)
		}
		for p, list := range s.Paths {
			if !strings.HasPrefix(p, "/") || strings.Contains(p, "//") || strings.Contains(p, "**/") {
				t.Errorf("%s: path %s is not a valid pattern", name, p)
			}
			for _, x := range list {
				if !callerName.MatchString(x) || !known[strings.SplitN(x, "/", 2)[1]] {
					t.Errorf("%s %s: caller %s is not <zone>/<service>", name, p, x)
				}
			}
		}
	}
}

// operationPaths maps operationId to its path as the service sees it.
func operationPaths(t *testing.T, spec, base string) map[string]string {
	t.Helper()
	out := map[string]string{}
	paths, _ := load(t, spec)["paths"].(map[string]any)
	for p, item := range paths {
		ops, _ := item.(map[string]any)
		for _, op := range ops {
			m, ok := op.(map[string]any)
			if !ok {
				continue
			}
			if id, ok := m["operationId"].(string); ok {
				out[id] = base + regexp.MustCompile(`\{[^}]+\}`).ReplaceAllString(p, "x")
			}
		}
	}
	return out
}

func TestW4_07EveryServiceTheCellRouterSendsToAcceptsIt(t *testing.T) {
	c := loadCallers(t)
	owners := load(t, "../services/cell-router/owners.yaml")
	specs := map[string]struct{ file, base string }{
		"payment-v1":  {"openapi/payment-v1.yaml", ""},
		"merchant-v1": {"openapi/merchant-v1.yaml", ""},
		"gateway-v1":  {"openapi/gateway-v1.yaml", "/v1"},
	}
	checked := 0
	for api, s := range specs {
		routes, _ := owners[api].(map[string]any)
		for op, path := range operationPaths(t, s.file, s.base) {
			svc, ok := routes[op].(string)
			if !ok {
				svc, _ = routes["*"].(string)
			}
			if svc == "" {
				continue
			}
			checked++
			if !c.allows(svc, path, "edge/cell-router") {
				t.Errorf("%s %s goes to %s at %s, which does not accept edge/cell-router", api, op, svc, path)
			}
		}
	}
	if checked < 40 {
		t.Fatalf("only %d routed operations checked", checked)
	}
}

func TestW4_07EveryServiceGatewayApiSendsToAcceptsIt(t *testing.T) {
	c := loadCallers(t)
	ups := load(t, "../services/gateway-api/upstreams.yaml")
	ops := operationPaths(t, "openapi/gateway-v1.yaml", "/v1")
	names := make([]string, 0, len(ups))
	for op := range ups {
		names = append(names, op)
	}
	sort.Strings(names)
	for _, op := range names {
		m, _ := ups[op].(map[string]any)
		svc, _ := m["service"].(string)
		prefix, _ := m["prefix"].(string)
		path, ok := ops[op]
		if !ok {
			continue // gateway_test.go checks the operation names
		}
		full := strings.TrimRight(prefix, "/") + path
		if !c.allows(svc, full, "cell/gateway-api") {
			t.Errorf("gateway-api sends %s to %s at %s, which does not accept cell/gateway-api", op, svc, full)
		}
	}
	if len(names) < 40 {
		t.Fatalf("only %d upstreams checked", len(names))
	}
}

func TestW4_07PathMatchingIsBySegment(t *testing.T) {
	for _, tc := range []struct {
		p, path string
		want    bool
	}{
		{"/v1/**", "/v1/payments/x", true},
		{"/v1/**", "/v1", false},
		{"/v1/**", "/v10/payments", false},
		{"/internal/v1/payments", "/internal/v1/payments/x", false},
		{"/internal/v1/payments/*/hold-decisions", "/internal/v1/payments/p1/hold-decisions", true},
		{"/internal/v1/payments/*/hold-decisions", "/internal/v1/payments/a/b/hold-decisions", false},
	} {
		if got := matches(tc.p, tc.path); got != tc.want {
			t.Errorf("matches(%s, %s) = %v", tc.p, tc.path, got)
		}
	}
}

// W4-07: in a cluster, Kyverno refuses a pod of any workload the callers file names, as a server
// or as a caller, that comes without its SVID; the policy's list is this file's names.
func TestW4_07TheAdmissionPolicyCoversEveryWorkloadInTheCallersFile(t *testing.T) {
	c := loadCallers(t)
	want := map[string]bool{}
	for name, s := range c.Services {
		if _, platform := platformWorkloads[name]; !platform {
			want[name] = true
		}
		for _, list := range s.Paths {
			for _, caller := range list {
				_, svc, _ := strings.Cut(caller, "/")
				if _, platform := platformWorkloads[svc]; !platform {
					want[svc] = true
				}
			}
		}
	}
	raw, err := os.ReadFile("../platform/security/kyverno/policies/require-workload-identity.yaml")
	if err != nil {
		t.Fatal(err)
	}
	m := regexp.MustCompile(`app\.kubernetes\.io/name[^\n]*\n\s*operator: AnyIn\n\s*value: \[([^\]]*)\]`).FindSubmatch(raw)
	if m == nil {
		t.Fatal("require-workload-identity.yaml names no workloads (app.kubernetes.io/name AnyIn [...])")
	}
	got := map[string]bool{}
	for _, s := range strings.Split(string(m[1]), ",") {
		got[strings.TrimSpace(s)] = true
	}
	var missing, extra []string
	for s := range want {
		if !got[s] {
			missing = append(missing, s)
		}
	}
	for s := range got {
		if !want[s] {
			extra = append(extra, s)
		}
	}
	sort.Strings(missing)
	sort.Strings(extra)
	if len(missing)+len(extra) > 0 {
		t.Errorf("the admission policy and callers.yaml disagree: missing %v, not in the callers file %v", missing, extra)
	}
}

// W4-15: the cell router answers the edge's Envoy only, on every path Envoy sends it (the
// generated HTTPRoutes), so a foothold elsewhere in the edge cannot pose as Envoy and forge the
// headers the router trusts from it (X-Forwarded-Client-Cert, X-FacePal-API).
func TestW4_15TheRouterAnswersOnlyTheEdgesEnvoyOnEveryRoutedPath(t *testing.T) {
	c := loadCallers(t)
	r, ok := c.Services["cell-router"]
	if !ok || r.Zone != "edge" {
		t.Fatalf("callers.yaml has no cell-router in the edge zone")
	}
	for p, list := range r.Paths {
		if len(list) != 1 || list[0] != "edge/envoy" {
			t.Errorf("cell-router %s: callers %v, want only edge/envoy", p, list)
		}
	}
	raw, err := os.ReadFile("../platform/edge/generated/httproutes.yaml")
	if err != nil {
		t.Fatal(err)
	}
	routed := regexp.MustCompile(`path: \{ type: (PathPrefix|Exact|RegularExpression), value: "([^"]+)"`).FindAllStringSubmatch(string(raw), -1)
	if len(routed) == 0 {
		t.Fatal("no paths in the generated routes")
	}
	for _, m := range routed {
		// A sample path for each route: a regular expression's parameters become one segment.
		path := strings.NewReplacer("^", "", "$", "", "[^/]+", "x", "\\", "").Replace(m[2])
		if !c.allows("cell-router", path, "edge/envoy") {
			t.Errorf("Envoy routes %s (%s) to the router, which callers.yaml does not allow", m[2], path)
		}
	}
}

// libs/go/workload embeds this folder's callers.yaml through callers.go, so a Go image that
// builds a workload-TLS binary must copy both into its build stage, or it does not build.
func TestW4_07EveryGoImageWithWorkloadTLSCarriesTheCallersFile(t *testing.T) {
	const lib = `"github.com/abuwalid1998/facepal-gateway/libs/go/workload"`
	dockerfiles, _ := filepath.Glob("../*/*/Dockerfile")
	more, _ := filepath.Glob("../platform/images/*/Dockerfile")
	dockerfiles = append(dockerfiles, more...)
	checked := 0
	for _, df := range dockerfiles {
		dir := filepath.Dir(df)
		sources, _ := filepath.Glob(filepath.Join(dir, "*.go"))
		uses := false
		for _, src := range sources {
			if strings.HasSuffix(src, "_test.go") {
				continue
			}
			b, err := os.ReadFile(src)
			if err != nil {
				t.Fatal(err)
			}
			if strings.Contains(string(b), lib) {
				uses = true
			}
		}
		if !uses {
			continue
		}
		checked++
		b, err := os.ReadFile(df)
		if err != nil {
			t.Fatal(err)
		}
		stages := regexp.MustCompile(`(?m)^FROM `).Split(string(b), -1)
		if len(stages) < 3 {
			t.Errorf("%s has no separate build stage", df)
			continue
		}
		build := stages[1] // the build stage
		if !regexp.MustCompile(`(?m)^COPY contracts/callers\.go contracts/callers\.yaml \./contracts/$`).MatchString(build) {
			t.Errorf("%s builds with libs/go/workload but does not copy contracts/callers.go and callers.yaml into its build stage", df)
		}
	}
	if checked < 5 {
		t.Fatalf("only %d Go images with workload TLS found; the search is broken", checked)
	}
}
