# ADR-0082: Nodes outside the cells, enforced network policies and volumes

Date: 2026-12-22. Status: accepted. Stage Y. Security review needed (infra).

## Context

Every node group of the k8s module was tainted for a cell, the edge or the PCI segment. Add-ons,
operators, the data services and the ml zone had no node to land on. Two more gaps came up while
fixing that, neither listed before:

- The cluster's network plug-in (Amazon VPC CNI) ignores NetworkPolicy objects unless told to
  enforce them. The default-deny policies would have been accepted and done nothing.
- Nothing installed a volume driver, so no database, Vault or Kafka volume could be claimed.

## Options

1. Nodes: (a) tolerations on every add-on; (b) an untainted `system` group; (c) no taints on cells.
2. Data services: (a) on `system`; (b) their own tainted `data` group.
3. Network policies: (a) the VPC CNI's own enforcement; (b) replace it with Cilium.

## Decision

1(b), 2(b), 3(a).

- `var.shared` in `infra/modules/k8s` holds the groups outside the cells. The module refuses a
  plan with more than one untainted group, or with one that is not `system`.
- `data` nodes carry the label and taint `facepal.io/pool=data`.
- The `vpc-cni` add-on runs with `enableNetworkPolicy`. Cilium does more, but it is one more
  system to run before the pilot, and nothing we need depends on it.
- The EBS volume driver runs under its own IAM role, not the nodes'.

## Consequences

- Production Site B starts with three `system` nodes and three `data` nodes, 20 more vCPU
  a zone than before (4 and 16). The staging load run sets the real sizes.
- Site A is not AWS: its module needs the same groups, enforcement and a volume driver.
- Checked here with `terraform test` against a mocked provider only. On the first cluster, check
  that a pod without a policy is really cut off before anything else is trusted.
