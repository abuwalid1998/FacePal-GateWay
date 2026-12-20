# Build context: repository root. Tenants and contracts are baked in, so a tenant change is a
# reviewed commit and a new signed image, never a live edit.
FROM golang:1.24-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY libs/go ./libs/go
COPY contracts/callers.go contracts/callers.yaml ./contracts/
COPY services/cell-router ./services/cell-router
RUN CGO_ENABLED=0 go build -trimpath -o /cell-router ./services/cell-router

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /cell-router /cell-router
COPY tenants /etc/facepal/tenants
COPY contracts/openapi /etc/facepal/contracts
COPY services/cell-router/owners.yaml /etc/facepal/owners.yaml
EXPOSE 8080
ENTRYPOINT ["/cell-router"]
