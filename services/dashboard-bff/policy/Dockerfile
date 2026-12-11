# The BFF's policy sidecar (ADR-0026, ADR-0032): OPA with this folder's policy and BRD matrix
# built in, so the policy a pod enforces is a signed image like everything else, versioned with
# the BFF. The tests (*_test.rego) are left out. Build from the repository root:
#   docker build -f services/dashboard-bff/policy/Dockerfile .
FROM openpolicyagent/opa:1.4.2-static
COPY services/dashboard-bff/policy/dashboard.rego services/dashboard-bff/policy/data.json /policy/
USER 65532:65532
EXPOSE 8181
# The API on loopback only: the BFF in the same pod is its only client. Health (8282) is for the
# kubelet; the pod's NetworkPolicy opens neither port.
ENTRYPOINT ["/opa", "run", "--server", "--addr", "127.0.0.1:8181", "--disable-telemetry", "--log-level", "error", \
  "--diagnostic-addr", "0.0.0.0:8282", "/policy"]
