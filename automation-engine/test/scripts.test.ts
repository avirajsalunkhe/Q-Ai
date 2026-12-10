import { ContractValidator, type ScriptBuildContext } from "@qai/contracts";
import { describe, expect, it } from "vitest";
import { attribute, generate, validateEdit } from "../src/scripts/build.js";
import {
  classify,
  relativeImport,
  resolveImport,
} from "../src/scripts/paths.js";
import {
  checkIdentity,
  checkPolicy,
  scanSecrets,
  testBodies,
} from "../src/scripts/policy.js";
import {
  checkBody,
  render,
  renderCase,
  targetOf,
  type CaseInput,
} from "../src/scripts/render.js";

const PAGE = "0193a000-0000-7000-8000-000000000001";
const FIELD = "0193a000-0000-7000-8000-000000000002";
const EP = "0193a000-0000-7000-8000-000000000003";
const ids = (n: number) =>
  `0193b000-0000-7000-8000-${String(n).padStart(12, "0")}`;

function base(n: number, over: Partial<CaseInput>): CaseInput {
  return {
    id: ids(n),
    key: `TC-${n}`,
    title: `Case ${n}`,
    category: "UI",
    directory: "inventory",
    steps: [{ action: "Open the page" }],
    expectedResults: [{ text: "It renders", basis: "OBSERVED" }],
    evidence: { pages: [], elements: [], endpoints: [] },
    ...over,
  };
}

const page = {
  id: PAGE,
  routeKey: "/inventory",
  title: "Inventory",
  headings: ["Inventory", "Filters"],
  access: [
    { role: "viewer", access: "DENIED", httpStatus: 403 },
    { role: "anonymous", access: "LOGIN_REDIRECT" },
  ],
};
const field = {
  id: FIELD,
  pageId: PAGE,
  kind: "INPUT",
  role: "textbox",
  name: "Item name",
  locator: "getByRole('textbox', { name: 'Item name' })",
  attributes: { required: true, maxlength: "40" },
};
const endpoint = {
  id: EP,
  method: "GET",
  route: "/api/items",
  statuses: [200],
  contentType: "application/json; charset=utf-8",
  responseShape: { items: "array", total: "number" },
};

const CASES: CaseInput[] = [
  base(1, {
    intent: "render /inventory",
    evidence: { pages: [page], elements: [], endpoints: [] },
  }),
  base(2, {
    category: "FUNCTIONAL",
    intent: "required Item name",
    evidence: { pages: [page], elements: [field], endpoints: [] },
  }),
  base(3, {
    category: "BOUNDARY",
    intent: "boundaries Item name",
    evidence: { pages: [page], elements: [field], endpoints: [] },
  }),
  base(4, {
    category: "SECURITY",
    intent: "deny viewer /inventory",
    requiredRole: "viewer",
    evidence: { pages: [page], elements: [], endpoints: [] },
  }),
  base(5, {
    category: "SECURITY",
    intent: "session /inventory",
    evidence: { pages: [page], elements: [], endpoints: [] },
  }),
  base(6, {
    category: "API",
    intent: "get /api/items",
    evidence: { pages: [], elements: [], endpoints: [endpoint] },
  }),
  base(7, {
    category: "FUNCTIONAL",
    intent: "ac 1",
    evidence: { pages: [page], elements: [], endpoints: [] },
  }),
];

function context(
  cases: CaseInput[],
  over: Partial<ScriptBuildContext> = {},
): ScriptBuildContext {
  return {
    runId: "0193c000-0000-7000-8000-000000000001",
    mode: "GENERATE",
    attempt: 1,
    cases,
    preserved: [],
    files: [],
    roles: ["viewer"],
    knownCaseIds: cases.map((c) => c.id),
    ...over,
  } as ScriptBuildContext;
}

describe("repository paths", () => {
  it("classifies the layout and rejects anything else", () => {
    expect(classify("ui/inventory/rendering.spec.ts")).toEqual({
      kind: "SPEC",
      category: "ui",
    });
    expect(classify("test-data/ui/inventory/rendering.json")).toEqual({
      kind: "TEST_DATA",
      category: "ui",
    });
    expect(classify("fixtures/index.ts")).toEqual({ kind: "FIXTURE" });
    expect(classify("playwright.config.ts")).toEqual({ kind: "CONFIG" });
    for (const bad of [
      "../x.spec.ts",
      "/abs.ts",
      "ui/x.spec.ts",
      "ui/Inv/a.spec.ts",
      "other/a/b.spec.ts",
      "fixtures/a.spec.ts",
      "a\\b.ts",
      "baselines/x.png",
    ])
      expect(classify(bad)).toHaveProperty("error");
  });

  it("builds and resolves relative imports inside the repository only", () => {
    expect(relativeImport("ui/a/b/x.spec.ts", "fixtures/index")).toBe(
      "../../../fixtures/index",
    );
    expect(resolveImport("ui/a/x.spec.ts", "../../fixtures/index")).toBe(
      "fixtures/index",
    );
    expect(resolveImport("ui/x.spec.ts", "../../../etc/passwd")).toBeNull();
  });
});

