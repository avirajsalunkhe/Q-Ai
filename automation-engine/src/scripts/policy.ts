import ts from "typescript";
import { classify, resolveImport } from "./paths.js";
import { ENVIRONMENT_FILE } from "./templates.js";

/** One finding of the validation pipeline (contract: test-script.schema.json#/$defs/Diagnostic). */
export interface Finding {
  check:
    | "paths"
    | "secrets"
    | "policy"
    | "imports"
    | "typescript"
    | "eslint"
    | "identity"
    | "traceability"
    | "environment"
    | "discovery";
  severity: "ERROR" | "WARNING";
  path?: string;
  line?: number;
  column?: number;
  rule?: string;
  caseId?: string;
  message: string;
}

export interface SourceFile {
  path: string;
  content: string;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// --- secrets ----------------------------------------------------------------------------------------------------

const SECRET_PATTERNS: Array<{ rule: string; re: RegExp }> = [
  {
    rule: "private-key",
    re: /-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----/,
  },
  { rule: "aws-access-key", re: /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/ },
  { rule: "github-token", re: /\bgh[pousr]_[A-Za-z0-9]{36,}\b/ },
  { rule: "slack-token", re: /\bxox[abposr]-[A-Za-z0-9-]{10,}\b/ },
  {
    rule: "api-key",
    re: /\b(?:sk|rk|pk)[-_](?:live|test|proj|ant)[-_][A-Za-z0-9_-]{16,}\b/,
  },
  {
    rule: "jwt",
    re: /\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b/,
  },
  { rule: "bearer-token", re: /\bBearer\s+[A-Za-z0-9._~+/-]{20,}=*/ },
  {
    rule: "basic-auth-url",
    re: /\b[a-z][a-z0-9+.-]*:\/\/[^/\s:@'"]+:[^/\s@'"]+@/i,
  },
  {
    rule: "credential-assignment",
    re: /\b(?:password|passwd|pwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret)\b["']?\s*[:=]\s*["'`][^"'`\s]{4,}["'`]/i,
  },
];

/** Credentials and keys must never be in the repository (auth profiles and the environment provide them). */
export function scanSecrets(file: SourceFile): Finding[] {
  const out: Finding[] = [];
  const lines = file.content.split("\n");
  lines.forEach((text, i) => {
    for (const { rule, re } of SECRET_PATTERNS) {
      if (re.test(text))
        out.push({
          check: "secrets",
          severity: "ERROR",
          path: file.path,
          line: i + 1,
          rule,
          message: `Possible hard-coded secret (${rule}); use the environment or a role auth profile`,
        });
    }
  });
  return out;
}

// --- AST policy -------------------------------------------------------------------------------------------------

const FORBIDDEN_GLOBALS = new Map<string, string>([
  ["eval", "dynamic code execution"],
  ["Function", "dynamic code execution"],
  ["require", "CommonJS require (use a static import of an allowed module)"],
  ["module", "module internals"],
  ["exports", "module internals"],
  ["__dirname", "file system location"],
  ["__filename", "file system location"],
  ["globalThis", "global object access"],
  ["global", "global object access"],
  ["window", "global object access outside the browser"],
  [
    "process",
    "process access (environment values come from fixtures/environment)",
  ],
  ["Deno", "runtime access"],
  ["Bun", "runtime access"],
  ["fetch", "network access outside Playwright (use the request fixture)"],
  ["XMLHttpRequest", "network access outside Playwright"],
  ["WebSocket", "network access outside Playwright"],
  ["setTimeout", "fixed waits (use web-first assertions)"],
  ["setInterval", "timers"],
  ["setImmediate", "timers"],
  ["queueMicrotask", "timers"],
]);

const ABSOLUTE_URL = /\b(?:https?|wss?|ftp):\/\/[^\s'"`]+/i;
const POSITIONAL =
  /:nth-(?:child|of-type|last-child|last-of-type)\(|>>\s*nth=|:nth\(/;
const XPATH = /^\s*(?:xpath=|\/\/|\(\/\/|\.\.\/)/;
const ALLOWED_MODULES = new Set(["@playwright/test"]);

function at(
  sf: ts.SourceFile,
  node: ts.Node,
): { line: number; column: number } {
  const p = sf.getLineAndCharacterOfPosition(node.getStart(sf));
  return { line: p.line + 1, column: p.character + 1 };
}

function stringValue(node: ts.Node | undefined): string | undefined {
  if (!node) return undefined;
  if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node))
    return node.text;
  return undefined;
}

function calleeName(call: ts.CallExpression): string | undefined {
  const e = call.expression;
  if (ts.isIdentifier(e)) return e.text;
  if (ts.isPropertyAccessExpression(e)) return e.name.text;
  return undefined;
}

/** The root identifier of a property chain (test.describe.only -> test). */
function rootOf(node: ts.Expression): ts.Identifier | undefined {
  let cur: ts.Expression = node;
  for (;;) {
    if (ts.isIdentifier(cur)) return cur;
    if (ts.isPropertyAccessExpression(cur) || ts.isElementAccessExpression(cur))
      cur = cur.expression;
    else if (ts.isCallExpression(cur)) cur = cur.expression;
    else if (ts.isParenthesizedExpression(cur) || ts.isNonNullExpression(cur))
      cur = cur.expression;
    else return undefined;
  }
}

function isDeclarationName(id: ts.Identifier): boolean {
  const p = id.parent;
  return (
    (ts.isPropertyAccessExpression(p) && p.name === id) ||
    (ts.isPropertyAssignment(p) && p.name === id) ||
    (ts.isPropertySignature(p) && p.name === id) ||
    (ts.isMethodDeclaration(p) && p.name === id) ||
    (ts.isPropertyDeclaration(p) && p.name === id) ||
    (ts.isBindingElement(p) && p.propertyName === id) ||
    (ts.isImportSpecifier(p) && p.propertyName === id) ||
    (ts.isExportSpecifier(p) && p.propertyName === id) ||
    ts.isQualifiedName(p) ||
    (ts.isVariableDeclaration(p) && p.name === id) ||
    (ts.isParameter(p) && p.name === id) ||
    (ts.isFunctionDeclaration(p) && p.name === id) ||
    ts.isTypeReferenceNode(p)
  );
}

/** Locally declared names (a declared `process` in the environment module is the allowed ambient one). */
function declaredNames(sf: ts.SourceFile): Set<string> {
  const names = new Set<string>();
  const visit = (n: ts.Node): void => {
    if (
      (ts.isVariableDeclaration(n) ||
        ts.isParameter(n) ||
        ts.isFunctionDeclaration(n)) &&
      n.name &&
      ts.isIdentifier(n.name)
    )
      names.add(n.name.text);
    if (ts.isBindingElement(n) && ts.isIdentifier(n.name))
      names.add(n.name.text);
    if (
      ts.isImportSpecifier(n) ||
      ts.isImportClause(n) ||
      ts.isNamespaceImport(n)
    ) {
      const name = (n as ts.ImportSpecifier).name;
      if (name && ts.isIdentifier(name)) names.add(name.text);
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return names;
}

function containsThrow(node: ts.Node): boolean {
  let found = false;
  const visit = (n: ts.Node): void => {
    if (found) return;
    if (ts.isThrowStatement(n)) found = true;
    else if (!ts.isFunctionLike(n)) ts.forEachChild(n, visit);
  };
  visit(node);
  return found;
}

function containsExpect(node: ts.Node): boolean {
  let found = false;
  const visit = (n: ts.Node): void => {
    if (found) return;
    if (ts.isCallExpression(n)) {
      const root = rootOf(n.expression);
      if (root?.text === "expect") found = true;
    }
    ts.forEachChild(n, visit);
  };
  visit(node);
  return found;
}

/** A literal (or array/object of literals) as expect()'s subject: the assertion cannot fail meaningfully. */
function isConstant(node: ts.Expression): boolean {
  if (
    ts.isStringLiteral(node) ||
    ts.isNumericLiteral(node) ||
    ts.isNoSubstitutionTemplateLiteral(node) ||
    node.kind === ts.SyntaxKind.TrueKeyword ||
    node.kind === ts.SyntaxKind.FalseKeyword ||
    node.kind === ts.SyntaxKind.NullKeyword ||
    (ts.isIdentifier(node) && node.text === "undefined")
  )
    return true;
  if (ts.isArrayLiteralExpression(node))
    return node.elements.every((e) => ts.isExpression(e) && isConstant(e));
  if (ts.isObjectLiteralExpression(node))
    return node.properties.every(
      (p) => ts.isPropertyAssignment(p) && isConstant(p.initializer),
    );
  return false;
}

/**
 * Structural rules for generated (untrusted) and edited TypeScript: allowed imports only, no process, file
 * system, network or dynamic code, no fixed waits, XPath or positional selectors, no focused tests or retries,
 * no swallowed errors, and every test asserts something meaningful.
 */
export function checkPolicy(
  file: SourceFile,
  repoPaths: ReadonlySet<string>,
): Finding[] {
  const out: Finding[] = [];
  const sf = ts.createSourceFile(
    file.path,
    file.content,
    ts.ScriptTarget.ES2022,
    true,
    ts.ScriptKind.TS,
  );
  const isSpec = file.path.endsWith(".spec.ts");
  const isEnv = file.path === ENVIRONMENT_FILE;
  const local = declaredNames(sf);
  const add = (
    node: ts.Node,
    rule: string,
    message: string,
    severity: Finding["severity"] = "ERROR",
    check: Finding["check"] = "policy",
  ) => {
    out.push({
      check,
      severity,
      path: file.path,
      ...at(sf, node),
      rule,
      message,
    });
  };

  const visit = (n: ts.Node): void => {
    // imports and exports
    if (
      (ts.isImportDeclaration(n) || ts.isExportDeclaration(n)) &&
      n.moduleSpecifier
    ) {
      const spec = stringValue(n.moduleSpecifier) ?? "";
      if (spec.startsWith("./") || spec.startsWith("../")) {
        const target = resolveImport(file.path, spec);
        const exists =
          target !== null &&
          (repoPaths.has(target) ||
            repoPaths.has(`${target}.ts`) ||
            repoPaths.has(`${target}/index.ts`));
        if (!exists)
          add(
            n,
            "import-target",
            `Import ${spec} does not resolve to a file of the repository`,
            "ERROR",
            "imports",
          );
        else if (
          target &&
          (target.endsWith(".spec.ts") || repoPaths.has(`${target}.spec.ts`))
        )
          add(
            n,
            "import-spec",
            "Specs must not import other specs",
            "ERROR",
            "imports",
          );
      } else if (!ALLOWED_MODULES.has(spec)) {
        add(
          n,
          "import-module",
          `Import of ${spec || "an unknown module"} is not allowed (only @playwright/test and repository files)`,
          "ERROR",
          "imports",
        );
      }
    }
    if (ts.isImportEqualsDeclaration(n))
      add(
        n,
        "import-equals",
        "import = require() is not allowed",
        "ERROR",
        "imports",
      );
    if (
      ts.isCallExpression(n) &&
      n.expression.kind === ts.SyntaxKind.ImportKeyword
    )
      add(
        n,
        "dynamic-import",
        "Dynamic import is not allowed",
        "ERROR",
        "imports",
      );

    // forbidden globals
    if (
      ts.isIdentifier(n) &&
      FORBIDDEN_GLOBALS.has(n.text) &&
      !isDeclarationName(n) &&
      !local.has(n.text)
    ) {
      add(
        n,
        `global-${n.text}`,
        `${n.text} is not allowed: ${FORBIDDEN_GLOBALS.get(n.text)}`,
      );
    }
    if (
      ts.isIdentifier(n) &&
      n.text === "process" &&
      local.has("process") &&
      !isEnv &&
      !isDeclarationName(n)
    ) {
      add(
        n,
        "global-process",
        "process is only read in fixtures/environment.ts",
      );
    }
    if (
      isEnv &&
      ts.isIdentifier(n) &&
      n.text === "process" &&
      !isDeclarationName(n)
    ) {
      const parent = n.parent;
      const envRead =
        ts.isPropertyAccessExpression(parent) &&
        parent.expression === n &&
        parent.name.text === "env" &&
        (ts.isElementAccessExpression(parent.parent) ||
          ts.isPropertyAccessExpression(parent.parent));
      if (!envRead)
        add(n, "process-env", "Only process.env values may be read");
    }
    if (n.kind === ts.SyntaxKind.DebuggerStatement)
      add(n, "debugger", "debugger statements are not allowed");
    if (ts.isWithStatement(n))
      add(n, "with", "with statements are not allowed");
    if (
      ts.isNewExpression(n) &&
      ts.isIdentifier(n.expression) &&
      n.expression.text === "Function"
    )
      add(n, "new-function", "Function constructor is not allowed");

    // strings: hard-coded URLs, XPath
    if (
      ts.isStringLiteral(n) ||
      ts.isNoSubstitutionTemplateLiteral(n) ||
      ts.isTemplateHead(n) ||
      ts.isTemplateMiddle(n) ||
      ts.isTemplateTail(n)
    ) {
      const text = n.text;
      if (ABSOLUTE_URL.test(text))
        add(
          n,
          "absolute-url",
          "Hard-coded URL; routes are relative to the environment's base URL",
        );
    }

    if (ts.isCallExpression(n)) {
      const name = calleeName(n);
      const root = rootOf(n.expression);
      const first = stringValue(n.arguments[0]);
      if (name === "waitForTimeout")
        add(
          n,
          "fixed-wait",
          "Fixed waits are not allowed; use web-first assertions",
        );
      if (
        name === "$" ||
        name === "$$" ||
        name === "$eval" ||
        name === "$$eval"
      )
        add(n, "element-handle", `page.${name} is not web-first; use locators`);
      if (
        (name === "locator" || name === "waitForSelector") &&
        first !== undefined
      ) {
        if (XPATH.test(first))
          add(
            n,
            "xpath",
            "XPath selectors are not allowed; use role, label or test id locators",
          );
        else if (POSITIONAL.test(first))
          add(n, "positional-selector", "Positional selectors are not allowed");
      }
      if (
        (name === "evaluate" ||
          name === "evaluateHandle" ||
          name === "addInitScript") &&
        first !== undefined
      )
        add(n, "string-evaluate", "Code passed as a string is not allowed");
      if (name === "nth" || name === "first" || name === "last")
        add(
          n,
          "positional-locator",
          `${name}() picks an element by position; prefer a unique semantic locator`,
          "WARNING",
        );
      if (
        name === "only" &&
        root &&
        (root.text === "test" || root.text === "describe")
      )
        add(n, "focused-test", "Focused tests (.only) are not allowed");
      if (name === "waitForLoadState" && first === "networkidle")
        add(
          n,
          "networkidle",
          "networkidle waits are flaky; assert on the expected state",
          "WARNING",
        );
      if (name === "catch" && isSpec) {
        const handler = n.arguments[0];
        if (!handler || !containsThrow(handler))
          add(n, "swallowed-error", "Promise errors must not be swallowed");
      }
      if (
        root?.text === "expect" &&
        ts.isIdentifier(n.expression) &&
        n.expression.text === "expect"
      ) {
        const subject = n.arguments[0];
        if (subject && isConstant(subject))
          add(
            n,
            "constant-assertion",
            "Assertion on a constant cannot fail meaningfully",
          );
      }
      if (
        ts.isPropertyAccessExpression(n.expression) &&
        n.expression.name.text === "configure" &&
        root?.text === "test"
      ) {
        add(
          n,
          "describe-configure",
          "test.describe.configure is not allowed (no retries or serial mode)",
        );
      }
      if (name === "setTimeout" && root?.text === "test") {
        // test.setTimeout is a timeout, not a wait: allowed.
      }
    }

    // retries anywhere except "retries: 0"
    if (
      ts.isPropertyAssignment(n) &&
      ts.isIdentifier(n.name) &&
      n.name.text === "retries"
    ) {
      if (!(ts.isNumericLiteral(n.initializer) && n.initializer.text === "0"))
        add(n, "retries", "Retries hide failures; only retries: 0 is allowed");
    }
    if (
      ts.isPropertyAssignment(n) &&
      ts.isIdentifier(n.name) &&
      n.name.text === "force" &&
      n.initializer.kind === ts.SyntaxKind.TrueKeyword
    )
      add(
        n,
        "force-action",
        "force: true skips actionability checks",
        "WARNING",
      );

    // swallowed exceptions
    if (ts.isCatchClause(n) && !containsThrow(n.block))
      add(
        n,
        "swallowed-error",
        "catch blocks must rethrow; failures must not be hidden",
      );

    // tests must assert
    if (
      isSpec &&
      ts.isCallExpression(n) &&
      ts.isIdentifier(n.expression) &&
      n.expression.text === "test"
    ) {
      const fn = n.arguments[n.arguments.length - 1];
      if (
        !fn ||
        !(ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) ||
        !containsExpect(fn.body)
      )
        add(
          n,
          "no-assertion",
          "Every test needs at least one expect() assertion",
        );
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}

// --- identity ---------------------------------------------------------------------------------------------------

export interface DeclaredTest {
  path: string;
  title: string;
  caseIds: string[];
  tags: string[];
  line: number;
  endLine: number;
}

/** The test(...) declarations of a spec with their testCaseId annotations and tags. */
export function declaredTests(file: SourceFile): DeclaredTest[] {
  const sf = ts.createSourceFile(
    file.path,
    file.content,
    ts.ScriptTarget.ES2022,
    true,
    ts.ScriptKind.TS,
  );
  const out: DeclaredTest[] = [];
  const visit = (n: ts.Node): void => {
    if (
      ts.isCallExpression(n) &&
      ts.isIdentifier(n.expression) &&
      n.expression.text === "test"
    ) {
      const title = stringValue(n.arguments[0]) ?? "";
      const details = n.arguments.length >= 3 ? n.arguments[1] : undefined;
      const caseIds: string[] = [];
      const tags: string[] = [];
      if (details && ts.isObjectLiteralExpression(details)) {
        for (const prop of details.properties) {
          if (!ts.isPropertyAssignment(prop) || !ts.isIdentifier(prop.name))
            continue;
          const values = ts.isArrayLiteralExpression(prop.initializer)
            ? [...prop.initializer.elements]
            : [prop.initializer];
          if (prop.name.text === "tag")
            for (const v of values) {
              const s = stringValue(v);
              if (s) tags.push(s);
            }
          if (prop.name.text === "annotation")
            for (const v of values) {
              if (!ts.isObjectLiteralExpression(v)) continue;
              let type: string | undefined;
              let description: string | undefined;
              for (const p of v.properties) {
                if (!ts.isPropertyAssignment(p) || !ts.isIdentifier(p.name))
                  continue;
                if (p.name.text === "type") type = stringValue(p.initializer);
                if (p.name.text === "description")
                  description = stringValue(p.initializer);
              }
              if (type === "testCaseId" && description)
                caseIds.push(description);
            }
        }
      }
      const start = sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
      const end = sf.getLineAndCharacterOfPosition(n.getEnd()).line + 1;
      out.push({
        path: file.path,
        title,
        caseIds,
        tags,
        line: start,
        endLine: end,
      });
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}

/**
 * Identity and traceability: every test names exactly one known test case, no case is automated twice, titles
 * are unique per file, and every case the build rendered is declared.
 */
export function checkIdentity(
  specs: SourceFile[],
  known: ReadonlySet<string>,
  expected: ReadonlyMap<string, string>,
): { findings: Finding[]; tests: DeclaredTest[] } {
  const findings: Finding[] = [];
  const all: DeclaredTest[] = [];
  const seen = new Map<string, DeclaredTest>();
  for (const f of specs) {
    const tests = declaredTests(f);
    const titles = new Set<string>();
    if (!tests.length)
      findings.push({
        check: "identity",
        severity: "ERROR",
        path: f.path,
        rule: "empty-spec",
        message: "A spec must declare at least one test",
      });
    for (const t of tests) {
      all.push(t);
      if (titles.has(t.title))
        findings.push({
          check: "identity",
          severity: "ERROR",
          path: f.path,
          line: t.line,
          rule: "duplicate-title",
          message: "Duplicate test title in the file",
        });
      titles.add(t.title);
      if (t.caseIds.length !== 1) {
        findings.push({
          check: "identity",
          severity: "ERROR",
          path: f.path,
          line: t.line,
          rule: "test-case-annotation",
          message:
            'Every test needs exactly one { type: "testCaseId", description: <test case id> } annotation',
        });
        continue;
      }
      const id = t.caseIds[0]!;
      if (!UUID.test(id) || !known.has(id.toLowerCase())) {
        findings.push({
          check: "traceability",
          severity: "ERROR",
          path: f.path,
          line: t.line,
          rule: "unknown-case",
          message:
            "The test names a test case that does not exist in the project",
        });
        continue;
      }
      const other = seen.get(id.toLowerCase());
      if (other)
        findings.push({
          check: "identity",
          severity: "ERROR",
          path: f.path,
          line: t.line,
          caseId: id,
          rule: "duplicate-case",
          message: `The test case is already automated by ${other.path}:${other.line}`,
        });
      else seen.set(id.toLowerCase(), t);
    }
  }
  for (const [caseId, path] of expected) {
    if (!seen.has(caseId.toLowerCase()))
      findings.push({
        check: "traceability",
        severity: "ERROR",
        path,
        caseId,
        rule: "missing-test",
        message: "A rendered test case has no test in its file",
      });
  }
  return { findings, tests: all };
}

/** Paths of the repository and of each file (classification, case-insensitive collisions). */
export function checkPaths(
  files: Array<{ path: string; kind: string }>,
): Finding[] {
  const out: Finding[] = [];
  const lower = new Map<string, string>();
  for (const f of files) {
    const c = classify(f.path);
    if ("error" in c) {
      out.push({
        check: "paths",
        severity: "ERROR",
        path: f.path.slice(0, 300),
        rule: "invalid-path",
        message: c.error,
      });
      continue;
    }
    if (c.kind === "MANIFEST")
      out.push({
        check: "paths",
        severity: "ERROR",
        path: f.path,
        rule: "manifest",
        message: "The manifest is written by the publication",
      });
    if (c.kind !== f.kind)
      out.push({
        check: "paths",
        severity: "ERROR",
        path: f.path,
        rule: "kind",
        message: `Declared kind ${f.kind} does not match the path (${c.kind})`,
      });
    const key = f.path.toLowerCase();
    const other = lower.get(key);
    if (other !== undefined)
      out.push({
        check: "paths",
        severity: "ERROR",
        path: f.path,
        rule: "collision",
        message: `Path collides with ${other}`,
      });
    lower.set(key, f.path);
  }
  return out;
}

/** The environment configuration is centralised and complete. */
export function checkEnvironment(
  files: ReadonlyMap<string, string>,
): Finding[] {
  const out: Finding[] = [];
  const config = files.get("playwright.config.ts");
  if (!config)
    out.push({
      check: "environment",
      severity: "ERROR",
      path: "playwright.config.ts",
      rule: "missing-config",
      message: "playwright.config.ts is missing",
    });
  else if (!/environment\.baseUrl/.test(config))
    out.push({
      check: "environment",
      severity: "ERROR",
      path: "playwright.config.ts",
      rule: "base-url",
      message:
        "The base URL must come from fixtures/environment (environment.baseUrl)",
    });
  if (!files.has(ENVIRONMENT_FILE))
    out.push({
      check: "environment",
      severity: "ERROR",
      path: ENVIRONMENT_FILE,
      rule: "missing-environment",
      message: "fixtures/environment.ts is missing",
    });
  if (!files.has("fixtures/index.ts"))
    out.push({
      check: "environment",
      severity: "ERROR",
      path: "fixtures/index.ts",
      rule: "missing-fixtures",
      message: "fixtures/index.ts is missing",
    });
  return out;
}

/** JSON test data: valid JSON, no URLs or secrets. */
export function checkData(file: SourceFile): Finding[] {
  const out: Finding[] = [];
  try {
    JSON.parse(file.content);
  } catch {
    out.push({
      check: "policy",
      severity: "ERROR",
      path: file.path,
      rule: "json",
      message: "Invalid JSON",
    });
    return out;
  }
  file.content.split("\n").forEach((text, i) => {
    if (ABSOLUTE_URL.test(text))
      out.push({
        check: "policy",
        severity: "ERROR",
        path: file.path,
        line: i + 1,
        rule: "absolute-url",
        message: "Hard-coded URL in test data; routes are relative",
      });
  });
  return out;
}

/**
 * Test bodies of published specs by test case id (for carrying an authored body forward when a case has no
 * deterministic rendering). Bodies of rendered tests (which read the file's test data) are not carried.
 */
export function testBodies(file: SourceFile): Map<string, string> {
  const out = new Map<string, string>();
  const sf = ts.createSourceFile(file.path, file.content, ts.ScriptTarget.ES2022, true, ts.ScriptKind.TS);
  const visit = (n: ts.Node): void => {
    if (ts.isCallExpression(n) && ts.isIdentifier(n.expression) && n.expression.text === "test") {
      const fn = n.arguments[n.arguments.length - 1];
      const id = declaredTests({ path: file.path, content: n.getText(sf) })[0]?.caseIds;
      if (fn && (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) && ts.isBlock(fn.body) && id?.length === 1) {
        const inner = file.content.slice(fn.body.getStart(sf) + 1, fn.body.getEnd() - 1);
        const lines = inner.replace(/\r\n?/g, "\n").split("\n");
        while (lines.length && !lines[0]!.trim()) lines.shift();
        while (lines.length && !lines[lines.length - 1]!.trim()) lines.pop();
        const pad = Math.min(...lines.filter((l) => l.trim()).map((l) => l.length - l.trimStart().length));
        const body = lines.map((l) => l.slice(Number.isFinite(pad) ? pad : 0)).join("\n");
        if (body && !/^const d = data\[/.test(body)) out.set(id[0]!.toLowerCase(), body);
      }
      return;
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}
