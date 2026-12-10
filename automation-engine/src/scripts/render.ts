import ts from "typescript";
import { classify, relativeImport, type CategoryDir } from "./paths.js";
import {
  GENERATED_HEADER,
  frameworkFiles,
  type TemplateFile,
} from "./templates.js";

// --- inputs (contract: test-script.schema.json BuildCase, read-only) ------------------------------------------

export interface CasePage {
  id: string;
  routeKey: string;
  title: string;
  headings: string[];
  access: Array<{ role: string; access: string; httpStatus?: number }>;
}
export interface CaseElement {
  id: string;
  pageId: string;
  kind: string;
  role?: string;
  name: string;
  locator: string;
  attributes?: Record<string, string | number | boolean | null>;
  revealedBy?: string;
}
export interface CaseEndpoint {
  id: string;
  method: string;
  route: string;
  statuses: number[];
  contentType?: string;
  responseShape?: unknown;
}
export interface CaseInput {
  id: string;
  key: string;
  title: string;
  category: string;
  subcategory?: string;
  intent?: string;
  directory: string;
  requiredRole?: string;
  steps: Array<{ action: string; expected?: string; basis?: string }>;
  expectedResults: Array<{ text: string; basis?: string }>;
  evidence: {
    pages: CasePage[];
    elements: CaseElement[];
    endpoints: CaseEndpoint[];
  };
  body?: string;
}

// --- outputs ----------------------------------------------------------------------------------------------------

export interface RenderedFile {
  path: string;
  kind: "SPEC" | "FIXTURE" | "HELPER" | "TEST_DATA" | "CONFIG" | "DOC";
  content: string;
  caseIds: string[];
}
export interface RenderedTest {
  caseId: string;
  key: string;
  path: string;
  title: string;
  /** 1-based lines of the test(...) call in its file. */
  startLine: number;
  endLine: number;
  authored: boolean;
  /** The test's source (kept for quarantine when it is rejected). */
  source: string;
}
export type UnrenderedCode =
  "NO_RENDERER" | "EVIDENCE_MISSING" | "MANUAL_FILE" | "ALREADY_AUTOMATED";
export interface Unrendered {
  caseId: string;
  code: UnrenderedCode;
  reason: string;
}
export interface BodyRejection {
  caseId: string;
  path: string;
  message: string;
  content: string;
}
export interface RenderOutput {
  files: RenderedFile[];
  tests: RenderedTest[];
  unrendered: Unrendered[];
  bodyRejections: BodyRejection[];
}

export interface RenderOptions {
  /** Cases removed by earlier validation rounds. */
  exclude: ReadonlySet<string>;
  /** Paths of kept files (manual edits, files outside the scope): never generated over. */
  preservedPaths: ReadonlySet<string>;
  /** Cases a kept file already automates. */
  preservedCaseIds: ReadonlySet<string>;
  /** Published authored bodies by case id (carried forward when a case has no new body or rendering). */
  carried?: ReadonlyMap<string, string>;
}

// --- file layout ------------------------------------------------------------------------------------------------

const FILES: Record<string, { dir: CategoryDir; file: string; label: string }> =
  {
    UI: { dir: "ui", file: "rendering", label: "rendering" },
    FUNCTIONAL: { dir: "ui", file: "functionality", label: "functionality" },
    NEGATIVE: { dir: "ui", file: "functionality", label: "functionality" },
    BOUNDARY: { dir: "ui", file: "functionality", label: "functionality" },
    SMOKE: { dir: "ui", file: "functionality", label: "functionality" },
    REGRESSION: { dir: "ui", file: "functionality", label: "functionality" },
    END_TO_END: { dir: "ui", file: "functionality", label: "functionality" },
    API: { dir: "api", file: "endpoints", label: "API" },
    INTEGRATION: {
      dir: "integration",
      file: "integration",
      label: "integration",
    },
    SECURITY: { dir: "security", file: "security", label: "security" },
    ACCESSIBILITY: {
      dir: "accessibility",
      file: "accessibility",
      label: "accessibility",
    },
    PERFORMANCE: {
      dir: "performance",
      file: "performance",
      label: "performance",
    },
    VISUAL: { dir: "visual", file: "visual", label: "visual" },
  };

