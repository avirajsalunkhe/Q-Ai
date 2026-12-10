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

/** A main-navigation section. */
export interface NavSection {
  to: string;
  label: string;
  /** Project permission (checked in the selected project). */
  projectPermission?: string;
  /** Global permissions; the section is visible when the user has any of them. */
  anyGlobal?: string[];
}

export const NAV_SECTIONS: NavSection[] = [
  { to: "/", label: "Overview" },
  { to: "/studio", label: "AI Studio", projectPermission: "exploration.run" },
  { to: "/projects", label: "Projects" },
  {
    to: "/explorer",
    label: "Application Explorer",
    projectPermission: "exploration.read",
  },
  {
    to: "/test-cases",
    label: "Test Cases",
    projectPermission: "generation.read",
  },
  {
    to: "/repository",
    label: "Test Repository",
    projectPermission: "script.read",
  },
  {
    to: "/execution",
    label: "Test Execution",
    projectPermission: "execution.read",
  },
  {
    to: "/history",
    label: "Execution History",
    projectPermission: "execution.read",
  },
  {
    to: "/maintenance",
    label: "Maintenance",
    projectPermission: "exploration.read",
  },
  { to: "/reports", label: "Reports", projectPermission: "report.read" },
  { to: "/logs", label: "Live Logs", projectPermission: "project.read" },
  { to: "/agents", label: "AI Agents", projectPermission: "project.read" },
  { to: "/schedules", label: "Schedules", projectPermission: "schedule.read" },
  {
    to: "/notifications",
    label: "Notifications",
    projectPermission: "project.read",
  },
  { to: "/analytics", label: "Analytics", projectPermission: "report.read" },
  {
    to: "/integrations",
    label: "Integrations",
    projectPermission: "project.read",
  },
  { to: "/settings", label: "Settings" },
  {
    to: "/admin",
    label: "Administration",
    anyGlobal: [
      "user.manage",
      "role.manage",
      "network.manage",
      "ai.provider.manage",
      "execution.limits.manage",
    ],
  },
];

/**
 * Sections the user may open. Project sections need a selected project and the permission in it; without
 * a selected project they are hidden (the Projects page lets the user pick one).
 */
export function visibleSections(
  sections: readonly NavSection[],
  global: ReadonlySet<string>,
  project: ReadonlySet<string> | null,
): NavSection[] {
  return sections.filter((s) => {
    if (s.anyGlobal && !s.anyGlobal.some((p) => global.has(p))) return false;
    if (s.projectPermission && !(project && project.has(s.projectPermission)))
      return false;
    return true;
  });
}

/** Administration sub-pages (global permissions). */
export const ADMIN_ITEMS: NavItem[] = [
  { to: "/users", label: "Users", requires: "user.manage" },
  { to: "/roles", label: "Roles", requires: "role.manage" },
  {
    to: "/admin/network",
    label: "Network allowlist",
    requires: "network.manage",
  },
  { to: "/admin/ai", label: "AI providers", requires: "ai.provider.manage" },
  {
    to: "/admin/execution",
    label: "Execution limits",
    requires: "execution.limits.manage",
  },
  { to: "/system", label: "System status" },
];

export type ProjectTab =
  | "settings"
  | "members"
  | "environments"
  | "credentials"
  | "auth-profiles"
  | "ai"
  | "ci"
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
  { key: "ai", label: "AI policy", requires: "ai.usage.read" },
  { key: "ci", label: "CI tokens", requires: "project.update" },
  { key: "audit", label: "Audit log", requires: "audit.read" },
];

export function visibleItems<T extends { requires?: string }>(
  items: readonly T[],
  granted: ReadonlySet<string>,
): T[] {
  return items.filter((item) => !item.requires || granted.has(item.requires));
}
