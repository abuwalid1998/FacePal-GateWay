package main

import (
	"fmt"
	"sort"
	"strings"
)

// API hostnames per environment. They match the contracts' sandbox servers.
var apiHosts = map[string]string{
	"payment-v1":  "sandbox.api.facepal.example",
	"merchant-v1": "sandbox.merchant.api.facepal.example",
	"gateway-v1":  "sandbox.gateway.facepal.example",
}

// Which Gateway listeners an API is served on: partners is the mTLS listener (banks, terminals).
var apiListeners = map[string][]string{
	"payment-v1":  {"public", "partners"},
	"merchant-v1": {"public", "partners"},
	"gateway-v1":  {"public"},
}

// RenderEnvoyRoutes writes one HTTPRoute per API with an explicit match for every contract
// operation, so Envoy answers 404 for anything else before it reaches the router.
func RenderEnvoyRoutes(specs map[string]*Spec) []byte {
	var b strings.Builder
	b.WriteString("# GENERATED from contracts/openapi by services/cell-router (go test ./services/cell-router -run TestEnvoyRoutesAreCurrent -update).\n# Do not edit by hand.\n")
	names := make([]string, 0, len(specs))
	for n := range specs {
		names = append(names, n)
	}
	sort.Strings(names)
	for _, name := range names {
		spec := specs[name]
		ops := append([]*Op(nil), spec.Ops...)
		sort.Slice(ops, func(i, j int) bool {
			if ops[i].Template != ops[j].Template {
				return ops[i].Template < ops[j].Template
			}
			return ops[i].Method < ops[j].Method
		})
		fmt.Fprintf(&b, "---\napiVersion: gateway.networking.k8s.io/v1\nkind: HTTPRoute\nmetadata:\n  name: %s\n  namespace: edge\n  labels: { facepal.io/api: %s }\nspec:\n", name, name)
		b.WriteString("  parentRefs:\n")
		for _, l := range apiListeners[name] {
			fmt.Fprintf(&b, "    - { name: facepal, sectionName: %s }\n", l)
		}
		fmt.Fprintf(&b, "  hostnames: [%q]\n  rules:\n    - matches:\n", apiHosts[name])
		for _, op := range ops {
			kind, value := "Exact", op.Template
			if strings.Contains(op.Template, "{") {
				kind, value = "RegularExpression", templatePattern(op.Template)
			}
			fmt.Fprintf(&b, "        - { method: %s, path: { type: %s, value: %q } }  # %s\n", op.Method, kind, value, op.ID)
		}
		fmt.Fprintf(&b, "      filters:\n        - type: RequestHeaderModifier\n          requestHeaderModifier:\n            set: [{ name: X-FacePal-API, value: %s }]\n", name)
		// https: Envoy presents its SVID to the router (platform/edge/manifests/router-mtls.yaml, ADR-0053).
		b.WriteString("      backendRefs:\n        - { name: cell-router, port: 8080 }\n")
	}
	return []byte(b.String())
}
