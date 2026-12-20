# ADR-0065: The project website: a static page in site/, published by GitHub Pages

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner (founder)
- Stage: tooling (follows stage B, CI)
- Related: docs/design/solution-design.md, ADR-0064 (Windows scripts)

## Context

The founder wants one public page that explains FacePal to banks, partners and investors in
depth: the idea, one payment end to end, the solution design component by component, the parts
a bank's reviewer asks about (FaceReader, the signed challenge, the trust checks, the state
machine, risk, ISO 20022), how the repository was built, and the founder's own profile from
their CV. It should move with the reader's scroll, follow the device's light or dark setting,
work on a phone, and be hosted by GitHub Pages.

## Options

1. Build: (a) a site generator or framework (Astro, Next.js, Hugo); (b) one hand-written HTML
   page with one stylesheet and one script, no build step.
2. Animation: (a) a library (GSAP ScrollTrigger, Lenis); (b) plain `IntersectionObserver`,
   scroll progress and CSS, no dependencies.
3. Publishing: (a) a `gh-pages` branch; (b) the Pages Actions workflow
   (`upload-pages-artifact` and `deploy-pages`) from `site/`.
4. The founder's contact details: (a) everything on the CV; (b) email, GitHub and city only.
5. Diagram facts: (a) written by hand; (b) the page's routes, states, folders and counts tested
   against the repository.

## Decision

1b, 2b, 3b, 4b, 5b.

- `site/index.html`, `site/assets/site.css`, `site/assets/site.js` and `site/assets/favicon.svg`.
  No build, no package, no third-party script; the only outside requests are Google Fonts
  (Bricolage Grotesque, IBM Plex Sans, IBM Plex Sans Arabic, IBM Plex Mono).
- Scroll effects are written in plain JavaScript: sections marked `data-pin` stay on screen while
  their scroll distance maps to steps (the payment journey, the solution design with a travelling
  packet and a detail panel, the state machine walk); `data-scrub` maps progress to a value (the
  hero's face mesh turning into a signature, the headline's words, the risk gauge); `data-run`
  plays once when seen. Everything is readable without JavaScript, and with
  `prefers-reduced-motion: reduce` the page shows final states and pins nothing.
- The theme follows `prefers-color-scheme`; the toggle cycles device, light and dark and keeps the
  choice in `localStorage`.
- `.github/workflows/pages.yml` publishes `site/` on a push that changes it, or by hand.
  Pages must be switched on once in the repository's settings (Source: GitHub Actions); an
  agent's token cannot do that.
- The CV's phone number is left off a public page.
- `tests/site/test_site.py` checks that every folder the page names exists, that every route in
  the solution design follows nodes the diagram draws, that the state walk uses only transitions
  the engine allows, that the decision count equals the files in `docs/adr/`, that no phone
  number is present, that links resolve and that reduced motion is handled.
  `tests/site/smoke.mjs` scrolls the page in Chromium at phone, tablet and desktop widths, in
  light and dark, and fails on a console error or sideways scrolling.

## Consequences

- Anyone can change the page with a text editor; there is nothing to install or upgrade.
- The page states facts about the repository. When a stage, an ADR or a folder changes, the
  tests say which sentence to update (the ADR count is one of them).
- Hand-written scroll code is ours to keep working across browsers; the smoke test covers
  Chromium only.
- The site is public. It carries no internal hostnames, keys, account data or personal details
  beyond the founder's chosen contact links.
