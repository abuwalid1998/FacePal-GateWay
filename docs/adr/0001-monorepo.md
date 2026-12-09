# ADR-0001: One monorepo for all FacePal code and documents

- Status: accepted
- Date: 2026-12-09
- Deciders: solution architect
- Stage: A

## Context
The tech stack document lists seven repositories (facepal-infra, facepal-platform,
facepal-services, facepal-sdk, facepal-connector, facepal-ml, facepal-tenants). The development
plan builds FacePal largely with coding agents, which work best when contracts, stage cards,
decisions and code are in one place, and asks for "one monorepo" (docs/design/development-plan.md,
"Repository layout").

## Options considered
1. Seven repositories as in the tech stack: clear ownership boundaries; cross-cutting changes
   (contract + service + test) need coordinated pull requests; agents lose context.
2. One monorepo with path-based ownership (CODEOWNERS) and path-filtered CI: one change can
   carry contract, ADR, code and tests together.

## Decision
One monorepo with the layout of the development plan. The seven tech-stack repositories become
top-level folders: `infra/`, `platform/`, `services/`, `sdk/`, `connector/`, `ml/`, `tenants/`.

## Consequences
- CI must filter by path so a docs change does not build the SDK.
- CODEOWNERS enforces red-zone review per folder.
- If release cadence or access control later demands it (for example the bank connector shared
  with banks, or the PCI token service), a folder can be split out with history.