export function specPath(c: Pick<CaseInput, "category" | "directory">): string {
  const f = FILES[c.category] ?? FILES["FUNCTIONAL"]!;
  return `${f.dir}/${c.directory}/${f.file}.spec.ts`;
}

function dataPath(spec: string): string {
  return `test-data/${spec.replace(/\.spec\.ts$/, ".json")}`;
}

function keyNumber(key: string): number {
  const n = Number(/(\d+)$/.exec(key)?.[1] ?? NaN);
  return Number.isFinite(n) ? n : Number.MAX_SAFE_INTEGER;
}

// --- locators ---------------------------------------------------------------------------------------------------

export interface Target {
  by: "role" | "label" | "testId" | "css";
  role?: string;
  name?: string;
  id?: string;
  selector?: string;
}

const QUOTED = "'((?:[^'\\\\]|\\\\.)*)'";
const BY_TEST_ID = new RegExp(`^getByTestId\\(${QUOTED}\\)$`);
const BY_ROLE = new RegExp(
  `^getByRole\\(${QUOTED}, \\{ name: ${QUOTED} \\}\\)$`,
);
const BY_ID = /^locator\('#([A-Za-z][\w-]{0,80})'\)$/;
const FIELD_KINDS = new Set(["INPUT", "TEXTAREA", "SELECT"]);

function unquote(s: string): string {
  return s.replace(/\\(.)/g, "$1");
}

/** A semantic target from a recorded locator; positional CSS paths are never used. */
export function targetOf(e: CaseElement): Target | null {
  const loc = e.locator.trim();
  let m = BY_TEST_ID.exec(loc);
  if (m) return { by: "testId", id: unquote(m[1]!) };
  m = BY_ROLE.exec(loc);
  if (m) return { by: "role", role: unquote(m[1]!), name: unquote(m[2]!) };
  if (FIELD_KINDS.has(e.kind) && e.name.trim())
    return { by: "label", name: e.name.trim() };
  m = BY_ID.exec(loc);
  if (m) return { by: "css", selector: `#${m[1]!}` };
  return null;
}

// --- deterministic renderers ------------------------------------------------------------------------------------

interface Rendering {
  data: Record<string, unknown>;
  lines: string[];
  fixtures: Set<"page" | "request">;
  helpers: Set<"locate" | "jsonFields" | "contentType">;
  inferred: string[];
}
type Outcome = Rendering | { code: UnrenderedCode; reason: string };

const ROUTE_PARAM = /\{[^}]*\}|(^|\/):[A-Za-z]|\*/;

function concreteRoute(route: string): boolean {
  return !ROUTE_PARAM.test(route) && !/^[a-z]+:\/\//i.test(route);
}

function attr(e: CaseElement, name: string): string | undefined {
  const v = e.attributes?.[name];
  if (v === undefined || v === null || v === false) return undefined;
  return v === true ? "" : String(v);
}

function pageOf(c: CaseInput, pageId?: string): CasePage | undefined {
  return pageId
    ? c.evidence.pages.find((p) => p.id === pageId)
    : c.evidence.pages[0];
}

function inferredOf(c: CaseInput): string[] {
  return c.expectedResults
    .filter((e) => e.basis !== "OBSERVED" && e.basis !== "DOCUMENTED")
    .map((e) => e.text.slice(0, 300))
    .slice(0, 3);
}

function rendering(): Rendering {
  return {
    data: {},
    lines: [],
    fixtures: new Set(["page"]),
    helpers: new Set(),
    inferred: [],
  };
}

function needsRoute(p: CasePage): Outcome | null {
  return concreteRoute(p.routeKey)
    ? null
    : {
        code: "NO_RENDERER",
        reason: `the route ${p.routeKey.slice(0, 120)} needs a concrete value (test data)`,
      };
}

