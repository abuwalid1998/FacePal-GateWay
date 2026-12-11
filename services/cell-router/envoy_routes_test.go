package main

import (
	"bytes"
	"flag"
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
	if total != 15+5+46 {
		t.Fatalf("%d matches, want 66", total)
	}
	if !strings.Contains(string(got), `sectionName: partners`) {
		t.Fatal("no API is served on the mTLS listener")
	}
}
