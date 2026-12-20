# Production Site A (co-location, upstream Kubernetes)

Site A is a PMA-approved co-location data centre in Palestine, close to the banks
(docs/design/techstack.md, ADR-0010). Its hardware is not chosen yet, so it has no Terraform
modules or settings here: the modules in `infra/modules/` build AWS resources for Site B.

What Site A needs before production, each from the same make targets as Site B
(`make site`, `make gitops`, `make vault`, `make cell`):

- TODO(platform-lead): choose and rack the hardware (servers, network, the Thales Luna HSM pair),
  then write `infra/modules/` for it (bare-metal Kubernetes, Harbor registry, object storage) and
  the settings in this folder, with `terraform test` like the existing modules.
- TODO(platform-lead): the private links to the pilot bank and to Site B.
- TODO(security-lead): the Site A HSM key ceremony (docs/golive/key-ceremony.md).
- TODO(legal-counsel): the co-location contract names where data is stored (PMA-05).

Until then production runs at Site B only, which does not meet the PMA's tested disaster
recovery site requirement (PMA-03): the pilot does not start before Site A is built.