function renderPage(c: CaseInput): Outcome {
  const p = pageOf(c);
  if (!p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the page it observed is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  const headings = p.headings.filter((h) => h.trim()).slice(0, 3);
  if (!p.title.trim() && !headings.length)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the page has neither a title nor headings",
    };
  const r = rendering();
  r.data = {
    route: p.routeKey,
    ...(p.title.trim() ? { title: p.title } : {}),
    headings,
  };
  r.lines.push("await page.goto(d.route);");
  if (p.title.trim()) r.lines.push("await expect(page).toHaveTitle(d.title);");
  if (headings.length)
    r.lines.push(
      "for (const heading of d.headings) {",
      '  await expect(page.getByRole("heading", { name: heading })).toBeVisible();',
      "}",
    );
  return r;
}

/**
 * Opens what hides a field (dialog, collapsed section, tab) before it is asserted: discovery recorded the control
 * that revealed it. A field hidden on load with no known semantic control is not rendered (never asserted blind).
 */
function revealFirst(
  e: CaseElement,
  r: Rendering,
): { code: UnrenderedCode; reason: string } | null {
  if (e.revealedBy) {
    const control = targetOf({
      id: "",
      pageId: e.pageId,
      kind: "BUTTON",
      name: "",
      locator: e.revealedBy,
    });
    if (!control)
      return {
        code: "NO_RENDERER",
        reason: `only a positional locator is known for the control that shows ${e.name.slice(0, 80)}`,
      };
    r.data["reveal"] = control;
    r.lines.push("await locate(page, d.reveal).click();");
    return null;
  }
  if (attr(e, "hidden") !== undefined)
    return {
      code: "NO_RENDERER",
      reason: `${e.name.slice(0, 80)} is hidden on load and no control is known to show it`,
    };
  return null;
}

function fieldOf(
  c: CaseInput,
  test: (e: CaseElement) => boolean,
): CaseElement | undefined {
  return c.evidence.elements.find((e) => FIELD_KINDS.has(e.kind) && test(e));
}

function renderRequired(c: CaseInput): Outcome {
  const e = fieldOf(
    c,
    (x) =>
      attr(x, "required") !== undefined || attr(x, "aria-required") === "true",
  );
  if (!e)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the required field is no longer in the knowledge graph",
    };
  const p = pageOf(c, e.pageId);
  if (!p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the field's page is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  const target = targetOf(e);
  if (!target)
    return {
      code: "NO_RENDERER",
      reason: `only a positional locator is known for ${e.name.slice(0, 80)}`,
    };
  const r = rendering();
  const aria = attr(e, "required") === undefined;
  r.data = { route: p.routeKey, field: target };
  r.helpers.add("locate");
  r.lines.push("await page.goto(d.route);");
  const hiddenReq = revealFirst(e, r);
  if (hiddenReq) return hiddenReq;
  r.lines.push(
    "const field = locate(page, d.field);",
    "await expect(field).toBeVisible();",
    aria
      ? 'await expect(field).toHaveAttribute("aria-required", "true");'
      : 'await expect(field).toHaveAttribute("required");',
  );
  r.inferred = inferredOf(c);
  return r;
}

const LIMITS = ["maxlength", "minlength", "min", "max", "pattern"];

function renderBoundaries(c: CaseInput): Outcome {
  const e = fieldOf(c, (x) => LIMITS.some((l) => attr(x, l) !== undefined));
  if (!e)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the field and its limits are no longer in the knowledge graph",
    };
  const p = pageOf(c, e.pageId);
  if (!p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the field's page is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  const target = targetOf(e);
  if (!target)
    return {
      code: "NO_RENDERER",
      reason: `only a positional locator is known for ${e.name.slice(0, 80)}`,
    };
  const limits: Record<string, string> = {};
  for (const l of LIMITS) {
    const v = attr(e, l);
    if (v !== undefined) limits[l] = v;
  }
  const r = rendering();
  r.data = { route: p.routeKey, field: target, limits };
  r.helpers.add("locate");
  r.lines.push("await page.goto(d.route);");
  const hiddenLim = revealFirst(e, r);
  if (hiddenLim) return hiddenLim;
  r.lines.push(
    "const field = locate(page, d.field);",
    "await expect(field).toBeVisible();",
    "for (const [name, value] of Object.entries(d.limits)) {",
    "  await expect(field).toHaveAttribute(name, value);",
    "}",
  );
  r.inferred = inferredOf(c);
  return r;
}

