# Network policy

Default deny everywhere that matters: the `default-deny-network` Kyverno policy generates a
deny-all NetworkPolicy (ingress and egress) in every namespace labelled `facepal.io/zone` cell,
edge or data, including namespaces that existed before the policy. Each service then opens only
what its values declare (`platform/charts/facepal-service/templates/networkpolicy.yaml`): ingress
from the edge and its own cell, egress to DNS, telemetry, Vault and named dependencies.
The policy test suite (`platform/security/kyverno/tests`) checks the generated policy.
