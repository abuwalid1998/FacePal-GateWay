// Administration (AD-02, AD-03, ADR-0045): the bank's users with each role and where it comes from,
// and the roles: the BRD matrix for the standard roles and the bank's clones. Every change is an
// action a second administrator approves; the policy in the BFF decides, never this page.

export const STANDARD_ROLES = ["ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE"] as const;

/** The matrix's levels: view, masked view, act (maker), approve (checker). */
export const LEVELS = ["V", "M", "A", "P"] as const;
export type Level = (typeof LEVELS)[number];

export interface UserRole {
  role: string;
  /** "directory": the bank's identity provider maps it at sign-in; "dashboard": granted here. */
  source: "directory" | "dashboard";
}

export interface AdminUser {
  id: string;
  username: string;
  name: string;
  enabled: boolean;
  created_at?: string;
  roles: UserRole[];
  self: boolean;
}

export interface UsersPage {
  items: AdminUser[];
  next_cursor?: string;
  allowed_actions: string[];
}

export interface StandardRole {
  name: string;
  grants: Record<string, string>;
  forbidden: string[];
}

export interface CustomRole {
  name: string;
  base: string;
  grants: Record<string, string>;
  created_at: string;
  /** False while the bank's sign-on has no `dashboard-<name>` group: nobody can hold it yet. */
  in_sign_on?: boolean;
}

export interface RolesPage {
  standard: StandardRole[];
  permissions: string[];
  custom: CustomRole[];
  allowed_actions: string[];
}

const SEARCH = /^[\p{L}\p{N} ._@-]{1,64}$/u;
const ROLE_NAME = /^[A-Z][A-Z0-9-]{1,39}$/;

/** The users search the BFF accepts: empty, or 1 to 64 letters, digits, spaces and . _ @ - */
export const validSearch = (q: string) => q === "" || SEARCH.test(q);

/** A clone's name: capitals, digits and hyphens, 2 to 40, starting with a letter, not a standard role. */
export const validRoleName = (n: string) => ROLE_NAME.test(n) && !(STANDARD_ROLES as readonly string[]).includes(n);

/** What a role change may offer: grant what the user does not hold, take back only what the dashboard granted. */
export function roleChoices(user: AdminUser, all: string[]): { grant: string[]; revoke: string[] } {
  const held = new Set(user.roles.map((r) => r.role));
  return {
    grant: all.filter((r) => !held.has(r)),
    revoke: user.roles.filter((r) => r.source === "dashboard").map((r) => r.role),
  };
}

/** `change_user_roles` parameters, or null while nothing is chosen. */
export function rolesChange(grant: string[], revoke: string[]): { grant?: string[]; revoke?: string[] } | null {
  if (grant.length === 0 && revoke.length === 0) return null;
  return { ...(grant.length ? { grant } : {}), ...(revoke.length ? { revoke } : {}) };
}

/** The base role's own grants, without what its family may never hold: where a clone starts. */
export function startingGrants(base: StandardRole | undefined): Record<string, Level> {
  if (!base) return {};
  const out: Record<string, Level> = {};
  for (const [perm, level] of Object.entries(base.grants)) {
    if (!base.forbidden.includes(perm) && (LEVELS as readonly string[]).includes(level)) out[perm] = level as Level;
  }
  return out;
}

/** `change_custom_role` parameters for a definition, or null while the name or grants are not right. */
export function definition(name: string, base: StandardRole | undefined, grants: Record<string, Level | "">): { base: string; grants: Record<string, Level> } | null {
  if (!base || !validRoleName(name)) return null;
  const kept: Record<string, Level> = {};
  for (const [perm, level] of Object.entries(grants)) {
    if (!level) continue;
    if (base.forbidden.includes(perm)) return null;
    kept[perm] = level;
  }
  return { base: base.name, grants: kept };
}

// AD-05 ----------------------------------------------------------------------------------------

export interface AuditEntry {
  position: number;
  id: string;
  at: string;
  user_id: string;
  roles: string;
  event: string;
  object: string;
  outcome: string;
  unmasked: boolean;
  trace_id?: string;
  /** Where the person acted from; entries the dashboard makes itself have none (ADR-0071). */
  client_ip?: string;
  change?: AuditChange;
}

/** What a change set: only the values that differ. A very long one keeps the names and a SHA-256. */
export interface AuditChange {
  before?: Record<string, unknown>;
  after?: Record<string, unknown>;
  changed?: string[];
  sha256?: string;
}

/** One line per value: its name, what it was and what it is. */
export function changeLines(c: AuditChange): { name: string; before?: string; after?: string }[] {
  const text = (v: unknown) => (v === undefined ? undefined : typeof v === "string" ? v : JSON.stringify(v));
  const names = c.changed ?? [...new Set([...Object.keys(c.before ?? {}), ...Object.keys(c.after ?? {})])].sort();
  return names.map((name) => ({ name, before: text(c.before?.[name]), after: text(c.after?.[name]) }));
}

export interface AuditPage {
  items: AuditEntry[];
  next_cursor?: string;
}

export interface ChainCheck {
  ok: boolean;
  entries: number;
  broken_at?: number | null;
}

