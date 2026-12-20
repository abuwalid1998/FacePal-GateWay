# ADR-0066: The website takes the document's brand and adds business, apply and docs sections

- Status: accepted; applying (option 2) changed by ADR-0067
- Date: 2026-12-20
- Deciders: product owner (founder)
- Stage: tooling (follows ADR-0065)
- Related: ADR-0065 (project website), ADR-0036 (fees and revenue share),
  docs/design/solution-overview.md ("Business model"), FacePal_Solution_Design.pdf

## Context

The founder reviewed the first site (ADR-0065) and asked for the FacePal logo and look, smoother
animation and scrolling, a documentation section, a way to apply for the service, and the
business details and plans. The solution design document already has a brand: a bright-to-navy
blue, bold sans type and a mark of a rounded square with two closed, smiling eyes and a smile.

## Options

1. The mark: (a) a new logo; (b) the document's mark, redrawn as SVG.
2. Applying: (a) a form service or a new backend endpoint that stores applications; (b) a form
   that writes an email in the reader's own email app (`mailto:`), sending and storing nothing.
3. Plans on the page: (a) written by hand; (b) the rates of `platform/billing/fee-plans.yaml`,
   with a calculator that bills the way the engine does, checked by tests.
4. Smoothness: (a) a smooth-scrolling library that takes over the page's scroll (Lenis);
   (b) the browser's own scrolling, with every scroll-driven figure following a damped value,
   and smooth scrolling only for in-page links.
5. Documentation: (a) copy the documents into the site; (b) link to them in the repository and
   show short code examples taken from the READMEs.

## Decision

1b, 2b, 3b, 4b, 5b.

- The mark is three paths in a 64-unit box (`logo-box`, two `logo-eye`, `logo-smile`) used in
  the bar, the hero (where it draws itself once) and the footer, and as the favicon. The page
  uses the document's blue gradient (#1cb0ff to #0b2f6e), Inter for text and IBM Plex Mono for
  code. Light and dark themes both stay in that blue.
- The apply form opens the reader's email app with the application written out, addressed to the
  founder. Nothing is posted from the page, no outside service sees it, and nothing is stored, so
  the site needs no backend, no privacy notice for stored data and no spam filtering.
- The plan cards and the calculator's options are the three fee plans (1.00%, 0.90%, 0.75%); the
  bank's share starts at the pilot bank's `revenue_share_percent`. The calculator parses the
  amount as a decimal string into hundredths and rounds half to even with `BigInt`, as
  ADR-0036 bills; it never uses a floating-point number for money.
- Each pinned section, the hero, the headline, the gauge, the timeline and the reading bar ease
  towards the scroll position at the same speed at any frame rate, and land at once on a long
  jump. Steps cross-fade with a short slide, and the step ticks fill continuously. The page keeps
  the browser's own scrolling, so keyboard, touch and assistive technology behave normally;
  reduced motion still pins and animates nothing.
- The docs section links to the design documents, SDK and connector READMEs, the contracts, the
  ADRs, the stage cards and the Windows scripts on GitHub, and shows website, Android, iOS and
  webhook examples in tabs.

## Consequences

- `tests/site/test_site.py` checks that the mark appears in the bar, hero and footer and in the
  favicon, that every linked document exists, that the plans equal `fee-plans.yaml` and the
  share equals the pilot tenant's, and that the only form action is the `mailto:` address.
- `tests/site/smoke.mjs` checks the calculator (87.50 at 1.00% gives 0.88, 0.18 and 0.70;
  250.00 at 0.75% gives 1.88, 0.38 and 1.50), refuses `1e3`, switches the apply and code tabs,
  and stops an empty application.
- An application depends on the reader having an email app set up; the footer's contact link is
  the fallback. A real intake (stored, with consent and spam control) would be a backend change
  with its own ADR.
- When a fee plan or the pilot bank's share changes, the site's tests fail until the page is
  updated.
