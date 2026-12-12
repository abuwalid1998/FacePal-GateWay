package main

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"sort"
	"strings"

	"gopkg.in/yaml.v3"
)

// Operation is what the gateway checks for one gateway-v1 operation. Actor and Checker come
// from the contract (which operations carry X-FacePal-Actor and X-FacePal-Checker); Makers and
// Checkers are the standard roles that may make and check it, from the dashboard policy's
// action table (services/dashboard-bff/policy/data.json). An operation that needs an actor but
// names no makers is refused: the policy has not given it to anyone yet.
//
// CheckerOptional (ADR-0042): the contract's X-FacePal-Checker is optional (CheckerOptional
// parameter) and some action on the operation has no checker. The gateway then checks a checker
// header whenever one is sent and forwards without one otherwise; the owning service refuses
// the changes that need one. Where every action on such an operation has a checker, it is
// required as usual.
type Operation struct {
	Method          string   `json:"method"`
	Path            string   `json:"path"`
	Actor           bool     `json:"actor"`
	Checker         bool     `json:"checker"`
	CheckerOptional bool     `json:"checker_optional,omitempty"`
	Makers          []string `json:"makers,omitempty"`
	Checkers        []string `json:"checkers,omitempty"`
}

// operations.json is generated: go test ./services/gateway-api -run TestOperationsAreCurrent -update
//
//go:embed operations.json
var operationsJSON []byte

func loadOperations() (map[string]Operation, error) {
	var ops map[string]Operation
	if err := json.Unmarshal(operationsJSON, &ops); err != nil {
		return nil, err
	}
	return ops, nil
}

// buildOperations derives the table from the contract and the policy data.
func buildOperations(contract, policyData []byte) (map[string]Operation, error) {
	var spec struct {
		Paths map[string]map[string]struct {
			OperationID string `yaml:"operationId"`
			Parameters  []struct {
				Ref string `yaml:"$ref"`
			} `yaml:"parameters"`
		} `yaml:"paths"`
	}
	if err := yaml.Unmarshal(contract, &spec); err != nil {
		return nil, err
	}
	ops := map[string]Operation{}
	optional := map[string]bool{} // the contract's checker header is optional
	for path, methods := range spec.Paths {
		for method, op := range methods {
			if op.OperationID == "" {
				continue
			}
			o := Operation{Method: strings.ToUpper(method), Path: path}
			for _, p := range op.Parameters {
				switch {
				case strings.HasSuffix(p.Ref, "/Actor"):
					o.Actor = true
				case strings.HasSuffix(p.Ref, "/Checker"):
					o.Checker = true
				case strings.HasSuffix(p.Ref, "/CheckerOptional"):
					o.Checker = true
					optional[op.OperationID] = true
				}
			}
			ops[op.OperationID] = o
		}
	}
	var data struct {
		Facepal struct {
			Tables struct {
				Actions map[string]struct {
					Operation *string  `json:"operation"`
					Makers    []string `json:"makers"`
					Checkers  []string `json:"checkers"`
				} `json:"actions"`
			} `json:"dashboard_tables"`
		} `json:"facepal"`
	}
	if err := json.Unmarshal(policyData, &data); err != nil {
		return nil, err
	}
	for name, a := range data.Facepal.Tables.Actions {
		if a.Operation == nil {
			continue
		}
		o, ok := ops[*a.Operation]
		if !ok {
			return nil, fmt.Errorf("policy action %s names %s, which gateway-v1 does not have", name, *a.Operation)
		}
		if !o.Actor {
			return nil, fmt.Errorf("policy action %s runs %s, which carries no X-FacePal-Actor", name, *a.Operation)
		}
		if !optional[*a.Operation] && o.Checker != (len(a.Checkers) > 0) {
			return nil, fmt.Errorf("policy action %s and gateway-v1 %s disagree on the checker", name, *a.Operation)
		}
		if optional[*a.Operation] && len(a.Checkers) == 0 {
			o.CheckerOptional = true
		}
		o.Makers = union(o.Makers, a.Makers)
		o.Checkers = union(o.Checkers, a.Checkers)
		ops[*a.Operation] = o
	}
	return ops, nil
}

func union(a, b []string) []string {
	set := map[string]bool{}
	for _, x := range append(append([]string{}, a...), b...) {
		set[x] = true
	}
	out := make([]string, 0, len(set))
	for x := range set {
		out = append(out, x)
	}
	sort.Strings(out)
	return out
}

func contains(list []string, v string) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}
