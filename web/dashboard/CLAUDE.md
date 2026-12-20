# web/dashboard

The bank dashboard (stage U, ADR-0026, ADR-0027): React and TypeScript, served to bank staff by
`services/dashboard-bff`. The browser talks only to the BFF (`/api/*`, `/auth/*`), same origin,
with the session cookie; writes carry `X-CSRF-Token` from `GET /api/me`.

- Roles are decided by the BFF's policy, never here. The menu shows the modules `GET /api/me`
  returns, in the BRD's order and groups (`src/modules.ts`); a deep link to any other module
  says "Not permitted" (CM-03). Masking and fraud scores come already applied from the BFF.
- Words live in `src/i18n.ts`, English and Arabic both (CM-01, tested). Arabic sets
  `dir="rtl"`; CSS uses logical properties only, so nothing needs a mirrored copy. Wrap
  amounts and IDs shown in running text in `<bdi>`.
- Money is a decimal string: format with `src/money.ts` (BigInt grouping), compare with
  `compareAmounts`. Never `parseFloat` an amount.
- The journey (`src/journey.ts`, `components/JourneyReplay.tsx`) replays recorded timestamps
  (AN-02 to AN-04); every state has an icon and words as well as a colour (AN-07); with reduced
  motion it is a step list and nothing moves (AN-08); IDs on it are masked (AN-09).
- The live monitor (`src/live.ts`, `pages/Live.tsx`) listens to `GET /api/events` with one
  `EventSource`. Events queue in a `Player` whose clock stops while paused and runs at 0.5x or
  0.25x (LM-03); fades and "slow" use that clock. Completed dots fade after 3 seconds; failed,
  blocked and unknown stay until a person acknowledges them (LM-04). Above 200 payments the
  stations show counts by state (AN-06); with reduced motion it is a table (AN-08). Filters
  never ask the server again (LM-02).
- A payment's detail (`pages/Transactions.tsx`) shows `components/PaymentLinks.tsx` (RS-06,
  RS-07, EX-02, ADR-0047): days left to recall (a part day counts as a day), the note that the
  3-day window has passed with a refund suggested instead (not for card payments), until when
  a retry is possible, and the recalls and refunds linked to the payment. The actions
  themselves are the exception's fixes and the case actions, as before.
- Disputes (`src/disputes.ts`, `components/OpenDispute.tsx`, EX-08, ADR-0063): opened from a
  payment's detail when `allowed_actions` has `open_dispute`; the scheme case number only on a card
  payment. An EX-08 shows its kind, channel and outcome, and resolving it asks for the outcome.
  The Merchants page shows the month's disputes and dispute rate.
- Exceptions (`src/exceptions.ts`, `pages/Exceptions.tsx`, RS-02 to RS-08): countdowns to the
  service level, red once past it; the buttons are only the `allowed_actions` the BFF sent, and
  every fix is an action (`POST /api/actions`, a fresh Idempotency-Key per proposal) with a
  reason. The approvals inbox (`/exceptions/approvals`) lists `may_decide` items; bulk approval
  takes one kind of action, at most 50 (RS-05). Overview shows the five nearest their service
  level only when the roles open Exceptions.
  Reconciliation (`src/reconciliation.ts`, `pages/Reconciliation.tsx`, ADR-0037) is the third
  tab, `/exceptions/reconciliation`: the bank's runs, newest first, and one run's breaks
  (`?run=`, else the newest run with breaks), each linked to its payment and EX-07 exception.
  `GET /api/reconciliation/runs` and `/breaks`, permission `payment.inquiry`.