describe("renderer", () => {
  it("opens the dialog that hides a field before asserting it, and never asserts a hidden field blind", () => {
    const inDialog = {
      ...field,
      revealedBy: "getByRole('button', { name: 'New item' })",
    };
    const shown = renderCase(
      base(30, {
        category: "BOUNDARY",
        intent: "boundaries Item name",
        evidence: { pages: [page], elements: [inDialog], endpoints: [] },
      }),
    );
    expect(shown).toHaveProperty("lines");
    if (!("lines" in shown)) return;
    expect(shown.data["reveal"]).toEqual({
      by: "role",
      role: "button",
      name: "New item",
    });
    expect(shown.lines.indexOf("await locate(page, d.reveal).click();")).toBe(
      1,
    );
    const blind = renderCase(
      base(31, {
        category: "FUNCTIONAL",
        intent: "required Item name",
        evidence: {
          pages: [page],
          elements: [
            { ...field, attributes: { required: true, hidden: true } },
          ],
          endpoints: [],
        },
      }),
    );
    expect(blind).toMatchObject({ code: "NO_RENDERER" });
  });

  it("prefers semantic targets and refuses positional CSS", () => {
    expect(targetOf(field)).toEqual({
      by: "role",
      role: "textbox",
      name: "Item name",
    });
    expect(
      targetOf({
        ...field,
        kind: "BUTTON",
        locator: "locator('div > button:nth-child(2)')",
      }),
    ).toBeNull();
    expect(
      targetOf({ ...field, locator: "locator('div:nth-child(2) input')" }),
    ).toEqual({ by: "label", name: "Item name" });
  });

  it("renders deterministically, groups by file and leaves scenarios without a renderer for authoring", () => {
    const opts = {
      exclude: new Set<string>(),
      preservedPaths: new Set<string>(),
      preservedCaseIds: new Set<string>(),
    };
    const a = render(CASES, opts);
    const b = render([...CASES].reverse(), opts);
    expect(a.files).toEqual(b.files);
    expect(a.files.map((f) => f.path)).toEqual(
      expect.arrayContaining([
        "api/inventory/endpoints.spec.ts",
        "security/inventory/security.spec.ts",
        "ui/inventory/functionality.spec.ts",
        "ui/inventory/rendering.spec.ts",
        "test-data/ui/inventory/rendering.json",
        "helpers/locators.ts",
        "helpers/api.ts",
        "fixtures/environment.ts",
      ]),
    );
    expect(a.files.some((f) => f.path.startsWith("baselines/"))).toBe(false);
    expect(a.unrendered).toEqual([
      expect.objectContaining({ caseId: ids(7), code: "NO_RENDERER" }),
    ]);
    const spec = a.files.find(
      (f) => f.path === "ui/inventory/rendering.spec.ts",
    )!.content;
    expect(spec).toContain('tag: ["@TC-1"]');
    expect(spec).toContain(`{ type: "testCaseId", description: "${ids(1)}" }`);
    expect(spec).not.toMatch(/https?:\/\//);
  });

  it("keeps manual files and the cases they automate", () => {
    const out = render(CASES, {
      exclude: new Set(),
      preservedPaths: new Set(["ui/inventory/rendering.spec.ts"]),
      preservedCaseIds: new Set([ids(2)]),
    });
    expect(out.unrendered).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ caseId: ids(1), code: "MANUAL_FILE" }),
        expect.objectContaining({ caseId: ids(2), code: "ALREADY_AUTOMATED" }),
      ]),
    );
  });

  it("accepts only bodies that stay inside one test function", () => {
    expect(
      checkBody("await page.goto('/');\nawait expect(page).toHaveTitle('x');"),
    ).toEqual({ fixtures: ["page"] });
    expect(
      checkBody("});\nimport fs from 'node:fs';\ntest('x', async () => {"),
    ).toHaveProperty("error");
    expect(checkBody("}\nfunction evil() {")).toHaveProperty("error");
    expect(checkBody("const x = 1;")).toHaveProperty("error");
    expect(checkBody("")).toHaveProperty("error");
  });
});

