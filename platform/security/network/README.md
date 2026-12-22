# Network policy

Default deny everywhere that matters: the `default-deny-network` Kyverno policy generates a
deny-all NetworkPolicy (ingress and egress) in every namespace labelled `facepal.io/zone` cell,
edge, data, pci, ml or dashboard, including namespaces that existed before the policy. Each service then opens only
what its values declare (`platform/charts/facepal-service/templates/networkpolicy.yaml`): ingress
from the edge and its own cell, egress to DNS, telemetry, Vault and named dependencies.
`allowInternetHttps` opens port 443 to public addresses only (private, loopback, link-local and
CGNAT ranges excluded); only the merchant API sets it, for webhooks (ADR-0017).
The policy test suite (`platform/security/kyverno/tests`) checks the generated policy.