- Integrations (`src/integrations.ts`, `pages/Integrations.tsx`, IN-01): the status page and the
  health strip on every page (`components/HealthStrip.tsx`) ask `GET /api/integrations/status`
  every 30 seconds. Every state has an icon and words; rates are decimal strings turned into
  percentages with integer arithmetic. Services nothing measures yet are named, never given a state.
  Planned maintenance (IN-08, ADR-0045) is a section of the same page: the windows, a form to
  plan one (at most 72 hours) and a button to end or drop one, through `ActionForm`. A service
  inside a window says so on its card, and the health strip raises nothing for it.
  The bank app's rollout (IN-09, ADR-0059) is a section from `GET /api/integrations/sdk`: on or
  switched off, the share offered, cohorts such as staff, the oldest SDK allowed, the fallback, the
  thresholds and the last change. A 403 hides it; the BFF's policy decides who sees it. When
  `allowed_actions` has `change_sdk_settings` (IN-04, ADR-0060), "Change rollout" opens an
  `ActionForm` for the share (whole number 0 to 100), the groups (`parseCohorts`) and the kill switch,
  sent with the `version` on screen so a change made meanwhile is refused, never overwritten.
  Below it, the rollout's history (IN-05, ADR-0061, `GET /api/integrations/sdk/history`, 10 a
  page): each change with who made and approved it, ending with FacePal's starting values.
  "Roll back to change N" is the same `change_sdk_settings` proposal with that version's values.
  Between the two, "Phones reached" (IN-09, ADR-0062, `GET /api/integrations/sdk/devices`): how
  many phones that approved in the last 30 days hold the change in force, then tables by change and
  by SDK version (`shareOf` in whole numbers; `olderThan` marks versions below the oldest allowed,
  with an icon and words). Counts only: never list devices here.
- Reports (`src/reports.ts`, `pages/Reports.tsx`, ADR-0030): the catalogue the BFF cut to the
  user's roles, grouped as the BRD groups it; a run form (`POST /api/reports/runs`, a fresh
  Idempotency-Key per form); the user's runs; one run on screen with its watermark, also at the
  foot of every printed page (print or save as PDF). The CSV link is the BFF's stored file. Rates
  and amounts are formatted with integer arithmetic; each date sits in its own `<bdi dir="ltr">`.
  RP-08, RP-19 and RP-21 to RP-24 (ADR-0039, ADR-0050, `LAKEHOUSE`) are built each morning:
  their form asks no time zone, RP-08, RP-19, RP-23 and RP-24 count billing months (`MONTHLY`),
  and a run shows "Figures as of" the build. Each new column needs its label in both languages
  and, if it is a count, rate or amount, its place in `COUNT`, `RATE` or `MONEY`.
- Face recognition (`src/faceChecks.ts`, `pages/FaceChecks.tsx`, FC-01 to FC-06, ADR-0040):
  every check (`/face-checks`, the FC-01 filters in the URL; a score bound outside 0 to 1 is
  left out), one check (`/face-checks/{id}`: the step timeline names the failing step, later
  steps "Not judged"), the face fraud queue (`/face-checks/fraud`, shown only when the BFF
  answers `fraud_queue: true`) and statistics (`/face-checks/stats`, rates by integer
  arithmetic so they agree with the report). Every view carries the privacy notice. Never add
  an image, video or canvas here (FC-05). The label form shows only when `allowed_actions`
  has `label_face_check`; it is an action with a reason and a fresh Idempotency-Key.
- Fraud centre (`src/fraud.ts`, `pages/Fraud.tsx` and `pages/FraudCases.tsx`, FD-01 to FD-10,
  ADR-0041): the alert queue (`/fraud`, the nearest service level first; an unassigned P1
  pulses and stays marked but still with reduced motion), held payments (`/fraud/holds`, the
  time left to the second), cases (`/fraud/cases/{id}`), watchlists (sent whole, never entry
  by entry), rules and statistics (rates by integer arithmetic, as in the fraud reports).
  `components/RiskPanel.tsx` is the fraud score panel (FD-02) on an alert and in Transactions;
  it renders nothing when the BFF refuses it. Every change goes through
  `components/ActionForm.tsx` (a reason and a fresh Idempotency-Key per proposal; PENDING
  names the checkers). Masked values (with "…") are shown but never offered as a target.
  Evidence is the bank's own reference and a SHA-256: never add a file upload here. Rule
  proposals are compared with FacePal's limit as decimal strings before they are sent.