function renderReveal(c: CaseInput): Outcome {
  const shown = c.evidence.elements.find((e) => e.revealedBy);
  if (!shown)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the revealed element is no longer in the knowledge graph",
    };
  const control = c.evidence.elements.find(
    (e) => e.pageId === shown.pageId && e.locator === shown.revealedBy,
  );
  const p = pageOf(c, shown.pageId);
  if (!control || !p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the control that reveals it is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  const t = targetOf(shown);
  const ctl = targetOf(control);
  if (!t || !ctl)
    return {
      code: "NO_RENDERER",
      reason:
        "only positional locators are known for the control or the revealed element",
    };
  const r = rendering();
  r.data = { route: p.routeKey, control: ctl, target: t };
  r.helpers.add("locate");
  r.lines.push(
    "await page.goto(d.route);",
    "await locate(page, d.control).click();",
    "await expect(locate(page, d.target)).toBeVisible();",
  );
  return r;
}

function renderDenied(c: CaseInput, role: string): Outcome {
  const p = pageOf(c);
  if (!p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the page is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  const access = p.access.find(
    (a) => a.role === role && (a.access === "DENIED" || a.httpStatus === 403),
  );
  if (!access)
    return {
      code: "EVIDENCE_MISSING",
      reason: `the denied access of ${role.slice(0, 60)} is no longer recorded`,
    };
  const r = rendering();
  if (access.httpStatus) {
    r.data = { route: p.routeKey, status: access.httpStatus };
    r.lines.push(
      "const response = await page.goto(d.route);",
      "expect(response?.status()).toBe(d.status);",
    );
  } else if (p.title.trim()) {
    r.data = { route: p.routeKey, title: p.title };
    r.lines.push(
      "await page.goto(d.route);",
      "await expect(page).not.toHaveTitle(d.title);",
    );
  } else if (p.headings[0]?.trim()) {
    r.data = { route: p.routeKey, heading: p.headings[0] };
    r.lines.push(
      "await page.goto(d.route);",
      'await expect(page.getByRole("heading", { name: d.heading })).toHaveCount(0);',
    );
  } else
    return {
      code: "EVIDENCE_MISSING",
      reason: "nothing on the page identifies its content",
    };
  return r;
}

function renderSession(c: CaseInput): Outcome {
  const p = pageOf(c);
  if (!p)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the page is no longer in the knowledge graph",
    };
  const bad = needsRoute(p);
  if (bad) return bad;
  if (!p.access.some((a) => a.access === "LOGIN_REDIRECT"))
    return {
      code: "EVIDENCE_MISSING",
      reason: "the sign-in redirect is no longer recorded",
    };
  const path = p.routeKey.split("#")[0] || "/";
  const r = rendering();
  r.data = { route: p.routeKey, path };
  r.lines.push(
    "await page.goto(d.route);",
    "await expect.poll(() => new URL(page.url()).pathname).not.toBe(d.path);",
  );
  return r;
}

function shapeFields(shape: unknown): string[] {
  return shape && typeof shape === "object" && !Array.isArray(shape)
    ? Object.keys(shape).sort().slice(0, 12)
    : [];
}

function renderGet(c: CaseInput): Outcome {
  const ep = c.evidence.endpoints[0];
  if (!ep)
    return {
      code: "EVIDENCE_MISSING",
      reason: "the endpoint is no longer in the knowledge graph",
    };
  if (ep.method !== "GET")
    return {
      code: "NO_RENDERER",
      reason: `${ep.method} requests need approved test data`,
    };
  if (!concreteRoute(ep.route))
    return {
      code: "NO_RENDERER",
      reason: `the route ${ep.route.slice(0, 120)} needs a concrete value (test data)`,
    };
  const ok = ep.statuses.filter((s) => s >= 200 && s < 300);
  if (!ok.length)
    return {
      code: "EVIDENCE_MISSING",
      reason: "no successful status was observed",
    };
  const r = rendering();
  r.fixtures = new Set(["request"]);
  const type = ep.contentType?.split(";")[0]?.trim();
  const fields = shapeFields(ep.responseShape);
  r.data = {
    route: ep.route,
    statuses: ok,
    ...(type ? { contentType: type } : {}),
    ...(fields.length ? { fields } : {}),
  };
  r.lines.push(
    "const response = await request.get(d.route);",
    "expect(d.statuses).toContain(response.status());",
  );
  if (type) {
    r.helpers.add("contentType");
    r.lines.push("expect(contentType(response)).toBe(d.contentType);");
  }
  if (fields.length) {
    r.helpers.add("jsonFields");
    r.lines.push(
      "expect(await jsonFields(response)).toEqual(expect.arrayContaining(d.fields));",
    );
  }
  return r;
}

