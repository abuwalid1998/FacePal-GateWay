# Security checks (stage W, part 5)

| File | What it is |
|---|---|
| `asvs.yaml` | OWASP ASVS 4.0.3 level 3: every requirement ID with a verdict and its evidence |
| `masvs.yaml` | OWASP MASVS 2.1 for the phone SDKs and the FaceReader core |
| `findings.md` | Every finding with its severity, status, owner and fix |
| `threat-model.md` | STRIDE per trust boundary, mapped to the code and tests |

## Verdicts

- **test**: proved by the tests named, as `file :: part of the test name`. Short names such as
  `bff/` are the `paths:` at the top of the file.
- **manual**: checked by reading the files named in backticks; the note says what was checked.
- **na**: does not apply, and the note says why.
- **finding**: not met; the finding in `findings.md` says what is left and who owns it.
- **deleted**: OWASP withdrew the requirement in 4.0.3.

The requirement texts are OWASP's (CC BY-SA) and are not copied here: read them next to the IDs
at owasp.org. `tests/security/testdata/` holds the ID lists only.

## Commands

```bash
go test ./tests/security/
```

checks the checklists: every ID answered once, every test and path they name exists, every
finding is in the register. It runs with `make test`.

```bash
make security
```

starts the local stack and probes every service from outside (`tests/security/stack_test.go`,
build tag `security`): errors show no internals, TRACE and unknown methods are refused, no
version headers, nosniff and Content-Type on every answer, a 64 MiB body is refused before it is
read, no debug or management endpoints on the main port, no CORS for a foreign origin, and the
connector's TLS is 1.2+, AEAD-only and mutual. Output goes to `docs/evidence/W/security-local/`
(`OUT=` to change it).

## Adding a service or a requirement

A new service goes into `stack_services` in `tests/e2e/run.sh` with a write path, so the stack
checks probe it. A change that meets or breaks a requirement updates its entry here in the same
change; a new weakness gets the next `W4-nn` (or the stage's own prefix) in `findings.md`.