- Customers (`src/customers.ts`, `pages/Customers.tsx`, CU-01 to CU-06, ADR-0043): opened by
  FPID, or by one of the customer's payments (`/customers/pay_…`, the link on a payment's
  detail) so a masked reader never needs the FPID. The profile, limits beside their ceilings,
  payment methods (ID, type, label, masked reference: never a card number), devices with their
  attestations and last 10 face checks, and blocks with their reason codes; tabs for the
  payments and face checks of the customer's devices. Blocking (customer or one device, with a
  reason code), lifting a block, changing limits and the re-enrolment request go through
  `ActionForm`, only as `allowed_actions` lists them and never on a masked value. Limits are
  checked with `limitProblem` (decimal strings) before sending, naming the iBURAQ cap or the
  bank's limit they pass (CU-04).
- Merchants (`src/merchants.ts`, `pages/Merchants.tsx`, ME-01 to ME-03, ADR-0044): the list for a
  billing month (`/merchants?month=YYYY-MM&status=&q=`, the current month by default), the
  month's totals by currency first, as on the merchant statement, with "Figures as of" the build;
  when the lakehouse does not answer the merchants are still listed and the page says so. Risk has
  an icon and words (the provisional bands are named under the table); the refund rate is a
  four-digit decimal string turned into a percentage with BigInt (`ratePercent`), and a negative
  net is formatted from its string. One merchant (`/merchants/{id}`): masked settlement account,
  category, fee plan, the month's lines, counts of the last 30 days that open its payment
  requests (`/merchants/{id}/payments?status=`), refunds, suspensions and the bank's alerts on it.
  `suspend_merchant` and `reinstate_merchant` (with the suspension in force) go through
  `ActionForm`, only as `allowed_actions` lists them.
- Administration (`src/administration.ts`, `pages/Administration.tsx`, ADR-0045): four tabs, each
  shown as the BFF allows. Users (`/administration`): search, each role with where it comes from
  (the bank's directory or this dashboard), and the role change, disable and enable buttons the
  row's `allowed_actions` list (never on your own row). Roles (`/administration/roles`): the
  matrix with a legend, the bank's clones (a warning when the bank has not made the clone's group)
  and the form to define or remove one; the grants offered never include what the base family may
  not hold. Audit log (`/administration/audit`): filters, "Show more" and "Check the chain".
  Bank settings (`/administration/settings`): the version in force, the history with rollback, and
  the form (business days, holidays one date a line, currencies as ISO 4217 codes). Times typed in
  forms are read in the device's time zone (`localToIso`). The Bank settings tab also shows the
  notification routes (`components/NotificationRoutes.tsx`, NT-02) and the form to propose a
  new table through `ActionForm`; a reference is a list or rota name, never an address.
- Notification centre (`src/notifications.ts`, `pages/Notifications.tsx`, NT-01 to NT-03,
  ADR-0046): the user's and their roles' notifications, severity as icon and word, the
  escalation step and acknowledge-by time; "Open" follows only a same-origin path (`safeLink`);
  "Acknowledge" sends a fresh Idempotency-Key. The shell asks `/api/notifications/summary` every
  3 seconds (`POLL_MS`) when the roles open the module, and the menu shows the count, in words
  for screen readers.
- Test names start with the BRD requirement ID they prove.
- Never store customer data in the browser. `localStorage` holds only the language and the
  user's saved filters (TX-02).
- No inline scripts, no `<style>` elements or `setAttribute("style", ...)`, and nothing loaded
  from another origin: the CSP (ADR-0032) blocks them. React's `style` prop sets properties
  through the CSSOM and is allowed.

Commands: `npm ci && npm run typecheck && npm test && npm run build && npm run test:browser`
(`make dashboard`). The browser tests run axe-core (WCAG 2.2 A and AA) on the built pages in
English and Arabic, with keyboard and reduced-motion checks, against a mocked BFF that sends the
BFF's own security headers (`services/dashboard-bff/src/main/resources/security-headers.json`,
ADR-0032); any Content-Security-Policy violation fails the test. The BFF serves the built pages.
