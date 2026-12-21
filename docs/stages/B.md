# Stage B: Build tooling and CI skeleton

Status: Built, awaiting human review (CI not yet run on GitHub)

Goal: Every engineer and agent runs the same tools with one command

Depends on: A

Build: Dev container with pinned tool versions; root Makefile (dev, test, lint, e2e); GitHub Actions for lint, test, build, SBOM, cosign signing and Trivy scans; pre-commit hooks; Renovate; CODEOWNERS that require security review for red-zone paths

Tasks:

- [x] B.1 Root Makefile with dev, test, lint, e2e
- [x] B.2 Dev container with pinned tool versions
- [x] B.3 Gradle multi-project and Go workspace
- [x] B.4 Hello-world Kotlin and Go services with tests
- [x] B.5 GitHub Actions: lint, test, build, SBOM (Syft), scan (Trivy), sign (cosign keyless)
- [x] B.6 CODEOWNERS, pre-commit hooks, Renovate

Agent prompt:

```text
Read CLAUDE.md and docs/stages/B.md. Add a dev container, a root Makefile and GitHub Actions workflows for lint, test, build, SBOM (Syft), scan (Trivy) and sign (cosign keyless). Add CODEOWNERS so that contracts/, services/*/crypto/, services/transaction-engine/state/ and sdk/facereader-core/ need the security team. Prove it with two hello-world services, one Kotlin and one Go.
```

Done when:

- [ ] A sample Kotlin and a sample Go service build, test, scan and sign in CI

Human review: Platform lead

What was built and what changed from the plan:

- `make lint test` runs Kotlin (ktlint, JUnit, jqwik) and Go (gofmt, vet, race tests) locally;
  verified green in the build container. The GitHub Actions runs (including image build,
  Syft SBOM, Trivy and cosign keyless signing) have not run yet: the branch is not pushed.
- The hello-world services are the service templates themselves (`templates/kotlin-service`,
  `templates/go-service`), so stage H extends them and CI keeps them building.
- Shared code: `libs/kotlin-common` (Money, IDs, idempotency), `libs/service-kit` (Spring
  auto-configuration: Idempotency-Key filter, RFC 9457 problems, trace context, masked JSON
  logs), `libs/go/{money,httpkit,logging}`.
- One Go module at the root instead of a `go.work` (ADR-0002 updated).
- CODEOWNERS uses placeholder teams (`@facepal/...`); replace them before enabling
  "Require review from Code Owners".
- Later (ADR-0065): the project website in `site/`, a static page with scroll-driven
  figures of the payment, the solution design and the state machine, and the founder's profile.
  `make test-site` checks it; `.github/workflows/pages.yml` publishes it to GitHub Pages.
  ADR-0066 gave it the solution design document's brand and logo, smoother scrolling, and
  business, apply and documentation sections. ADR-0067 emails each application to the founder;
  ADR-0068 made the founder section a brief and added an interactive background.
- Later (ADR-0064): the same commands on Windows, for administrators and testers.
  `scripts/windows/` has PowerShell scripts with `.bat` launchers: `setup` (tools), `test`,
  `lint`, `build`, `dev-up`, `dev-check`, `dev-down`, a `prepare-<server>` for each of the 18
  servers plus `prepare-all`, `start-server`, `stop-server`, `status`, `logs`, `clean`, and
  `e2e` (WSL). `make test-scripts` checks them with PowerShell 7 on any platform (24 tests).
  `LocalPostgres` also finds PostgreSQL on Windows, so the Kotlin database tests run there.
