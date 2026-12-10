import { describe, expect, it } from "vitest";
import {
  ADMIN_ITEMS,
  NAV_SECTIONS,
  PROJECT_TABS,
  visibleItems,
  visibleSections,
} from "../src/lib/navigation";
import { parseVariables } from "../src/pages/project/EnvironmentsTab";
import { parseList } from "../src/pages/project/SettingsTab";
import { tokenFromHash } from "../src/pages/OneTimeLinkPage";

describe("permission-based navigation", () => {
  const sections = (global: string[], project: string[] | null) =>
    visibleSections(
      NAV_SECTIONS,
      new Set(global),
      project ? new Set(project) : null,
    ).map((s) => s.to);

  it("defines all seventeen sections", () => {
    expect(NAV_SECTIONS).toHaveLength(17);
    expect(new Set(NAV_SECTIONS.map((s) => s.to)).size).toBe(17);
  });

  it("hides project sections until a project with the permission is selected", () => {
    expect(sections([], null)).toEqual(["/", "/projects", "/settings"]);
    const viewer = sections([], ["project.read", "exploration.read"]);
    expect(viewer).toEqual(
      expect.arrayContaining(["/explorer", "/logs", "/agents"]),
    );
    expect(viewer).not.toContain("/studio");
    expect(viewer).not.toContain("/execution");
    expect(sections([], ["project.read", "exploration.run"])).toContain(
      "/studio",
    );
  });

  it("shows administration only with an admin global permission", () => {
    expect(sections([], null)).not.toContain("/admin");
    expect(sections(["network.manage"], null)).toContain("/admin");
    const viewer = visibleItems(ADMIN_ITEMS, new Set()).map((i) => i.to);
    expect(viewer).toEqual(["/system"]);
    const admin = visibleItems(
      ADMIN_ITEMS,
      new Set(["user.manage", "role.manage", "network.manage"]),
    ).map((i) => i.to);
    expect(admin).toEqual(
      expect.arrayContaining(["/users", "/roles", "/admin/network"]),
    );
  });
  it("filters project tabs by project permissions", () => {
    const tabs = visibleItems(
      PROJECT_TABS,
      new Set(["project.read", "environment.read"]),
    ).map((t) => t.key);
    expect(tabs).toEqual(["settings", "environments"]);
    expect(visibleItems(PROJECT_TABS, new Set())).toEqual([]);
  });
});

describe("form parsing", () => {
  it("parses de-duplicated lists from lines and commas", () => {
    expect(
      parseList("a.example.com\n b.example.com , a.example.com\n\n"),
    ).toEqual(["a.example.com", "b.example.com"]);
  });

  it("parses KEY=value variables and keeps '=' inside values", () => {
    expect(
      parseVariables("TENANT=acme\nQUERY=a=b\nnot-a-pair\n=empty"),
    ).toEqual({ TENANT: "acme", QUERY: "a=b" });
  });

  it("accepts only well-formed one-time tokens from the URL fragment", () => {
    const token = "A".repeat(43);
    expect(tokenFromHash(`#token=${token}`)).toBe(token);
    expect(tokenFromHash("#token=short")).toBeNull();
    expect(
      tokenFromHash("#token=<script>alert(1)</script>xxxxxxxxxxxx"),
    ).toBeNull();
    expect(tokenFromHash("")).toBeNull();
  });
});
