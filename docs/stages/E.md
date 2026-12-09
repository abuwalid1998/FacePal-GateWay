# Stage E: Environment as code

Status: Built, awaiting human review

Goal: The sandbox environment at Site B is built entirely from code

Depends on: B

Build: Terraform modules for network, Kubernetes, registry, object storage and HSM link; Terragrunt settings for sandbox; Argo CD bootstrap with ApplicationSets; Helm base chart for services; the six make targets from the tech stack document

Tasks:

- [x] E.1 Terraform modules: network, k8s, registry, storage, hsm-link
- [x] E.2 infra/live/sandbox/site-b with Terragrunt
- [x] E.3 Argo CD bootstrap with ApplicationSets
- [x] E.4 Helm base chart for services
- [x] E.5 make site, gitops, vault, cell, smoke

Agent prompt:

```text
Read docs/design/techstack.md. Write Terraform modules under infra/modules/ (network, k8s, registry, storage, hsm-link) and infra/live/sandbox/site-b/. Bootstrap Argo CD from platform/bootstrap/. Add make site, gitops, vault, cell, smoke. Plans must show no public endpoints except the edge.
```

Done when:

- [ ] Deleting and rebuilding sandbox from an empty account succeeds with no manual steps

Human review: Platform lead, plus a second platform engineer on every Terraform plan

What was built and what changed from the plan:

- Site B provider chosen: AWS eu-central-1 (ADR-0010, proposed).
- `infra/modules/{network,k8s,registry,storage,hsm-link}` with `terraform test` suites (13 runs,
  mocked provider) proving "no public endpoint except the edge": private EKS API, data tier
  without routes out, no public buckets, HSM reachable only from nodes. A deliberate mutation
  (app subnets routed to the internet gateway) fails the network test.
- `infra/live/sandbox/site-b/` with Terragrunt (`root.hcl`, S3 state with locking).
- `platform/bootstrap/`: Argo CD (pinned HA manifest, local admin off), two AppProjects, an
  ApplicationSet for add-ons (clusters x `platform/*/apps/*.yaml`) and one for services
  (`platform/cells/*.yaml` x `services/*/deploy`).
- `platform/charts/facepal-service`: digest-only images, non-root, read-only root filesystem,
  limits, HPA, PDB, per-cell node placement, Vault agent with dynamic DB credentials,
  NetworkPolicy, ServiceMonitor.
- `scripts/env.sh` implements make site, gitops, vault, cell, smoke; `scripts/infra.sh` runs in CI.
- Not verified: an apply against a real account. "Rebuild sandbox from an empty account" needs
  cloud credentials and is part of the human review.
