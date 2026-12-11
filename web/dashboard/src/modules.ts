// BRD "Dashboard map": twelve modules in this order, grouped. The BFF's policy decides which a
// user may open (GET /api/me "modules"); the browser only hides what the policy did not grant.
import type { Key } from "./i18n";

export interface Module {
  id: string;
  path: string;
  group: "watch" | "investigate" | "act" | "report" | "configure" | "all";
  built: boolean;
}

export const MODULES: Module[] = [
  { id: "overview", path: "/overview", group: "watch", built: true },
  { id: "live_monitor", path: "/live", group: "watch", built: false },
  { id: "transactions", path: "/transactions", group: "investigate", built: true },
  { id: "face_recognition", path: "/face-checks", group: "investigate", built: false },
  { id: "fraud_centre", path: "/fraud", group: "investigate", built: false },
  { id: "customers", path: "/customers", group: "investigate", built: false },
  { id: "merchants", path: "/merchants", group: "investigate", built: false },
  { id: "exceptions", path: "/exceptions", group: "act", built: false },
  { id: "reports", path: "/reports", group: "report", built: false },
  { id: "integrations", path: "/integrations", group: "configure", built: false },
  { id: "administration", path: "/administration", group: "configure", built: false },
  { id: "notifications", path: "/notifications", group: "all", built: false },
];

export const GROUPS = ["watch", "investigate", "act", "report", "configure", "all"] as const;

export const moduleKey = (m: Module) => `module.${m.id}` as Key;
export const groupKey = (g: Module["group"]) => `group.${g}` as Key;

/** The module a path belongs to (deep links, CM-03). */
export function moduleOf(path: string): Module | undefined {
  return MODULES.find((m) => path === m.path || path.startsWith(m.path + "/"));
}

/** Modules the user may open, in BRD order. */
export function visible(granted: string[]): Module[] {
  return MODULES.filter((m) => granted.includes(m.id));
}
