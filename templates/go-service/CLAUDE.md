# templates/go-service

Purpose: the starting point for every Go service (edge plug-ins, notifications, simulators,
connector). `make new-service NAME=x LANG=go` copies it to `services/x`.

Built in: masked JSON logs (`libs/go/logging`, matching platform/logging/mask.yaml), W3C trace
context, Idempotency-Key on writes, RFC 9457 problems (`libs/go/httpkit`), `/healthz` and
`/readyz`, graceful shutdown, distroless non-root image.

Commands: `go test ./templates/go-service/...`, `go run ./templates/go-service`.
