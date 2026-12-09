# Build from the repository root: docker build -f templates/go-service/Dockerfile .
FROM golang:1.24 AS build
WORKDIR /src
COPY go.mod go.sum* ./
COPY libs/go libs/go
COPY templates/go-service templates/go-service
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/app ./templates/go-service

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/app /app
USER nonroot
EXPOSE 8080
ENTRYPOINT ["/app"]
