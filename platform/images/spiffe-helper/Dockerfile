# The SPIFFE helper sidecar (ADR-0052): it reads the pod's X509-SVID from the SPIRE agent's socket
# and writes svid.pem, svid_key.pem and bundle.pem for the service, renewing them before expiry.
# The upstream image runs as root and comes from a registry the admission policies refuse, so
# FacePal rebuilds it: the same release, pinned by digest, on distroless as a non-root user, and
# signed by build-sign.yml like every other image. Build from the repository root:
#   docker build -f platform/images/spiffe-helper/Dockerfile .
FROM ghcr.io/spiffe/spiffe-helper:0.12.1@sha256:49a7b1aca5b497bb4c1ca1ed1f15397bdf9c9cafb8036df4b963b566bd234f7f AS upstream

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=upstream /spiffe-helper /spiffe-helper
USER nonroot
ENTRYPOINT ["/spiffe-helper"]
