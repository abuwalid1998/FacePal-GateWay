# infra/ (red zone: platform lead plus a second platform engineer on every plan)

Terraform modules (`modules/`) and per-environment settings (`live/<env>/<site>/`, Terragrunt).

| Module | What it builds | What its tests prove |
|--------|----------------|----------------------|
| network | VPC with edge, app and data tiers per zone | only edge subnets route to the internet; data has no route out |
| k8s | EKS with a private API, KMS-encrypted secrets, a node group per cell, one untainted `system` group and a `data` group; NetworkPolicy enforcement and the EBS volume driver (ADR-0082) | API not public; audit logs on; cells on separate tainted nodes; only `system` is untainted; network policies enforced |
| registry | ECR, immutable tags, scan on push, KMS | tags immutable; every repository has a policy |
| storage | S3 for evidence, reconciliation files, backups | no bucket can be public; KMS; versioned; evidence under Object Lock |
| hsm-link | CloudHSM cluster in the data tier | only cluster nodes reach the HSM ports |

The only public endpoint is the edge load balancer, created by Envoy Gateway in `platform/edge`.

Commands:

```bash
./scripts/infra.sh check            # fmt, validate and terraform test for every module, helm lint
make site ENV=sandbox SITE=site-b   # terragrunt run-all apply
```

State: Terragrunt creates the encrypted state bucket `facepal-tfstate-<env>-<site>` and lock
table `facepal-tflock-<env>-<site>` on the first run, so an empty account needs no manual step
beyond credentials for the deploy role.

Site A (co-location, upstream Kubernetes) gets its own modules when its hardware is chosen.
