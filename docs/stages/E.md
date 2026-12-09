# Stage E: Environment as code

Status: Not started

Goal: The sandbox environment at Site B is built entirely from code

Depends on: B

Build: Terraform modules for network, Kubernetes, registry, object storage and HSM link; Terragrunt settings for sandbox; Argo CD bootstrap with ApplicationSets; Helm base chart for services; the six make targets from the tech stack document

Tasks:

- [ ] E.1 Terraform modules: network, k8s, registry, storage, hsm-link
- [ ] E.2 infra/live/sandbox/site-b with Terragrunt
- [ ] E.3 Argo CD bootstrap with ApplicationSets
- [ ] E.4 Helm base chart for services
- [ ] E.5 make site, gitops, vault, cell, smoke

Agent prompt:

```text
Read docs/design/techstack.md. Write Terraform modules under infra/modules/ (network, k8s, registry, storage, hsm-link) and infra/live/sandbox/site-b/. Bootstrap Argo CD from platform/bootstrap/. Add make site, gitops, vault, cell, smoke. Plans must show no public endpoints except the edge.
```

Done when:

- [ ] Deleting and rebuilding sandbox from an empty account succeeds with no manual steps

Human review: Platform lead, plus a second platform engineer on every Terraform plan

What was built and what changed from the plan:

_Filled in when the stage is done._
