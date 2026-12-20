# Build from the repository root: docker build -f services/gateway-api/Dockerfile .
FROM golang:1.24 AS build
WORKDIR /src
COPY go.mod go.sum* ./
COPY libs/go libs/go
COPY contracts/callers.go contracts/callers.yaml ./contracts/
COPY services/gateway-api services/gateway-api
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/app ./services/gateway-api

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/app /app
USER nonroot
EXPOSE 8080
ENTRYPOINT ["/app"]
