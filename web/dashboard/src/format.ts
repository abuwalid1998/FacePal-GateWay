// Times in the bank's zone (OV-02 default Asia/Hebron), to the millisecond where TX-03 asks.
export const ZONE = "Asia/Hebron";

export function dateTime(iso: string, locale: string, ms = false): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return new Intl.DateTimeFormat(locale, {
    timeZone: ZONE,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hourCycle: "h23",
    ...(ms ? { fractionalSecondDigits: 3 } : {}),
  }).format(d);
}

export function timeOfDay(iso: string, locale: string): string {
  const d = new Date(iso);
  return new Intl.DateTimeFormat(locale, { timeZone: ZONE, hour: "2-digit", minute: "2-digit", hourCycle: "h23" }).format(d);
}

/** Compares two decimal-string amounts without converting them to floats. */
export function compareAmounts(a: string, b: string): number {
  const [ai = "0", af = ""] = a.split(".");
  const [bi = "0", bf = ""] = b.split(".");
  if (ai.length !== bi.length) return ai.length - bi.length;
  return ai === bi ? af.padEnd(2, "0").localeCompare(bf.padEnd(2, "0")) : ai.localeCompare(bi);
}

/** A list's compact time: day and month, then the time to the second. */
export function shortTime(iso: string, locale: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return new Intl.DateTimeFormat(locale, {
    timeZone: ZONE,
    day: "2-digit",
    month: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hourCycle: "h23",
  }).format(d);
}
