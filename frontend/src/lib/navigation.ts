/**
 * Permission-based navigation. This only hides what the user cannot use: every endpoint enforces the same
 * permissions server-side (hidden is not the same as forbidden).
 */

export interface NavItem {
  to: string;
  label: string;
  /** Global permission needed to see the item; absent = every signed-in user. */
  requires?: string;
}

export const NAV_ITEMS: NavItem[] = [
  { to: "/projects", label: "Projects" },
  { to: "/users", label: "Users", requires: "user.manage" },
  { to: "/roles", label: "Roles", requires: "role.manage" },
  {
    to: "/admin/network",
    label: "Network allowlist",
    requires: "network.manage",
  },
  { to: "/account", label: "My account" },
  { to: "/system", label: "System status" },
];

export type ProjectTab =
  | "settings"
  | "members"
  | "environments"
  | "credentials"
  | "auth-profiles"
  | "audit";

export interface ProjectTabItem {
  key: ProjectTab;
  label: string;
  /** Project permission needed to see the tab. */
  requires: string;
}

export const PROJECT_TABS: ProjectTabItem[] = [
  { key: "settings", label: "Settings", requires: "project.read" },
  { key: "members", label: "Members", requires: "member.read" },
  { key: "environments", label: "Environments", requires: "environment.read" },
  { key: "credentials", label: "Credentials", requires: "credential.read" },
  { key: "auth-profiles", label: "Auth profiles", requires: "credential.read" },
  { key: "audit", label: "Audit log", requires: "audit.read" },
];

export function visibleItems<T extends { requires?: string }>(
  items: readonly T[],
  granted: ReadonlySet<string>,
): T[] {
  return items.filter((item) => !item.requires || granted.has(item.requires));
}
