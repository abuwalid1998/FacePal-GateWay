// Package chaos checks the stage W failure experiments (W.2, ADR-0051) without a cluster: every
// failure the stage card names has one, each checks the targets it must hold, the metrics they
// read are ones the services publish, and Argo CD can never start one by itself.
package chaos

import (
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

type engine struct {
	Kind     string `yaml:"kind"`
	Metadata struct {
		Name      string            `yaml:"name"`
		Namespace string            `yaml:"namespace"`
		Labels    map[string]string `yaml:"labels"`
	} `yaml:"metadata"`
	Spec struct {
		ChaosServiceAccount string `yaml:"chaosServiceAccount"`
		Experiments         []struct {
			Name string `yaml:"name"`
			Spec struct {
				Components struct {
					Env []struct{ Name, Value string } `yaml:"env"`
				} `yaml:"components"`
				Probe []probe `yaml:"probe"`
			} `yaml:"spec"`
		} `yaml:"experiments"`
	} `yaml:"spec"`
}

type probe struct {
	Name          string `yaml:"name"`
	Type          string `yaml:"type"`
	Mode          string `yaml:"mode"`
	RunProperties struct {
		InitialDelay string `yaml:"initialDelay"`
	} `yaml:"runProperties"`
	Inputs struct {
		Query      string `yaml:"query"`
		Comparator struct {
			Criteria string `yaml:"criteria"`
			Value    string `yaml:"value"`
		} `yaml:"comparator"`
	} `yaml:"promProbe/inputs"`
}

func engines(t *testing.T) map[string]engine {
	t.Helper()
	files, _ := filepath.Glob("experiments/*.yaml")
	out := map[string]engine{}
	for _, f := range files {
		raw, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		var e engine
		if err := yaml.Unmarshal(raw, &e); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		failure := e.Metadata.Labels["facepal.io/failure"]
		if _, dup := out[failure]; dup {
			t.Fatalf("two experiments for %q failure", failure)
		}
		out[failure] = e
	}
	return out
}

func env(e engine, name string) string {
	for _, v := range e.Spec.Experiments[0].Spec.Components.Env {
		if v.Name == name {
			return v.Value
		}
	}
	return ""
}

func seconds(t *testing.T, s string) int {
	t.Helper()
	n, err := strconv.Atoi(strings.TrimSuffix(s, "s"))
	if err != nil {
		t.Fatalf("not seconds: %q", s)
	}
	return n
}

func TestW2EveryFailureTheStageNamesHasOneExperiment(t *testing.T) {
	got := engines(t)
	for _, failure := range []string{"pod", "node", "cell", "site"} {
		e, ok := got[failure]
		if !ok {
			t.Errorf("no experiment for %s loss", failure)
			continue
		}
		if e.Kind != "ChaosEngine" || e.Metadata.Namespace != "litmus" || e.Spec.ChaosServiceAccount != "litmus-admin" {
			t.Errorf("%s: must be a ChaosEngine in litmus run as litmus-admin", e.Metadata.Name)
		}
		if len(e.Spec.Experiments) != 1 {
			t.Errorf("%s: one experiment per engine, so each failure is judged alone", e.Metadata.Name)
		}
	}
	if len(got) != 4 {
		t.Errorf("experiments for %d failures, want 4", len(got))
	}
}

func TestW2EveryExperimentChecksThatNoPaymentIsLeftUnknown(t *testing.T) {
	for failure, e := range engines(t) {
		var found bool
		for _, p := range e.Spec.Experiments[0].Spec.Probe {
			if p.Mode == "EOT" && strings.Contains(p.Inputs.Query, `facepal_payments_in_state{`) &&
				strings.Contains(p.Inputs.Query, `state="UNKNOWN"`) && p.Inputs.Comparator.Criteria == "==" && p.Inputs.Comparator.Value == "0" {
				found = true
				// Every replica reports the same database count: sum would multiply it.
				if !strings.HasPrefix(p.Inputs.Query, "max(") {
					t.Errorf("%s loss: aggregate the state gauge with max, not %q", failure, p.Inputs.Query)
				}
			}
		}
		if !found {
			t.Errorf("%s loss: no end-of-test probe that no payment is left UNKNOWN", failure)
		}
	}
}

func TestSD412EveryExperimentHoldsTheApprovalTargetsWhileItRuns(t *testing.T) {
	for failure, e := range engines(t) {
		var success bool
		for _, p := range e.Spec.Experiments[0].Spec.Probe {
			if p.Mode != "EOT" && strings.Contains(p.Inputs.Query, `uri="/v1/payment-requests/{requestId}/approval"`) &&
				p.Inputs.Comparator.Criteria == ">=" && p.Inputs.Comparator.Value == "0.999" {
				success = true
			}
		}
		if !success {
			t.Errorf("%s loss: no probe that approvals keep succeeding (>= 99.9%%) during the failure", failure)
		}
	}
	// Within a cell, pods and nodes come and go without the payer noticing: the latency target too.
	for _, failure := range []string{"pod", "node"} {
		var p95, unknown bool
		for _, p := range engines(t)[failure].Spec.Experiments[0].Spec.Probe {
			if strings.HasPrefix(p.Inputs.Query, "histogram_quantile(0.95") && p.Inputs.Comparator.Value == "0.3" {
				p95 = true
			}
			if strings.Contains(p.Inputs.Query, "facepal_payments_oldest_unknown_seconds") && p.Inputs.Comparator.Value == "60" {
				unknown = true
			}
		}
		if !p95 || !unknown {
			t.Errorf("%s loss: want the approval p95 < 300 ms and the 60 s unknown probes (p95 %v, unknown %v)", failure, p95, unknown)
		}
	}
}

func TestSD412SiteLossIsJudgedAtTheRecoveryTimeObjective(t *testing.T) {
	e := engines(t)["site"]
	if d := seconds(t, env(e, "TOTAL_CHAOS_DURATION")); d <= 300 {
		t.Errorf("the site must stay lost longer than the 5 minute RTO, got %d s", d)
	}
	var judged bool
	for _, p := range e.Spec.Experiments[0].Spec.Probe {
		if p.Mode == "OnChaos" && p.Inputs.Comparator.Value == "0.999" {
			if d := seconds(t, p.RunProperties.InitialDelay); d > 300 {
				t.Errorf("recovery is checked after %d s; the RTO is 300 s", d)
			}
			if !strings.Contains(p.Inputs.Query, `site="site-a"`) {
				t.Errorf("recovery must be measured at the surviving site: %q", p.Inputs.Query)
			}
			judged = true
		}
	}
	if !judged {
		t.Error("site loss: no probe that approvals recovered while the site is still lost")
	}
}

// The probes read metrics by name; a renamed metric would make them read nothing, and a
// comparison with no data fails in confusing ways. Each facepal_ metric must be one a service
// registers.
func TestW2ProbesReadOnlyMetricsTheServicesPublish(t *testing.T) {
	metric := regexp.MustCompile(`facepal_[a-z_]+`)
	used := map[string]bool{}
	for _, e := range engines(t) {
		for _, p := range e.Spec.Experiments[0].Spec.Probe {
			for _, m := range metric.FindAllString(p.Inputs.Query, -1) {
				used[m] = true
			}
		}
	}
	if len(used) == 0 {
		t.Fatal("no probe reads a FacePal metric")
	}
	var sources strings.Builder
	_ = filepath.WalkDir("../../services", func(path string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() && strings.Contains(path, "/src/main/") && strings.HasSuffix(path, ".kt") {
			raw, _ := os.ReadFile(path)
			sources.Write(raw)
		}
		return nil
	})
	for m := range used {
		if !strings.Contains(sources.String(), `"`+m+`"`) {
			t.Errorf("no service registers %s", m)
		}
	}
}

// Argo CD installs Litmus and nothing else: a sync or a self-heal must never start a failure,
// and the clusters it installs on are the ones that allow chaos, never production.
func TestW2ArgoCDNeverStartsAnExperimentAndNeverReachesProduction(t *testing.T) {
	raw, err := os.ReadFile("../bootstrap/applicationsets/chaos.yaml")
	if err != nil {
		t.Fatal(err)
	}
	var set struct {
		Spec struct {
			Generators []struct {
				Clusters struct {
					Selector struct {
						MatchLabels      map[string]string `yaml:"matchLabels"`
						MatchExpressions []struct {
							Key, Operator string
							Values        []string
						} `yaml:"matchExpressions"`
					} `yaml:"selector"`
				} `yaml:"clusters"`
			} `yaml:"generators"`
			Template struct {
				Spec struct {
					Project string `yaml:"project"`
					Sources []struct {
						RepoURL        string `yaml:"repoURL"`
						Chart          string `yaml:"chart"`
						TargetRevision string `yaml:"targetRevision"`
						Path           string `yaml:"path"`
					} `yaml:"sources"`
					Destination struct{ Namespace string } `yaml:"destination"`
				} `yaml:"spec"`
			} `yaml:"template"`
		} `yaml:"spec"`
	}
	if err := yaml.Unmarshal(raw, &set); err != nil {
		t.Fatal(err)
	}
	if len(set.Spec.Generators) != 1 {
		t.Fatalf("one cluster generator, got %d", len(set.Spec.Generators))
	}
	sel := set.Spec.Generators[0].Clusters.Selector
	if sel.MatchLabels["facepal.io/chaos"] != "allowed" {
		t.Error("only clusters labelled facepal.io/chaos=allowed")
	}
	var notProduction bool
	for _, x := range sel.MatchExpressions {
		if x.Key == "facepal.io/env" && x.Operator == "NotIn" && len(x.Values) == 1 && x.Values[0] == "production" {
			notProduction = true
		}
	}
	if !notProduction {
		t.Error("the selector must exclude facepal.io/env=production")
	}
	spec := set.Spec.Template.Spec
	if spec.Project != "chaos" || spec.Destination.Namespace != "litmus" {
		t.Errorf("project %q namespace %q, want chaos and litmus", spec.Project, spec.Destination.Namespace)
	}
	pinned := regexp.MustCompile(`^\d+\.\d+\.\d+$`)
	for _, s := range spec.Sources {
		if s.Chart != "" && !pinned.MatchString(s.TargetRevision) {
			t.Errorf("chart %s must be pinned, got %q", s.Chart, s.TargetRevision)
		}
		if s.Path != "" && s.Path != "platform/chaos/rbac" {
			t.Errorf("Argo CD may sync only platform/chaos/rbac from this repository, not %q", s.Path)
		}
	}
	// The RBAC it syncs holds no ChaosEngine either.
	rbac, err := os.ReadFile("rbac/litmus-admin.yaml")
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(rbac), "kind: ChaosEngine") {
		t.Error("rbac/ must not hold a ChaosEngine")
	}
	if regexp.MustCompile(`resources:\s*\[[^\]]*\bsecrets\b`).Match(rbac) {
		t.Error("litmus-admin must not read secrets")
	}
}
