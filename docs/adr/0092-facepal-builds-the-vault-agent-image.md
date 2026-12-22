# ADR-0092: FacePal builds the Vault agent image

Date: 2026-12-22. Status: accepted. Stage F.

## Context

Vault's injector adds its agent to every pod that uses secrets. It used `hashicorp/vault` by tag, and the
admission policies for the cells, the PCI zone and the dashboards admit only our signed images, by
digest. On a cluster they would have refused those pods. The policy tests missed it because they
judged the charts' output, before the injector's change.

## Options

1. Except the agent's image from the policies. An exception by image name is open to every pod.
2. Trust HashiCorp's image as a second source. The upstream release is not signed the way our policy checks.
3. Rebuild it from the same release and sign it, as with `spiffe-helper`.

## Decision

Option 3: `platform/images/vault-agent`, from 1.18.1 (the version the chart expects) pinned by digest,
with the base's security updates. `injector.agentImage` names it by tag and digest.

The policy tests now add the agent's containers to each service and dashboard before judging them. A
test also compares the production registry's list with the images we build: `kafka-connect` was missing.

## Consequences

- An upgrade of the Vault chart needs the new version in the Dockerfile; a test compares the two values.
- Kyverno 1.13 asks to be called again when another webhook changes a pod, so it sees the agent. That,
  and the signature itself, are first proved on a cluster: skipped.md, K15.
- The Vault servers run in the `vault` namespace, which no zone policy names, with upstream's image.
