// Times in the bank's zone (its own setting, or OV-02's default until it has one), to the
// millisecond where TX-03 asks. /api/me gives the zone before any page is drawn.
export const DEFAULT_ZONE = "Asia/Hebron";
export let ZONE = DEFAULT_ZONE;

/** Shows and reads every time in [zone]; one this browser does not know leaves the default. */
export function setZone(zone: string | undefined): void {
  try {
    ZONE = new Intl.DateTimeFormat("en", { timeZone: zone ?? DEFAULT_ZONE }).resolvedOptions().timeZone;
  } catch {
    ZONE = DEFAULT_ZONE;
  }
}

/** How far the bank's clock is ahead of UTC at the instant [ms]. */
function offset(ms: number): number {
  const f = new Intl.DateTimeFormat("en-GB", {
    timeZone: ZONE,
    hourCycle: "h23",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
  const p = Object.fromEntries(f.formatToParts(ms).map((x) => [x.type, Number(x.value)]));
  return Date.UTC(p.year!, p.month! - 1, p.day!, p.hour!, p.minute!, p.second!) - Math.floor(ms / 1000) * 1000;
}

/**
 * A `datetime-local` value, read on the bank's clock wherever this device is, as the instant the
 * BFF takes; null when empty or not a time. A time the clock skips in spring is read as the hour
 * after; one it shows twice in autumn, as the first.
 */
export function localToIso(v: string): string | null {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?$/.test(v)) return null;
  const wall = Date.parse(`${v.length === 16 ? `${v}:00` : v}Z`);
  if (Number.isNaN(wall)) return null;
  const DAY = 86_400_000;
  const before = wall - offset(wall - DAY);
  const after = wall - offset(wall + DAY);
  const fits = [before, after].filter((ms) => ms + offset(ms) === wall);
  return new Date(fits.length ? Math.min(...fits) : before).toISOString();
}

/** An instant as a `datetime-local` value on the bank's clock. */
export function isoToLocal(iso: string | undefined): string {
  const ms = iso ? Date.parse(iso) : NaN;
  return Number.isNaN(ms) ? "" : new Date(ms + offset(ms)).toISOString().slice(0, 16);
}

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
