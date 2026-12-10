import { describe, expect, it } from "vitest";
import {
  allCookiesExpired,
  cookieState,
  signInRequest,
} from "../src/discovery/auth.js";
import { jsonShape, redact } from "../src/discovery/redact.js";
import { canonicalUrl, routeKey } from "../src/discovery/routes.js";
import {
  classifyControl,
  classifyLink,
  type ControlFacts,
} from "../src/discovery/safety.js";

const O = "https://app.example.test";

const control = (f: Partial<ControlFacts>): ControlFacts => ({
  tag: "button",
  role: null,
  type: "button",
  label: "",
  ariaExpanded: null,
  ariaControls: null,
  ariaHaspopup: null,
  ariaSelected: null,
  inForm: false,
  isSummary: false,
  hasHref: false,
  hasOnclick: false,
  ...f,
});

describe("link policy", () => {
  it("follows plain same-origin links only", () => {
    expect(
      classifyLink(`${O}/inventory/products`, "Products", O, []).follow,
    ).toBe(true);
    expect(classifyLink("https://other.test/", "Docs", O, []).kind).toBe(
      "EXTERNAL",
    );
    expect(classifyLink("mailto:x@y.test", "Mail", O, []).follow).toBe(false);
  });

  it("does not trust GET: URLs and labels naming state changes are blocked", () => {
    expect(classifyLink(`${O}/logout`, "Bye", O, []).kind).toBe("BLOCKED");
    expect(
      classifyLink(`${O}/admin/reset?confirm=1`, "Maintenance", O, []).kind,
    ).toBe("BLOCKED");
    expect(classifyLink(`${O}/items/7`, "Delete item", O, []).kind).toBe(
      "BLOCKED",
    );
    expect(classifyLink(`${O}/users?action=deactivate`, "Go", O, []).kind).toBe(
      "BLOCKED",
    );
    expect(classifyLink(`${O}/account`, "Sign out", O, []).kind).toBe(
      "BLOCKED",
    );
    expect(classifyLink(`${O}/deleteUser`, "x", O, []).kind).toBe("BLOCKED"); // camelCase split
  });

  it("applies environment deny patterns and skips downloads", () => {
    expect(
      classifyLink(`${O}/billing/plans`, "Plans", O, ["/billing"]).kind,
    ).toBe("BLOCKED");
    expect(classifyLink(`${O}/report.pdf`, "Report", O, []).kind).toBe(
      "DOWNLOAD",
    );
    expect(classifyLink(`${O}/r`, "Report", O, [], true).kind).toBe("DOWNLOAD");
  });
});

describe("control policy (reveal-only clicks)", () => {
  it("clicks tabs, disclosures, menus and dialog openers", () => {
    expect(
      classifyControl(
        control({ role: "tab", ariaControls: "p1", label: "History" }),
      ).component,
    ).toBe("TAB");
    expect(
      classifyControl(
        control({ tag: "summary", isSummary: true, label: "Details" }),
      ).safety,
    ).toBe("REVEAL");
    expect(
      classifyControl(
        control({
          ariaExpanded: "false",
          ariaControls: "m",
          ariaHaspopup: "menu",
          label: "More",
        }),
      ).component,
    ).toBe("MENU");
    expect(
      classifyControl(
        control({
          ariaHaspopup: "dialog",
          ariaControls: "d",
          label: "New product",
        }),
      ).component,
    ).toBe("DIALOG");
  });

  it("never clicks submits, action buttons or unknown controls", () => {
    expect(
      classifyControl(control({ type: "submit", label: "Save" })).safety,
    ).toBe("BLOCKED");
    expect(
      classifyControl(control({ type: null, inForm: true, label: "Go" }))
        .safety,
    ).toBe("BLOCKED");
    expect(
      classifyControl(control({ label: "Delete", hasOnclick: true })).safety,
    ).toBe("BLOCKED");
    expect(
      classifyControl(
        control({
          ariaExpanded: "false",
          ariaControls: "x",
          label: "Remove filters",
        }),
      ).safety,
    ).toBe("BLOCKED");
    expect(
      classifyControl(
        control({
          ariaHaspopup: "dialog",
          ariaControls: "d",
          label: "Approve order",
        }),
      ).safety,
    ).toBe("BLOCKED");
    expect(classifyControl(control({ label: "" })).safety).toBe("UNCLASSIFIED");
    expect(classifyControl(control({ label: "Widgets" })).safety).toBe(
      "UNCLASSIFIED",
    );
  });
});

describe("routes", () => {
  it("templates ids and keeps client routes", () => {
    expect(routeKey(`${O}/inventory/products/101?tab=2`)).toBe(
      "/inventory/products/{id}",
    );
    expect(routeKey(`${O}/Users/3f2504e0-4f89-11d3-9a0c-0305e82c3301/`)).toBe(
      "/users/{id}",
    );
    expect(routeKey(`${O}/index.html#/orders/77`)).toBe("#/orders/{id}");
    expect(canonicalUrl("https://u:p@app.example.test/a#section")).toBe(
      `${O}/a`,
    );
  });
});

describe("redaction", () => {
  it("removes secrets and personal data, keeps structure", () => {
    const out = redact(
      "mail ada@acme.example, call +1 415-555-0199, Authorization: Bearer abcdefghijk123, token=xyz123",
    );
    expect(out).not.toContain("acme.example");
    expect(out).not.toContain("555-0199");
    expect(out).not.toContain("abcdefghijk123");
    expect(out).not.toContain("xyz123");
    expect(
      jsonShape({
        id: 1,
        owner: { email: "a@b.test" },
        tags: ["x"],
        "a@b.test": true,
      }),
    ).toEqual({
      id: "number",
      owner: { email: "string" },
      tags: ["string"],
      "[key]": "boolean",
    });
  });
});

describe("session handling", () => {
  it("detects expired persistent cookies; session cookies count as live", () => {
    const base = {
      domain: "h",
      path: "/",
      httpOnly: true,
      secure: true,
      sameSite: "Lax" as const,
    };
    expect(
      allCookiesExpired({
        cookies: [{ ...base, name: "a", value: "1", expires: 1 }],
        origins: [],
      }),
    ).toBe(true);
    expect(
      allCookiesExpired({
        cookies: [{ ...base, name: "a", value: "1", expires: -1 }],
        origins: [],
      }),
    ).toBe(false);
    const state = cookieState("sid=abc; theme=dark", O);
    expect(state.cookies.map((c) => [c.name, c.domain, c.secure])).toEqual([
      ["sid", "app.example.test", true],
      ["theme", "app.example.test", true],
    ]);
  });

  it("lets only sign-in endpoints write during automated sign-in", () => {
    const allowed = signInRequest({
      id: "x",
      name: "p",
      kind: "USERNAME_PASSWORD",
      requiresInteraction: false,
      settings: {},
    });
    expect(allowed(`${O}/login`)).toBe(true);
    expect(allowed(`${O}/api/auth/token`)).toBe(true);
    expect(allowed(`${O}/api/activity`)).toBe(false);
    expect(allowed(`${O}/orders`)).toBe(false);
  });
});
