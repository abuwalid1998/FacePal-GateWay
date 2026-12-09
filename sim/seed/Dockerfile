# Seed job for the local stack. Build context: repository root.
FROM golang:1.24-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY libs/go ./libs/go
COPY sim ./sim
RUN CGO_ENABLED=0 go build -o /seed ./sim/seed/cmd/seed

FROM gcr.io/distroless/static-debian12:nonroot
WORKDIR /data
COPY --from=build /seed /seed
COPY tenants ./tenants
COPY sim/seed/data ./sim/seed/data
COPY contracts/events ./contracts/events
ENV FACEPAL_ROOT=/data
ENTRYPOINT ["/seed"]