const EVENT = /^[a-z_.]{1,40}$/;
const USER = /^[A-Za-z0-9_.@-]{1,80}$/;

export const validEvent = (e: string) => e === "" || EVENT.test(e);
export const validUser = (u: string) => u === "" || USER.test(u);

// AD-07 ----------------------------------------------------------------------------------------

export const DAYS = ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"] as const;
export type Day = (typeof DAYS)[number];

export interface Holiday {
  date: string;
  name: string;
}

export interface BankSettings {
  name: string;
  time_zone: string;
  currencies: string[];
  business_days: Day[];
  holidays: Holiday[];
  /** Working hours, HH:MM in the bank's own time (BR-13, ADR-0070); versions from before have none. */
  work_start?: string;
  work_end?: string;
  /** BR-10 and BR-11 (ADR-0080); absent while the bank keeps the defaults. */
  unmasked_views_per_day?: number;
  export_approval_rows?: number;
}

export interface SettingsVersion {
  version: number;
  settings: BankSettings;
  rolled_back_from?: number;
  action_id: string;
  created_at: string;
}

export interface SettingsPage {
  current: SettingsVersion | null;
  history: SettingsVersion[];
  allowed_actions: string[];
}

const TEXT = /^[\p{L}\p{N}\p{M} .,'&()/-]{1,80}$/u;

/** The two limits: the default and what the BFF accepts (ADR-0080). */
export const LIMITS = {
  unmasked_views_per_day: { first: 200, min: 10, max: 1000 },
  export_approval_rows: { first: 10000, min: 100, max: 50000 },
} as const;

export function validLimit(key: keyof typeof LIMITS, text: string): boolean {
  return /^[1-9][0-9]{0,5}$/.test(text) && Number(text) >= LIMITS[key].min && Number(text) <= LIMITS[key].max;
}

export const validName = (n: string) => TEXT.test(n);

/** An IANA time zone this browser knows, such as Asia/Hebron. */
export function validZone(z: string): boolean {
  if (!/^[A-Za-z_]+(\/[A-Za-z0-9_+-]+)+$|^UTC$/.test(z)) return false;
  try {
    new Intl.DateTimeFormat("en", { timeZone: z });
    return true;
  } catch {
    return false;
  }
}

const TIME = /^([01][0-9]|2[0-3]):[0-5][0-9]$/;

/** Working hours the BFF takes: both HH:MM, the end after the start. */
export const validHours = (start: string, end: string) => TIME.test(start) && TIME.test(end) && end > start;

/** "ILS, JOD usd" to ["ILS", "JOD", "USD"]; null unless 1 to 10 distinct three-letter codes. */
export function parseCurrencies(text: string): string[] | null {
  const codes = text
    .split(/[\s,]+/)
    .filter(Boolean)
    .map((c) => c.toUpperCase());
  if (codes.length < 1 || codes.length > 10 || new Set(codes).size !== codes.length || codes.some((c) => !/^[A-Z]{3}$/.test(c))) return null;
  return codes;
}

/** A real calendar date written YYYY-MM-DD. */
export function validDate(d: string): boolean {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(d);
  if (!m) return false;
  const [y, mo, day] = [Number(m[1]), Number(m[2]), Number(m[3])];
  const t = new Date(Date.UTC(y, mo - 1, day));
  return t.getUTCFullYear() === y && t.getUTCMonth() === mo - 1 && t.getUTCDate() === day;
}

/** One holiday a line, "2026-12-25 Christmas"; null when a line is not a date and a name, or a date repeats. */
export function parseHolidays(text: string): Holiday[] | null {
  const lines = text
    .split("\n")
    .map((l) => l.trim())
    .filter(Boolean);
  if (lines.length > 100) return null;
  const out: Holiday[] = [];
  for (const l of lines) {
    const m = /^(\S+)\s+(.+)$/.exec(l);
    if (!m || !validDate(m[1]!) || !validName(m[2]!.trim())) return null;
    out.push({ date: m[1]!, name: m[2]!.trim() });
  }
  return new Set(out.map((h) => h.date)).size === out.length ? out : null;
}

export const holidaysText = (hs: Holiday[]) => hs.map((h) => `${h.date} ${h.name}`).join("\n");

// IN-08 ----------------------------------------------------------------------------------------

export interface MaintenanceWindow {
  id: string;
  service: string;
  starts_at: string;
  ends_at: string;
  cancelled_at?: string;
  state: "SCHEDULED" | "ACTIVE" | "ENDED" | "CANCELLED";
}

export interface MaintenancePage {
  items: MaintenanceWindow[];
  allowed_actions: string[];
}

const HOUR = 3_600_000;

/** What is wrong with a window, as the BFF checks it: null when it may be proposed. */
export function windowProblem(starts: string | null, ends: string | null, now: number): "startsInvalid" | "endsInvalid" | null {
  if (!starts || Date.parse(starts) > now + 90 * 24 * HOUR) return "startsInvalid";
  if (!ends) return "endsInvalid";
  const s = Date.parse(starts);
  const e = Date.parse(ends);
  if (e <= s || e - s > 72 * HOUR || e <= now) return "endsInvalid";
  return null;
}
