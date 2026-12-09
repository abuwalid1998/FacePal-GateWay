# One image per simulator: docker build -f sim/Dockerfile --build-arg SIM=bank .
FROM golang:1.24-bookworm AS build
ARG SIM
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY libs/go ./libs/go
COPY sim ./sim
RUN test -n "$SIM" && CGO_ENABLED=0 go build -trimpath -o /sim ./sim/$SIM/cmd/$SIM

FROM gcr.io/distroless/static-debian12:nonroot
WORKDIR /data
COPY --from=build /sim /sim
COPY tenants ./tenants
COPY sim/seed/data ./sim/seed/data
ENV FACEPAL_ROOT=/data
ENTRYPOINT ["/sim"]
