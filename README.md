# FacePal

Face-approved payments for Palestinian banks. A customer taps "Pay with FacePal", looks at the
phone, and their bank sends the money over iBURAQ. The bank keeps the money; FacePal proves who
approved. Face data never leaves the phone.

This monorepo holds the whole system and the plan to build it:

| Folder | Holds |
|--------|-------|
| `CLAUDE.md` | Rules every agent session and engineer reads first |
| `docs/design/` | Solution design, tech stack, dashboard BRD, customer journey, development plan |
| `docs/stages/` | The 26 stage cards (A to Z) and the tracker |
| `docs/adr/` | Architecture decision records |
| `contracts/` | OpenAPI, Avro events, the signed challenge schema, ISO 20022 mappings |
| `services/` | Backend services (Kotlin, Go) |
| `sim/` | iBURAQ, bank and iDplus simulators |
| `connector/` | Bank connector |
| `infra/`, `platform/` | Terraform, Argo CD, Helm, policies, local stack |
| `tenants/` | One file per bank tenant |
| `tests/` | End-to-end and load tests |

Start here: [docs/design/solution-design.md](docs/design/solution-design.md) and
[docs/stages/README.md](docs/stages/README.md).

```bash
make test    # unit and contract tests
make e2e     # milestone 1: a sandbox payment end to end
make dev     # local stack with simulators (needs Docker)
```
