package main

import (
	"bytes"
	"flag"
	"fmt"
	"os"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

var update = flag.Bool("update", false, "rewrite platform/edge/generated/httproutes.yaml")

const routesFile = "../../platform/edge/generated/httproutes.yaml"

func TestEnvoyRoutesAreCurrent(t *testing.T) {
	specs, err := LoadSpecs("../../contracts/openapi")
	if err != nil {
		t.Fatal(err)
	}
	want := RenderEnvoyRoutes(specs)
	if *update {
		if err := os.WriteFile(routesFile, want, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	got, err := os.ReadFile(routesFile)
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("%s is out of date with the contracts: run go test ./services/cell-router -run TestEnvoyRoutesAreCurrent -update", routesFile)
	}
	// Every operation of every contract appears exactly once, and Gateway API limits hold.
	dec := yaml.NewDecoder(bytes.NewReader(got))
	total := 0
	for {
		var route struct {
			Metadata struct{ Name string }
			Spec     struct {
				Rules []struct {
					Matches []any `yaml:"matches"`
				}
			}
		}
		if err := dec.Decode(&route); err != nil {
			break
		}
		for _, r := range route.Spec.Rules {
			if len(r.Matches) > 64 {
				t.Fatalf("%s: %d matches in one rule (Gateway API max 64)", route.Metadata.Name, len(r.Matches))
			}
			total += len(r.Matches)
		}
	}
	if total != 18+5+62 { // gateway-v1 gained the settings history and connection test (ADR-0077)
		t.Fatalf("%d matches, want 85", total)
	}
	if !strings.Contains(string(got), `sectionName: partners`) {
		t.Fatal("no API is served on the mTLS listener")
	}
}

// W4-15 (ADR-0053): every rule Envoy sends to the router reaches it over mutual TLS, on the
// port the router serves workload TLS on. Envoy Gateway names a rule's cluster
// httproute/<namespace>/<route>/rule/<index>; router-mtls.yaml patches each of them, and checks
// only the router's SPIFFE ID.
func TestEveryRouteToTheRouterIsMutualTLS(t *testing.T) {
	type route struct {
		Metadata struct{ Name, Namespace string }
		Spec     struct {
			Rules []struct {
				BackendRefs []struct {
					Name string
					Port int
				} `yaml:"backendRefs"`
			}
		}
	}
	raw, err := os.ReadFile(routesFile)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]bool{}
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	for {
		var r route
		if err := dec.Decode(&r); err != nil {
			break
		}
		for i, rule := range r.Spec.Rules {
			for _, b := range rule.BackendRefs {
				if b.Name != "cell-router" {
					continue
				}
				if b.Port != 8080 {
					t.Errorf("%s rule %d: the router's port is %d, want 8080 (https)", r.Metadata.Name, i, b.Port)
				}
				want[fmt.Sprintf("httproute/%s/%s/rule/%d", r.Metadata.Namespace, r.Metadata.Name, i)] = true
			}
		}
	}
	if len(want) == 0 {
		t.Fatal("no route sends to the cell router")
	}
	var policy struct {
		Spec struct {
			JSONPatches []struct {
				Name      string
				Operation struct {
					Op, Path string
					Value    any
				}
			} `yaml:"jsonPatches"`
		}
	}
	raw, err = os.ReadFile("../../platform/edge/manifests/router-mtls.yaml")
	if err != nil {
		t.Fatal(err)
	}
	if err := yaml.Unmarshal(raw, &policy); err != nil {
		t.Fatal(err)
	}
	got := map[string]bool{}
	for _, p := range policy.Spec.JSONPatches {
		if p.Operation.Path != "/transport_socket" {
			continue
		}
		got[p.Name] = true
		v, _ := yaml.Marshal(p.Operation.Value)
		for _, must := range []string{"spiffe://facepal.sandbox/ns/edge/sa/cell-router", "tls_certificate_sds_secret_configs", "TLSv1_3", "cluster_name: spire_agent"} {
			if !strings.Contains(string(v), must) {
				t.Errorf("%s: the TLS settings lack %s", p.Name, must)
			}
		}
	}
	for c := range want {
		if !got[c] {
			t.Errorf("%s goes to the router without mutual TLS", c)
		}
	}
	for c := range got {
		if !want[c] {
			t.Errorf("router-mtls.yaml patches %s, which no route has", c)
		}
	}
}
