# PMA-09: Hosting plan

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: platform-lead
Status: Partly met

## Requirement

The application describes where and how FacePal is hosted.

## How FacePal meets it

The hybrid layout, the sizing per site, the network and HSM links and the cells are in the
design and in infrastructure code; production environments are added in stage Y.

## Evidence

- [docs/design/techstack.md](../../../docs/design/techstack.md): hosting options and the recommended hybrid layout
- [infra/README.md](../../../infra/README.md): the infrastructure code
- [infra/live/sandbox](../../../infra/live/sandbox): the sandbox environment built from it

## Gaps

- TODO(platform-lead): add Site A and production to infra/live and attach the bill of materials
  for Site A's hardware.
