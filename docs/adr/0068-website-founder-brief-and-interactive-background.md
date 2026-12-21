# ADR-0068: The website's founder section is a brief, and the background answers the pointer

- Status: accepted
- Date: 2026-12-21
- Deciders: product owner (founder)
- Stage: tooling (follows ADR-0065, ADR-0066)
- Related: ADR-0065 (project website), ADR-0066 (brand and smoother scrolling)

## Context

The founder asked to remove the row of career figures (8+ engineers, 200%, 70%, 99.9%), to make
the founder section a short brief rather than a CV, and to add more background animation that
reacts to the visitor.

## Options

1. Founder section: (a) keep the CV and shorten it; (b) one card: name, role, a first-person
   paragraph, three short notes and the contact line.
2. Interactive background: (a) a WebGL or particle library (three.js, tsParticles);
   (b) one 2D canvas of dots written by hand, plus CSS for the cards.
3. Where it reacts: (a) everywhere, always; (b) only under motion, only while the tab is shown,
   with the card light and tilt only on devices with a fine pointer.

## Decision

1b, 2b, 3b.

- The founder card keeps the monogram, name, role, a short paragraph in the founder's own voice,
  three notes (Bank of Palestine, PMA Regulatory Sandbox, STIR) and the email, GitHub and city.
  The career figures, timeline, projects, skills and certificates are gone from the page.
- A fixed `canvas.field` behind the page draws a grid of dots in the brand colour that drift in a
  slow wave and slide with the scroll. Near the pointer the dots grow, brighten and lean away,
  with faint threads to the nearest; a click or tap sends a ripple across the page. It draws
  every other frame when nothing moves, nothing while the tab is hidden, and is not shown under
  `prefers-reduced-motion: reduce`.
- In the hero the face mesh turns towards the pointer as a shallow dome, its points step aside
  from the pointer, and a tap sends a pulse through it.
- Cards (overview tiles, plans, design stops, calculator, apply form, document links, founder
  card) show a soft light under the pointer; tiles, plans and the founder card tilt slightly
  towards it. Only for a mouse or trackpad, and only under motion.

## Consequences

- No library is added; the site still has no build step and no third-party script.
- `tests/site/test_site.py` checks that the founder section has no figures, timeline, skills,
  certificates or projects and stays under 150 words, and that the field is hidden unless motion
  is on. `tests/site/smoke.mjs` checks that the field draws after a click, that a plan card
  follows the pointer, and that reduced motion hides the field.
- The CV details remain in the founder's CV; the page links to GitHub and email for more.
