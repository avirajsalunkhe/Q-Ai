import { describe, expect, it } from "vitest";
import { NAV_ITEMS, PROJECT_TABS, visibleItems } from "../src/lib/navigation";
import { parseVariables } from "../src/pages/project/EnvironmentsTab";
import { parseList } from "../src/pages/project/SettingsTab";
import { tokenFromHash } from "../src/pages/OneTimeLinkPage";

describe("permission-based navigation", () => {
  it("shows admin pages only with the matching global permission", () => {
    const viewer = visibleItems(NAV_ITEMS, new Set()).map((i) => i.to);
    expect(viewer).toContain("/projects");
    expect(viewer).not.toContain("/users");
    expect(viewer).not.toContain("/roles");
    expect(viewer).not.toContain("/admin/network");

    const admin = visibleItems(
      NAV_ITEMS,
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
