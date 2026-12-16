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
