package contracts

import _ "embed"

// CallersYAML is contracts/callers.yaml (ADR-0052): which workloads may call which paths of each
// service. Go services enforce the copy they were built with, through libs/go/workload.
//
//go:embed callers.yaml
var CallersYAML []byte
