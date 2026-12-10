# web/checkout (mobile lead and security lead, .github/CODEOWNERS)

checkout.js (stage Q, ADR-0021). TypeScript, no framework, no runtime dependencies.

- Budget: under 30 KB minified; `npm run check` fails at 30 KB. Keep new code small.
- Never call the merchant API or any FacePal host from the browser. Call only the merchant's
  `createUrl`, `resultUrl` and `cancelUrl`. Never accept a merchant credential as an option.
- Hand off only links that pass `linkOk`. Show only requests that pass `checkRequest`. The QR text
  is the signed link until the PMA "Quick" specification is confirmed (then change `QR_REFUSED`
  and the till's `QrPayloadCheck` together).
- Keep one Idempotency-Key per button press and reuse it on retries. Use no cookies, no storage
  and no inline styles (the page may have a strict CSP).
- Money is a decimal string. Words go in `src/texts.ts`, English and Arabic both.
- After changing `src/`, run `npm run build` and commit `dist/`. A released version's file never
  changes; bump `version` in package.json for a new release.

Commands: `npm ci && npm run typecheck && npm test && npm run check && npm run test:browser`.