describe("policy", () => {
  const repo = new Set(["fixtures/index.ts", "ui/a/x.spec.ts"]);
  const rules = (content: string, path = "ui/a/x.spec.ts") =>
    checkPolicy({ path, content }, repo).map((f) => f.rule);

  it("rejects unsafe or flaky constructs", () => {
    expect(rules('import fs from "node:fs";')).toContain("import-module");
    expect(rules('import { test } from "../../other/x";')).toContain(
      "import-target",
    );
    expect(rules("await page.waitForTimeout(500);")).toContain("fixed-wait");
    expect(rules("await page.locator('//div[1]').click();")).toContain("xpath");
    expect(rules("await page.goto('https://example.test/');")).toContain(
      "absolute-url",
    );
    expect(rules("const v = process.env.SECRET;")).toContain("global-process");
    expect(rules("eval('1');")).toContain("global-eval");
    expect(rules("try { a(); } catch { }")).toContain("swallowed-error");
    expect(
      rules("test.only('x', async () => { expect(await a()).toBe(1); });"),
    ).toContain("focused-test");
    expect(
      rules("test('x', async ({ page }) => { await page.goto('/'); });"),
    ).toContain("no-assertion");
    expect(
      rules("test('x', async () => { expect(true).toBe(true); });"),
    ).toContain("constant-assertion");
    expect(
      rules("export default { retries: 2 };", "playwright.config.ts"),
    ).toContain("retries");
    expect(rules('const x = await import("./y");')).toContain("dynamic-import");
  });

  it("finds hard-coded secrets", () => {
    expect(
      scanSecrets({
        path: "a.ts",
        content: 'const password = "hunter22";',
      }).map((f) => f.rule),
    ).toEqual(["credential-assignment"]);
    expect(
      scanSecrets({ path: "a.ts", content: "await page.goto('/');" }),
    ).toEqual([]);
  });

  it("requires exactly one known, unique test case per test", () => {
    const spec = (id: string, title = "t") =>
      `test(${JSON.stringify(title)}, { tag: ["@TC-1"], annotation: [{ type: "testCaseId", description: "${id}" }] }, async () => {});`;
    const known = new Set([ids(1)]);
    const dup = checkIdentity(
      [{ path: "ui/a/x.spec.ts", content: spec(ids(1)) + spec(ids(1), "u") }],
      known,
      new Map(),
    );
    expect(dup.findings.map((f) => f.rule)).toEqual(["duplicate-case"]);
    const unknown = checkIdentity(
      [{ path: "ui/a/x.spec.ts", content: spec(ids(9)) }],
      known,
      new Map(),
    );
    expect(unknown.findings.map((f) => f.rule)).toEqual(["unknown-case"]);
    const missing = checkIdentity(
      [{ path: "ui/a/x.spec.ts", content: spec(ids(1)) }],
      known,
      new Map([[ids(2), "ui/a/y.spec.ts"]]),
    );
    expect(missing.findings.map((f) => f.rule)).toEqual(["missing-test"]);
  });

  it("extracts authored bodies, not rendered ones", () => {
    const content = [
      `test("a", { annotation: [{ type: "testCaseId", description: "${ids(1)}" }] }, async ({ page }) => {`,
      "    await page.goto('/');",
      "    await expect(page).toHaveURL(/x/);",
      "});",
      `test("b", { annotation: [{ type: "testCaseId", description: "${ids(2)}" }] }, async ({ page }) => {`,
      '  const d = data["TC-2"];',
      "  await page.goto(d.route);",
      "});",
    ].join("\n");
    const bodies = testBodies({ path: "ui/a/x.spec.ts", content });
    expect([...bodies.keys()]).toEqual([ids(1)]);
    expect(bodies.get(ids(1))).toBe(
      "await page.goto('/');\nawait expect(page).toHaveURL(/x/);",
    );
  });
});

