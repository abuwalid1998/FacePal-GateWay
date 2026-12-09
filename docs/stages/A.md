# Stage A: Architecture and repository

Status: Built, awaiting human review

Goal: One monorepo with rules, decisions and stage cards that every agent session reads

Depends on: Nothing

Build: Repository layout above; root and per-folder CLAUDE.md; docs/design/ with the FacePal documents (solution design, tech stack, dashboard BRD, customer journey) as Markdown; ADR template and the first ADRs (monorepo, Kotlin and Go, YugabyteDB, cells); all 26 stage cards in docs/stages/

Tasks:

- [x] A.1 Root CLAUDE.md from the template
- [x] A.2 docs/design/ from the FacePal documents, as Markdown
- [x] A.3 ADR template and ADRs 0001 to 0004
- [x] A.4 Stage cards A to Z

Agent prompt:

```text
Read docs/design/. Create the monorepo layout in docs/stages/A.md, a root CLAUDE.md from the template, an ADR template in docs/adr/0000-template.md, and ADRs 0001 to 0004 for the decisions listed in the card. Then create docs/stages/B.md to Z.md from the stage list in A.md. Do not write application code.
```

Done when:

- [x] A new agent session can answer "what does FacePal do, and where does the transaction engine live?" from the repository alone

Human review: Solution architect

What was built and what changed from the plan:

- All five source documents converted to Markdown in `docs/design/` (figures not reproduced).
- The plan's prompts cite numbered sections of a *solution components and end-to-end design*
  document that was not supplied. `docs/design/solution-design.md` rebuilds those sections
  (4.1 to 4.12) from the other documents; gap-filling choices are ADRs 0005 to 0007, all
  marked "proposed" for review.
- Per-folder `CLAUDE.md` files are added with each folder as it is created.