/** The deterministic rendering of a case, chosen by its intent (rules of the evidence-based generator). */
export function renderCase(c: CaseInput): Outcome {
  const intent = (c.intent ?? "").trim();
  const verb = intent.split(/\s+/)[0] ?? "";
  switch (verb) {
    case "render":
      return renderPage(c);
    case "required":
      return renderRequired(c);
    case "boundaries":
      return renderBoundaries(c);
    case "reveal":
      return renderReveal(c);
    case "deny": {
      const role = intent.split(/\s+/)[1] ?? "";
      return renderDenied(c, role);
    }
    case "session":
      return renderSession(c);
    case "get":
      return renderGet(c);
    default:
      return {
        code: "NO_RENDERER",
        reason: "no deterministic rendering for this scenario",
      };
  }
}

// --- authored bodies --------------------------------------------------------------------------------------------

const BODY_FIXTURES = ["page", "request", "context"] as const;

/**
 * Checks that an authored body is only statements of one function body (it cannot close the function and add
 * top-level code) and returns the fixtures it uses.
 */
export function checkBody(
  body: string,
): { fixtures: string[] } | { error: string } {
  if (!body.trim()) return { error: "the body is empty" };
  const text = `async function __qaiBody(page, request, context) {\n${body}\n}\n`;
  const out = ts.transpileModule(text, {
    reportDiagnostics: true,
    compilerOptions: { target: ts.ScriptTarget.ES2022 },
  });
  const syntax = (out.diagnostics ?? []).filter(
    (d) => d.category === ts.DiagnosticCategory.Error,
  );
  if (syntax.length)
    return {
      error: `syntax error: ${ts.flattenDiagnosticMessageText(syntax[0]!.messageText, " ").slice(0, 300)}`,
    };
  const sf = ts.createSourceFile("body.ts", text, ts.ScriptTarget.ES2022, true);
  const fn = sf.statements[0];
  if (
    sf.statements.length !== 1 ||
    !fn ||
    !ts.isFunctionDeclaration(fn) ||
    !fn.body ||
    fn.body.end !== text.length - 1
  )
    return { error: "the body must be the statements of one test function" };
  const used = new Set<string>();
  const visit = (n: ts.Node): void => {
    if (
      ts.isIdentifier(n) &&
      (BODY_FIXTURES as readonly string[]).includes(n.text) &&
      !(ts.isPropertyAccessExpression(n.parent) && n.parent.name === n) &&
      !(ts.isPropertyAssignment(n.parent) && n.parent.name === n) &&
      !ts.isParameter(n.parent)
    )
      used.add(n.text);
    ts.forEachChild(n, visit);
  };
  visit(fn.body);
  if (!used.size)
    return { error: "the body uses neither page, request nor context" };
  return { fixtures: BODY_FIXTURES.filter((f) => used.has(f)) };
}

// --- assembly ---------------------------------------------------------------------------------------------------

interface Planned {
  c: CaseInput;
  path: string;
  role?: string;
  rendering?: Rendering;
  body?: string;
  bodyFixtures?: string[];
}

function lit(v: string): string {
  return JSON.stringify(v);
}

function indent(lines: string[], by: string): string[] {
  return lines.map((l) => (l ? by + l : l));
}

function testTitle(c: CaseInput): string {
  return `${c.key} ${c.title.replace(/\s+/g, " ").trim()}`.slice(0, 200);
}

