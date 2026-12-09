# Stage Y: Production build and go-live readiness

Status: Not started

Goal: Production at both sites, run by people who know what to do when an alert fires

Depends on: E, F, W

Build: Site A racked and built with the same make targets; production at both sites; real HSM key ceremonies with witnesses; private links to the pilot bank; on-call rota and paging; runbooks for every alert; status feed for banks; go-live checklist; rollback plan

Tasks:

- [ ] Y.1 Site A built with the same make targets
- [ ] Y.2 Key ceremonies (humans only)
- [ ] Y.3 Runbook per alert from platform/runbooks/_template.md
- [ ] Y.4 Go-live checklist with owners
- [ ] Y.5 Production smoke payment and game day

Agent prompt:

```text
Read docs/stages/Y.md. Generate a runbook in platform/runbooks/ for every Prometheus alert rule, using the template in platform/runbooks/_template.md. Write the go-live checklist as a Markdown task list with an owner per item. Do not touch production credentials; humans run the key ceremony and the production apply.
```

Done when:

- [ ] A production smoke payment of a small amount between staff accounts at the pilot bank succeeds
- [ ] every alert links to a runbook
- [ ] on-call has run a game day

Human review: Platform lead, security lead, the pilot bank's change board

What was built and what changed from the plan:

_Filled in when the stage is done._
