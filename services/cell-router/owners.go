package main

import (
	"fmt"
	"net/url"
	"os"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

// Owners maps API name and operation ID to the service that serves it ("*" covers a whole API).
type Owners map[string]map[string]string

var serviceName = regexp.MustCompile(`^[a-z][a-z0-9-]{1,30}[a-z0-9]$`)

// LoadOwners reads owners.yaml and checks that every operation of every spec has an owner.
func LoadOwners(path string, specs map[string]*Spec) (Owners, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var o Owners
	if err := yaml.Unmarshal(b, &o); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	for api, ops := range o {
		for op, svc := range ops {
			if !serviceName.MatchString(svc) {
				return nil, fmt.Errorf("%s: %s.%s: bad service name %q", path, api, op, svc)
			}
			if op != "*" && !hasOp(specs[api], op) {
				return nil, fmt.Errorf("%s: %s.%s is not an operation of the contract", path, api, op)
			}
		}
	}
	for api, spec := range specs {
		for _, op := range spec.Ops {
			if o.Service(api, op.ID) == "" {
				return nil, fmt.Errorf("%s: operation %s.%s has no owning service", path, api, op.ID)
			}
		}
	}
	return o, nil
}

func hasOp(spec *Spec, id string) bool {
	if spec == nil {
		return false
	}
	for _, op := range spec.Ops {
		if op.ID == id {
			return true
		}
	}
	return false
}

// Service returns the owner of an operation, or "".
func (o Owners) Service(api, op string) string {
	if s := o[api][op]; s != "" {
		return s
	}
	return o[api]["*"]
}

// serviceURL fills "{service}" and "{cell}" in a host template such as
// "{service}.{cell}.svc.cluster.local:8080".
func serviceURL(scheme, hostTemplate, service, cell string) (*url.URL, error) {
	host := strings.NewReplacer("{service}", service, "{cell}", cell).Replace(hostTemplate)
	u, err := url.Parse(scheme + "://" + host)
	if err != nil || u.Host == "" || strings.ContainsAny(u.Host, "{}") {
		return nil, fmt.Errorf("SERVICE_HOST: bad template %q", hostTemplate)
	}
	return u, nil
}