/** Renders every case into spec, test-data and framework files (deterministic for equal input). */
export function render(cases: CaseInput[], opts: RenderOptions): RenderOutput {
  const unrendered: Unrendered[] = [];
  const bodyRejections: BodyRejection[] = [];
  const planned: Planned[] = [];
  const sorted = [...cases].sort(
    (a, b) => keyNumber(a.key) - keyNumber(b.key) || a.id.localeCompare(b.id),
  );
  for (const c of sorted) {
    if (opts.exclude.has(c.id)) continue;
    const path = specPath(c);
    if (opts.preservedCaseIds.has(c.id)) {
      unrendered.push({
        caseId: c.id,
        code: "ALREADY_AUTOMATED",
        reason: "a kept file already automates it",
      });
      continue;
    }
    if (opts.preservedPaths.has(path)) {
      unrendered.push({
        caseId: c.id,
        code: "MANUAL_FILE",
        reason: `${path} is a kept manual edit; regenerate with overwriteManual to include it`,
      });
      continue;
    }
    if ("error" in classify(path)) {
      unrendered.push({
        caseId: c.id,
        code: "NO_RENDERER",
        reason: `no valid repository path for ${c.directory.slice(0, 80)}`,
      });
      continue;
    }
    const role =
      c.requiredRole && c.requiredRole !== "anonymous"
        ? c.requiredRole
        : undefined;
    // A new authored body wins; then the deterministic rendering; then the published body carried forward.
    const outcome = c.body === undefined ? renderCase(c) : undefined;
    if (outcome && !("code" in outcome)) {
      planned.push({ c, path, role, rendering: outcome });
      continue;
    }
    const carried =
      outcome?.code === "NO_RENDERER" ? opts.carried?.get(c.id.toLowerCase()) : undefined;
    const body = c.body ?? carried;
    if (body === undefined) {
      unrendered.push({ caseId: c.id, code: outcome!.code, reason: outcome!.reason });
      continue;
    }
    const checked = checkBody(body);
    if ("error" in checked) {
      bodyRejections.push({ caseId: c.id, path, message: checked.error, content: body });
      continue;
    }
    planned.push({ c, path, role, body, bodyFixtures: checked.fixtures });
  }

  const byPath = new Map<string, Planned[]>();
  for (const p of planned) {
    const list = byPath.get(p.path) ?? [];
    list.push(p);
    byPath.set(p.path, list);
  }
  const files: RenderedFile[] = [];
  const tests: RenderedTest[] = [];
  let locators = false;
  let api = false;
  let visual = false;
  for (const path of [...byPath.keys()].sort()) {
    const items = byPath.get(path)!;
    const spec = assemble(path, items);
    files.push(spec.file);
    tests.push(...spec.tests);
    if (spec.data) files.push(spec.data);
    locators ||= spec.helpers.has("locate");
    api ||= spec.helpers.has("jsonFields") || spec.helpers.has("contentType");
    visual ||= path.startsWith("visual/");
  }
  const framework: TemplateFile[] = frameworkFiles({
    locators,
    api,
    visual,
  }).filter((f) => !opts.preservedPaths.has(f.path));
  for (const f of framework)
    files.push({
      path: f.path,
      kind: f.kind as RenderedFile["kind"],
      content: f.content,
      caseIds: [],
    });
  files.sort((a, b) => a.path.localeCompare(b.path));
  return { files, tests, unrendered, bodyRejections };
}

