// Money is a decimal string plus an ISO 4217 code (CLAUDE.md); never a float. Formatting groups
// the integer part with BigInt, so no amount is ever rounded on its way to the screen.

// A merchant's net for a month may be negative (ADR-0044), so a leading minus is kept.
const AMOUNT = /^(-?)(0|[1-9][0-9]{0,14})\.([0-9]{2})$/;

export function formatAmount(amount: string, currency: string, locale: string): string {
  const m = AMOUNT.exec(amount);
  if (!m) return `${amount} ${currency}`;
  const nf = new Intl.NumberFormat(locale, { useGrouping: true });
  const decimal = nf.formatToParts(1.5).find((p) => p.type === "decimal")?.value ?? ".";
  return `${m[1]}${nf.format(BigInt(m[2]!))}${decimal}${m[3]} ${currency}`;
}

/** A share to one decimal place (OV-07): integer arithmetic on counts, not on money. */
export function percent(part: number, whole: number): string {
  if (whole <= 0) return "–";
  const tenths = Math.round((part * 1000) / whole);
  return `${Math.floor(tenths / 10)}.${tenths % 10}%`;
}
