# Build context: repository root. The callers file is compiled into the binary (contracts/callers.go),
# so a change to who may call the model is a reviewed commit and a new signed image (ADR-0054).
FROM golang:1.24-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY libs/go ./libs/go
COPY contracts/callers.go contracts/callers.yaml ./contracts/
COPY platform/images/workload-proxy ./platform/images/workload-proxy
RUN CGO_ENABLED=0 go build -trimpath -o /workload-proxy ./platform/images/workload-proxy

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /workload-proxy /workload-proxy
EXPOSE 8443 8081
ENTRYPOINT ["/workload-proxy"]