function assemble(
  path: string,
  items: Planned[],
): {
  file: RenderedFile;
  data?: RenderedFile;
  tests: RenderedTest[];
  helpers: Set<string>;
} {
  const helpers = new Set<string>();
  const data: Record<string, unknown> = {};
  let usesRole = false;
  for (const p of items) {
    if (p.rendering) {
      data[p.c.key] = p.rendering.data;
      for (const h of p.rendering.helpers) helpers.add(h);
    }
    if (p.role) usesRole = true;
  }
  const hasData = Object.keys(data).length > 0;
  const fixturesImport = relativeImport(path, "fixtures/index");
  const isApi = path.startsWith("api/");
  const names = [
    "test",
    "expect",
    ...(usesRole ? ["authState"] : []),
    ...(isApi ? ["environment"] : []),
  ];
  const lines: string[] = [
    GENERATED_HEADER.trimEnd(),
    `import { ${names.join(", ")} } from ${lit(fixturesImport)};`,
  ];
  if (helpers.has("locate"))
    lines.push(
      `import { locate } from ${lit(relativeImport(path, "helpers/locators"))};`,
    );
  const apiHelpers = ["contentType", "jsonFields"].filter((h) =>
    helpers.has(h),
  );
  if (apiHelpers.length)
    lines.push(
      `import { ${apiHelpers.join(", ")} } from ${lit(relativeImport(path, "helpers/api"))};`,
    );
  const dataFile = dataPath(path);
  if (hasData)
    lines.push(`import data from ${lit(relativeImport(path, dataFile))};`);
  lines.push("");
  const label = FILES[items[0]!.c.category]?.label ?? "functionality";
  const directory = path.split("/").slice(1, -1).join("/");
  lines.push(`test.describe(${lit(`${directory} · ${label}`)}, () => {`);
  if (isApi) lines.push("  test.use({ baseURL: environment.apiBaseUrl });", "");

  const groups = new Map<string, Planned[]>();
  for (const p of items) {
    const g = p.role ?? "";
    groups.set(g, [...(groups.get(g) ?? []), p]);
  }
  const tests: RenderedTest[] = [];
  const order = [...groups.keys()].sort();
  for (const [gi, role] of order.entries()) {
    let pad = "  ";
    if (role) {
      lines.push(
        `  test.describe(${lit(`as ${role}`)}, () => {`,
        `    test.use({ storageState: authState(${lit(role)}) });`,
        "",
      );
      pad = "    ";
    }
    for (const [i, p] of groups.get(role)!.entries()) {
      const startLine = lines.length + 1;
      const block = testBlock(p);
      lines.push(...indent(block, pad));
      tests.push({
        caseId: p.c.id,
        key: p.c.key,
        path,
        title: testTitle(p.c),
        startLine,
        endLine: lines.length,
        authored: !p.rendering,
        source: block.join("\n"),
      });
      if (i < groups.get(role)!.length - 1) lines.push("");
    }
    if (role) lines.push("  });");
    if (gi < order.length - 1) lines.push("");
  }
  lines.push("});", "");
  const file: RenderedFile = {
    path,
    kind: "SPEC",
    content: lines.join("\n"),
    caseIds: items.map((p) => p.c.id),
  };
  const dataFileOut: RenderedFile | undefined = hasData
    ? {
        path: dataFile,
        kind: "TEST_DATA",
        content: `${JSON.stringify(data, null, 2)}\n`,
        caseIds: [],
      }
    : undefined;
  return {
    file,
    ...(dataFileOut ? { data: dataFileOut } : {}),
    tests,
    helpers,
  };
}

function testBlock(p: Planned): string[] {
  const annotations = [`{ type: "testCaseId", description: ${lit(p.c.id)} }`];
  for (const text of p.rendering?.inferred ?? [])
    annotations.push(
      `{ type: "not-asserted", description: ${lit(`Inferred, not asserted: ${text}`)} }`,
    );
  const details = [
    `{`,
    `  tag: [${lit(`@${p.c.key}`)}],`,
    `  annotation: [`,
    ...annotations.map((a) => `    ${a},`),
    `  ],`,
    `}`,
  ];
  const fixtures = p.rendering ? [...p.rendering.fixtures] : p.bodyFixtures!;
  const body = p.rendering
    ? [`const d = data[${lit(p.c.key)}];`, ...p.rendering.lines]
    : p.body!.replace(/\r\n?/g, "\n").replace(/\s+$/, "").split("\n");
  return [
    "test(",
    `  ${lit(testTitle(p.c))},`,
    ...indent(details, "  ").map((l, i, all) =>
      i === all.length - 1 ? `${l},` : l,
    ),
    `  async ({ ${fixtures.join(", ")} }) => {`,
    ...indent(body, "    "),
    "  },",
    ");",
  ];
}