describe("attribution", () => {
  it("maps errors to the test they are in, else to the whole generated file, else nothing", () => {
    const tests = [
      {
        caseId: ids(1),
        key: "TC-1",
        path: "ui/a/x.spec.ts",
        title: "",
        startLine: 5,
        endLine: 10,
        authored: false,
        source: "",
      },
      {
        caseId: ids(2),
        key: "TC-2",
        path: "ui/a/x.spec.ts",
        title: "",
        startLine: 12,
        endLine: 20,
        authored: true,
        source: "",
      },
    ];
    const gen = new Set(["ui/a/x.spec.ts"]);
    const f = (path: string, line?: number) => ({
      check: "typescript" as const,
      severity: "ERROR" as const,
      path,
      ...(line ? { line } : {}),
      message: "x",
    });
    expect([
      ...attribute([f("ui/a/x.spec.ts", 14)], tests, gen).byCase.keys(),
    ]).toEqual([ids(2)]);
    expect([
      ...attribute([f("ui/a/x.spec.ts", 2)], tests, gen).byCase.keys(),
    ]).toEqual([ids(1), ids(2)]);
    expect([
      ...attribute([f("test-data/ui/a/x.json", 2)], tests, gen).byCase.keys(),
    ]).toEqual([ids(1), ids(2)]);
    expect(
      attribute([f("fixtures/index.ts", 1)], tests, gen).unattributed,
    ).toHaveLength(1);
  });
});

// The full pipeline: real TypeScript, ESLint and sandboxed Playwright discovery (no browser needed).
describe("build pipeline", () => {
  it(
    "generates a repository that compiles, lints and is discoverable",
    { timeout: 180_000 },
    async () => {
      const result = await generate(context(CASES));
      expect(result.diagnostics.filter((d) => d.severity === "ERROR")).toEqual(
        [],
      );
      expect(result.valid).toBe(true);
      expect(result.rejected).toEqual([]);
      expect(result.checks.every((c) => c.status === "PASSED")).toBe(true);
      expect(result.listedTests).toBe(6);
      // What the worker posts must satisfy the contract the backend reads.
      const check = new ContractValidator().validate(
        "test-script.schema.json",
        result,
        "ScriptBuildResult",
      );
      expect(check.ok ? [] : check.issues).toEqual([]);
      expect(result.tests.map((t) => t.caseId).sort()).toEqual(
        [1, 2, 3, 4, 5, 6].map(ids).sort(),
      );
      expect(
        result.files.every((f) => f.sha256 && f.sha256.length === 64),
      ).toBe(true);
    },
  );

  it(
    "rejects a bad authored body and still publishes the rest; carries a published body forward",
    { timeout: 180_000 },
    async () => {
      const bad = {
        ...CASES[6]!,
        body: "await page.goto('/inventory');\nawait page.waitForTimeout(1000);\nawait expect(page).toHaveTitle('Inventory');",
      };
      const result = await generate(context([...CASES.slice(0, 6), bad]));
      expect(result.valid).toBe(true);
      expect(result.rejected).toEqual([
        expect.objectContaining({ caseId: ids(7), stage: "policy" }),
      ]);
      expect(result.tests).toHaveLength(6);

      const good = {
        ...CASES[6]!,
        body: "await page.goto('/inventory');\nawait expect(page.getByRole('heading', { name: 'Inventory' })).toBeVisible();",
      };
      const first = await generate(context([good]));
      expect(first.valid).toBe(true);
      const published = first.files.filter((f) => f.path.endsWith(".spec.ts"));
      // A later run without AI: no new body, no renderer; the published body is kept, the file is identical.
      const again = await generate(context([CASES[6]!], { files: published }));
      expect(again.valid).toBe(true);
      expect(
        again.files.find((f) => f.path === published[0]!.path)?.sha256,
      ).toBe(published[0]!.sha256);
    },
  );

  it(
    "rejects an invalid edit as a whole and accepts a valid one",
    { timeout: 180_000 },
    async () => {
      const built = await generate(context(CASES.slice(0, 1)));
      const files = built.files.map((f) => ({
        path: f.path,
        kind: f.kind,
        content: f.content,
      }));
      const ok = await validateEdit(
        context([], { mode: "VALIDATE", files, knownCaseIds: [ids(1)] }),
      );
      expect(ok.valid).toBe(true);
      const broken = files.map((f) =>
        f.path === "ui/inventory/rendering.spec.ts"
          ? {
              ...f,
              content: f.content.replace(
                "await page.goto(d.route);",
                "await page.goto(d.route);\n    require('node:fs');",
              ),
            }
          : f,
      );
      const rejected = await validateEdit(
        context([], {
          mode: "VALIDATE",
          files: broken,
          knownCaseIds: [ids(1)],
        }),
      );
      expect(rejected.valid).toBe(false);
      expect(rejected.files).toEqual([]);
      expect(rejected.diagnostics.map((d) => d.rule)).toContain(
        "global-require",
      );
    },
  );
});
