# ADR-0067: Website applications are emailed to the founder through FormSubmit

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner (founder)
- Stage: tooling (changes option 2 of ADR-0066)
- Related: ADR-0065 (project website), ADR-0066 (brand, business, apply and docs sections)

## Context

ADR-0066 made the apply form open the reader's own email app, so nothing left the page unless
the reader pressed send there. The founder wants every submitted application to arrive in their
inbox (amjadkhaliliah1998@gmail.com) by itself, with all the details. The site is static on
GitHub Pages: it has no server that could send email, and nothing secret can live in its code.

## Options

1. (a) Keep the reader's email app (ADR-0066). (b) A form-to-email service the page posts to:
   FormSubmit (no account, no key), Web3Forms (a public access key), Formspree (an account and a
   form ID). (c) A server of our own that sends mail: a new hosted endpoint with SMTP credentials
   in Vault, its own deployment, monitoring and spam control.
2. With 1b, the service: (a) FormSubmit; (b) Web3Forms; (c) Formspree.

## Decision

1b with 2a, FormSubmit.

- The form posts to `https://formsubmit.co/c4ae08260362d69ae877e8f5db4a0e93`, FormSubmit's
  alias for amjadkhaliliah1998@gmail.com (given in its activation email). With JavaScript the
  page sends JSON to `https://formsubmit.co/ajax/c4ae08260362d69ae877e8f5db4a0e93` and shows a
  thank-you on the page; without JavaScript the browser posts the form, FormSubmit shows its own
  check and returns the reader to `?applied=1#apply`.
- The email is FormSubmit's table template, one row per detail: applying as, organisation, name,
  email, city or country, payments a month, message, the apply path the reader had open, the page
  and the time in UTC. The subject is "FacePal application: <role>, <organisation>". FormSubmit
  sets Reply-To to the applicant's email, so replying answers them.
- Spam: a hidden `_honey` field (a filled one is dropped by the page and by FormSubmit), and
  FormSubmit's own check on the no-JavaScript route.
- If FormSubmit refuses or cannot be reached, the page keeps the application and offers a
  `mailto:` link with the same details, so nothing the reader typed is lost.
- The form says that applications are delivered by FormSubmit and not stored on this site.
- FormSubmit activates each sending page address separately. The page sets
  `<meta name="referrer" content="strict-origin">` and the request uses the same policy, so
  every browser sends `https://abuwalid1998.github.io/`, and one activation for that address
  covers both the JavaScript and the plain form routes.

## Consequences

- FormSubmit sends the founder one activation email after the first application. Nothing is
  delivered until the founder presses "Activate Form" in it; until then the page shows the email
  fallback. This is a one-time step for a person (docs/stages/skipped.md, item 17).
- Applications pass through FormSubmit's servers. They hold contact details only: no payment
  data, no face data and no secrets. If FacePal later needs its own record of applications
  (consent, retention, a CRM), option 1c is the route, with its own ADR.
- The form uses FormSubmit's alias, so bots that read the form cannot post to the bare address.
  The address itself stays on the page for the founder's contact link and the email fallback.
- Activated on 2026-12-21 for `https://abuwalid1998.github.io/`; two test applications (one to
  the address, one to the alias) were accepted.
- `tests/site/test_site.py` checks the form's target, method, template, return address and fields;
  `tests/site/smoke.mjs` sends an application to a stand-in for FormSubmit and checks every
  detail, the subject, the thank-you and the reset, and that a failure offers the email fallback.
