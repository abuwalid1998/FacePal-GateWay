# Stage tracker

26 stages in five phases, four milestones. Each stage card holds the goal, tasks, agent prompt,
"Done when" list and required reviewers. Set the status here and in the card as work moves.
The full plan is in [docs/design/development-plan.md](../design/development-plan.md).

| Stage | Name | Depends on | Status |
|-------|------|-----------|--------|
| [A](A.md) | Architecture and repository | None | Built, awaiting review |
| [B](B.md) | Tooling and CI | A | Built, awaiting review |
| [C](C.md) | Contracts | A, B | Built, awaiting review |
| [D](D.md) | Local dev stack | B | Built, awaiting review |
| [E](E.md) | Environment as code | B | Built, awaiting review |
| [F](F.md) | Security foundations | E | Built, awaiting review |
| [G](G.md) | Edge and gateway | C, F | Built, awaiting review |
| [H](H.md) | Service template | D, E | Built, awaiting review |
| [I](I.md) | Simulators | C, H | Built, awaiting review |
| [J](J.md) | Trust engine | G, H | Built, awaiting review |
| [K](K.md) | FPID vault | F, H | Built, awaiting review |
| [L](L.md) | Transaction engine | I, J, K | Built, awaiting review |
| [M](M.md) | Merchant API | L | Built, awaiting review |
| [N](N.md) | Notifications | H, L | Built, awaiting review |
| [O](O.md) | Bank connector | J, L | Built, awaiting review |
| [P](P.md) | Phone SDK | J, K | Built, awaiting review |
| [Q](Q.md) | POS and checkout | M, P | Built, awaiting review |
| [R](R.md) | FaceReader | B | Built, awaiting review |
| [S](S.md) | Risk engine and ML | H, L | Built, awaiting review |
| [T](T.md) | Card tokens | K, L | Built, awaiting review |
| [U](U.md) | Bank dashboard | L, N, S | Parts 1 to 4 and 5a to 5h built: every module, its money actions and 30 of the 32 reports; the BRD acceptance run and what waits on the pilot bank are left ([skipped.md](skipped.md)) |
| [V](V.md) | Reconciliation | I, L, U | Built, awaiting review; milestone 2 to run ([runbook](../evidence/milestone-2.md)) |
| [W](W.md) | Hardening | V | Built locally; not done: staging runs open; W4-07 (High) fixed ([report](../evidence/W-report.md)) |
| [X](X.md) | Approvals | R, W | Drafted: PMA pack, pen test scope, lab and bank test plans; the approvals and outside tests are with people ([skipped.md](skipped.md)) |
| [Y](Y.md) | Production | E, F, W | Built: alerts and runbooks, production layout, paging, status notices, go-live pack; ceremonies, apply, smoke and game day for people |
| [Z](Z.md) | Pilot and scale | X, Y | Tools built: daily summary and proposals, rollout ladder, tenant readiness; the pilot is for people |

Milestones: **M1** sandbox payment works (after L) · **M2** phone pays in sandbox (after V) ·
**M3** approved and tested (after X) · **M4** pilot at 100% (after Z).

## The loop for every task

1. Open the stage card and pick the next task.
2. Ask the agent: "Read CLAUDE.md and docs/stages/X.md. Plan task X.n; list files you will change
   and tests you will write. Do not write code yet."
3. Review the plan; correct it.
4. Ask the agent to write the failing tests, then the code, then run `make lint test`.
5. Open the pull request; CI runs; a person reviews and merges.
6. Tick the task in the stage card and in this tracker.
