# Stage B: Build tooling and CI skeleton

Status: Not started

Goal: Every engineer and agent runs the same tools with one command

Depends on: A

Build: Dev container with pinned tool versions; root Makefile (dev, test, lint, e2e); GitHub Actions for lint, test, build, SBOM, cosign signing and Trivy scans; pre-commit hooks; Renovate; CODEOWNERS that require security review for red-zone paths

Tasks:

- [ ] B.1 Root Makefile with dev, test, lint, e2e
- [ ] B.2 Dev container with pinned tool versions
- [ ] B.3 Gradle multi-project and Go workspace
- [ ] B.4 Hello-world Kotlin and Go services with tests
- [ ] B.5 GitHub Actions: lint, test, build, SBOM (Syft), scan (Trivy), sign (cosign keyless)
- [ ] B.6 CODEOWNERS, pre-commit hooks, Renovate

Agent prompt:

```text
Read CLAUDE.md and docs/stages/B.md. Add a dev container, a root Makefile and GitHub Actions workflows for lint, test, build, SBOM (Syft), scan (Trivy) and sign (cosign keyless). Add CODEOWNERS so that contracts/, services/*/crypto/, services/transaction-engine/state/ and sdk/facereader-core/ need the security team. Prove it with two hello-world services, one Kotlin and one Go.
```

Done when:

- [ ] A sample Kotlin and a sample Go service build, test, scan and sign in CI

Human review: Platform lead

What was built and what changed from the plan:

_Filled in when the stage is done._
