// Money is a decimal string plus an ISO 4217 code (CLAUDE.md); never a float. Formatting groups
// the integer part with BigInt, so no amount is ever rounded on its way to the screen.

const AMOUNT = /^(0|[1-9][0-9]{0,14})\.([0-9]{2})$/;

export function formatAmount(amount: string, currency: string, locale: string): string {
  const m = AMOUNT.exec(amount);
  if (!m) return `${amount} ${currency}`;
  const nf = new Intl.NumberFormat(locale, { useGrouping: true });
  const decimal = nf.formatToParts(1.5).find((p) => p.type === "decimal")?.value ?? ".";
  return `${nf.format(BigInt(m[1]!))}${decimal}${m[2]} ${currency}`;
}

/** A share to one decimal place (OV-07): integer arithmetic on counts, not on money. */
export function percent(part: number, whole: number): string {
  if (whole <= 0) return "–";
  const tenths = Math.round((part * 1000) / whole);
  return `${Math.floor(tenths / 10)}.${tenths % 10}%`;
}
