# ADR-0010: Site B on AWS in eu-central-1

- Status: proposed (platform lead, security lead; PMA approval needed before production)
- Date: 2026-12-09
- Stage: E

## Context
The tech stack places Site B in "a cloud region outside the Gulf" on the cloud's managed
Kubernetes (EKS, AKS or GKE) with the cloud's HSM service, but does not name the provider.
Stage E needs one to write Terraform against.

## Options
1. AWS eu-central-1 (Frankfurt): EKS, ECR, S3 with Object Lock, CloudHSM (FIPS 140-2 level 3),
   KMS. Three zones. Far from the Gulf zones hit in 2026.
2. Azure West Europe: AKS, ACR, Blob immutability, Managed HSM.
3. GCP europe-west3: GKE, Artifact Registry, Cloud HSM (a managed key service, not a dedicated
   PKCS#11 cluster).

## Decision
AWS eu-central-1 for sandbox, so the modules can be written and tested now. CloudHSM gives a
PKCS#11 interface close to the Thales Luna at Site A, so the HSM client code is the same.
The modules stay small (one per building block) so a different provider means rewriting five
modules, not the platform.

## Consequences
- Data residency: payment data is stored only at Site A and in eu-central-1; the PMA contract
  must name the region (techstack, "Rules that shape the sites").
- The edge is the only public endpoint: module tests assert a private Kubernetes API, no public
  buckets, a data tier without internet routes and an HSM reachable only from cluster nodes.
- Revisit if the bank partners or the PMA prefer another provider.
