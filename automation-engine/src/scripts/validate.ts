import { spawn } from "node:child_process";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import path from "node:path";
import { ESLint } from "eslint";
import tseslint from "typescript-eslint";
import ts from "typescript";
import { classify } from "./paths.js";
import {
  checkData,
  checkEnvironment,
  checkIdentity,
  checkPaths,
  checkPolicy,
  scanSecrets,
  type DeclaredTest,
  type Finding,
} from "./policy.js";
import { frameworkFiles } from "./templates.js";

/**
 * The validation pipeline for generated and edited repository files. Generated code is untrusted: the compiler
 * and ESLint only read it; the one step that loads it (Playwright's --list discovery) runs in a Node
 * permission-model sandbox that can read only the sandbox and node_modules, write only its caches, and has no
 * network or child processes. Tests are never executed.
 */
export interface RepoFile {
  path: string;
  kind: string;
  content: string;
}

export type CheckName = Finding["check"];
export const CHECKS: CheckName[] = [
  "paths",
  "secrets",
  "policy",
  "imports",
  "environment",
  "typescript",
  "eslint",
  "identity",
  "traceability",
  "discovery",
];

export interface CheckResult {
  name: CheckName;
  status: "PASSED" | "FAILED" | "SKIPPED";
  issues: number;
  durationMs: number;
}

export interface Validation {
  findings: Finding[];
  checks: CheckResult[];
  tests: DeclaredTest[];
  listedTests?: number;
}

export interface ValidateOptions {
  knownCaseIds: ReadonlySet<string>;
  /** caseId -> spec path of tests the build rendered (traceability: each must be declared). */
  expected: ReadonlyMap<string, string>;
  signal?: AbortSignal;
  /** Discovery timeout (ms). */
  listTimeoutMs?: number;
}

export const MAX_FILE_BYTES = 400_000;
export const MAX_FILES = 600;
const LIST_TIMEOUT_MS = 90_000;
const MAX_OUTPUT = 20_000_000;

const require = createRequire(import.meta.url);
const PLAYWRIGHT_PACKAGE = require.resolve("@playwright/test/package.json");
const PLAYWRIGHT_DIR = path.dirname(PLAYWRIGHT_PACKAGE);
/** The node_modules folder holding @playwright/test (shared with the generated repository's imports). */
const NODE_MODULES = path.dirname(path.dirname(PLAYWRIGHT_DIR));
const PLAYWRIGHT_CLI = path.join(PLAYWRIGHT_DIR, "cli.js");
export const PLAYWRIGHT_VERSION = (
  require("@playwright/test/package.json") as { version: string }
).version;

const STRICT_CONFIG = new Map(
  frameworkFiles({ locators: false, api: false, visual: false })
    .filter((f) => f.path === "package.json" || f.path === "tsconfig.json")
    .map((f) => [f.path, f.content]),
);

function errors(findings: Finding[]): number {
  return findings.filter((f) => f.severity === "ERROR").length;
}

/** Runs every check; findings carry repository-relative paths only. */
export async function validate(
  files: RepoFile[],
  opts: ValidateOptions,
): Promise<Validation> {
  const findings: Finding[] = [];
  const checks: CheckResult[] = [];
  const timed = <T>(name: CheckName, run: () => T): T => {
    const start = Date.now();
    const before = findings.length;
    const out = run();
    const mine = findings.slice(before).filter((f) => f.check === name);
    checks.push({
      name,
      status: errors(mine) ? "FAILED" : "PASSED",
      issues: mine.length,
      durationMs: Date.now() - start,
    });
    return out;
  };
  const byPath = new Map(files.map((f) => [f.path, f.content]));
  const repoPaths = new Set(byPath.keys());
  const ts_ = files.filter((f) => f.path.endsWith(".ts"));
  const specs = files.filter((f) => f.path.endsWith(".spec.ts"));

  // Structural checks: always run, cheap.
  timed("paths", () => {
    findings.push(...checkPaths(files));
    if (files.length > MAX_FILES)
      findings.push({
        check: "paths",
        severity: "ERROR",
        rule: "too-many-files",
        message: `More than ${MAX_FILES} files`,
      });
    for (const f of files)
      if (Buffer.byteLength(f.content, "utf8") > MAX_FILE_BYTES)
        findings.push({
          check: "paths",
          severity: "ERROR",
          path: f.path,
          rule: "too-large",
          message: `File larger than ${MAX_FILE_BYTES} bytes`,
        });
  });
  timed("secrets", () => {
    for (const f of files) findings.push(...scanSecrets(f));
  });
  // policy and imports come from one AST pass; record them as two checks.
  const startPolicy = Date.now();
  const astFindings: Finding[] = [];
  for (const f of ts_) astFindings.push(...checkPolicy(f, repoPaths));
  for (const f of files) {
    if ("kind" in classify(f.path) && f.path.startsWith("test-data/"))
      astFindings.push(...checkData(f));
    const strict = STRICT_CONFIG.get(f.path);
    if (strict !== undefined && f.content !== strict)
      astFindings.push({
        check: "policy",
        severity: "ERROR",
        path: f.path,
        rule: "framework-config",
        message: `${f.path} is managed by Q-AI and cannot be changed`,
      });
  }
  findings.push(...astFindings);
  const policyMs = Date.now() - startPolicy;
  for (const name of ["policy", "imports"] as const) {
    const mine = astFindings.filter((f) => f.check === name);
    checks.push({
      name,
      status: errors(mine) ? "FAILED" : "PASSED",
      issues: mine.length,
      durationMs: name === "policy" ? policyMs : 0,
    });
  }
  timed("environment", () => findings.push(...checkEnvironment(byPath)));

  // Compiler and linter (read-only analysis).
  let program: ts.Program | undefined;
  const sandbox = await mkdtemp(path.join(tmpdir(), "qai-scripts-"));
  try {
    for (const f of files) {
      if ("error" in classify(f.path)) continue;
      const target = path.join(sandbox, ...f.path.split("/"));
      await mkdir(path.dirname(target), { recursive: true });
      await writeFile(target, f.content, "utf8");
    }
    const rootNames = ts_
      .filter((f) => !("error" in classify(f.path)))
      .map((f) => path.join(sandbox, ...f.path.split("/")));
    timed("typescript", () => {
      program = ts.createProgram(rootNames, compilerOptions());
      for (const d of ts.getPreEmitDiagnostics(program))
        findings.push(tsFinding(d, sandbox));
    });
    const lintStart = Date.now();
    const lint = await runEslint(sandbox, rootNames, program!);
    findings.push(...lint);
    checks.push({
      name: "eslint",
      status: errors(lint) ? "FAILED" : "PASSED",
      issues: lint.length,
      durationMs: Date.now() - lintStart,
    });

    const idStart = Date.now();
    const identity = checkIdentity(specs, opts.knownCaseIds, opts.expected);
    const idMs = Date.now() - idStart;
    for (const name of ["identity", "traceability"] as const) {
      const mine = identity.findings.filter((f) => f.check === name);
      findings.push(...mine);
      checks.push({
        name,
        status: errors(mine) ? "FAILED" : "PASSED",
        issues: mine.length,
        durationMs: name === "identity" ? idMs : 0,
      });
    }

    // Discovery only when everything before it passed: never load code that failed the static checks.
    if (errors(findings) || !specs.length) {
      checks.push({
        name: "discovery",
        status: "SKIPPED",
        issues: 0,
        durationMs: 0,
      });
      return { findings, checks, tests: identity.tests };
    }
    const listStart = Date.now();
    const listed = await listTests(
      sandbox,
      opts.signal,
      opts.listTimeoutMs ?? LIST_TIMEOUT_MS,
    );
    const listFindings = compareListed(listed, identity.tests);
    findings.push(...listFindings);
    checks.push({
      name: "discovery",
      status: errors(listFindings) ? "FAILED" : "PASSED",
      issues: listFindings.length,
      durationMs: Date.now() - listStart,
    });
    return {
      findings,
      checks,
      tests: identity.tests,
      listedTests: listed.tests.length,
    };
  } finally {
    await rm(sandbox, { recursive: true, force: true });
  }
}

function compilerOptions(): ts.CompilerOptions {
  return {
    strict: true,
    noEmit: true,
    target: ts.ScriptTarget.ES2022,
    lib: ["lib.es2022.d.ts", "lib.dom.d.ts"],
    module: ts.ModuleKind.ESNext,
    moduleResolution: ts.ModuleResolutionKind.Bundler,
    resolveJsonModule: true,
    esModuleInterop: true,
    skipLibCheck: true,
    noFallthroughCasesInSwitch: true,
    types: [],
    typeRoots: [path.join(NODE_MODULES, "@types")],
    paths: { "@playwright/test": [PLAYWRIGHT_DIR] },
  };
}

function relative(
  sandbox: string,
  file: string | undefined,
): string | undefined {
  if (!file) return undefined;
  const rel = path.relative(sandbox, path.resolve(file));
  if (rel.startsWith("..") || path.isAbsolute(rel)) return undefined;
  return rel.split(path.sep).join("/");
}

function tsFinding(d: ts.Diagnostic, sandbox: string): Finding {
  const where =
    d.file && d.start !== undefined
      ? d.file.getLineAndCharacterOfPosition(d.start)
      : undefined;
  const file = relative(sandbox, d.file?.fileName);
  return {
    check: "typescript",
    severity: d.category === ts.DiagnosticCategory.Error ? "ERROR" : "WARNING",
    ...(file ? { path: file } : {}),
    ...(where ? { line: where.line + 1, column: where.character + 1 } : {}),
    rule: `TS${d.code}`,
    message: ts.flattenDiagnosticMessageText(d.messageText, " ").slice(0, 1000),
  };
}

async function runEslint(
  sandbox: string,
  files: string[],
  program: ts.Program,
): Promise<Finding[]> {
  if (!files.length) return [];
  const eslint = new ESLint({
    cwd: sandbox,
    overrideConfigFile: true,
    overrideConfig: [
      ...tseslint.configs.recommendedTypeChecked.map((c) => ({
        ...c,
        files: ["**/*.ts"],
      })),
      {
        files: ["**/*.ts"],
        languageOptions: { parserOptions: { programs: [program] } },
        rules: {
          "@typescript-eslint/no-floating-promises": "error",
          "@typescript-eslint/await-thenable": "error",
          "no-empty": "error",
        },
      },
    ],
  });
  const results = await eslint.lintFiles(files);
  const out: Finding[] = [];
  for (const r of results) {
    const file = relative(sandbox, r.filePath);
    for (const m of r.messages) {
      out.push({
        check: "eslint",
        severity: m.severity === 2 ? "ERROR" : "WARNING",
        ...(file ? { path: file } : {}),
        line: m.line,
        column: m.column,
        ...(m.ruleId ? { rule: m.ruleId } : {}),
        message: m.message.slice(0, 1000),
      });
    }
  }
  return out;
}

// --- sandboxed discovery ----------------------------------------------------------------------------------------

interface ListedTest {
  file: string;
  title: string;
  caseIds: string[];
}
interface Listed {
  tests: ListedTest[];
  errors: Array<{ path?: string; line?: number; message: string }>;
}

interface JsonSuite {
  title?: string;
  file?: string;
  suites?: JsonSuite[];
  specs?: Array<{
    title: string;
    file?: string;
    tests?: Array<{
      annotations?: Array<{ type: string; description?: string }>;
    }>;
  }>;
}
interface JsonReport {
  suites?: JsonSuite[];
  errors?: Array<{
    message?: string;
    location?: { file?: string; line?: number };
  }>;
}

function sanitizeMessage(message: string, sandbox: string): string {
  return message
    .split(sandbox)
    .join("")
    .split(NODE_MODULES)
    .join("node_modules")
    .replace(/\u001b\[[0-9;]*m/g, "")
    .slice(0, 1000);
}

/** playwright test --list in the permission-model sandbox (network, child processes and writes outside caches denied). */
export async function listTests(
  sandbox: string,
  signal: AbortSignal | undefined,
  timeoutMs: number,
): Promise<Listed> {
  const cache = path.join(sandbox, ".pw-cache");
  const results = path.join(sandbox, "test-results");
  await mkdir(cache, { recursive: true });
  const args = [
    "--permission",
    `--allow-fs-read=${sandbox}`,
    `--allow-fs-read=${NODE_MODULES}`,
    `--allow-fs-write=${cache}`,
    `--allow-fs-write=${results}`,
    "--disallow-code-generation-from-strings",
    PLAYWRIGHT_CLI,
    "test",
    "--list",
    "--reporter=json",
  ];
  const env: Record<string, string> = {
    NODE_PATH: NODE_MODULES,
    PLAYWRIGHT_TRANSFORM_CACHE_DIR: cache,
    PLAYWRIGHT_BROWSERS_PATH: "0",
    CI: "1",
    NO_COLOR: "1",
  };
  if (process.env["SystemRoot"]) env["SystemRoot"] = process.env["SystemRoot"];
  const { code, stdout, stderr } = await new Promise<{
    code: number | null;
    stdout: string;
    stderr: string;
  }>((resolve, reject) => {
    const child = spawn(process.execPath, args, {
      cwd: sandbox,
      env,
      stdio: ["ignore", "pipe", "pipe"],
      windowsHide: true,
    });
    let out = "";
    let err = "";
    const timer = setTimeout(() => child.kill("SIGKILL"), timeoutMs);
    const abort = () => child.kill("SIGKILL");
    signal?.addEventListener("abort", abort, { once: true });
    child.stdout.on("data", (b: Buffer) => {
      if (out.length < MAX_OUTPUT) out += b.toString("utf8");
    });
    child.stderr.on("data", (b: Buffer) => {
      if (err.length < 200_000) err += b.toString("utf8");
    });
    child.on("error", (e) => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
      reject(e);
    });
    child.on("close", (c) => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
      resolve({ code: c, stdout: out, stderr: err });
    });
  });
  signal?.throwIfAborted();
  const start = stdout.indexOf("{");
  let report: JsonReport | undefined;
  if (start >= 0) {
    try {
      report = JSON.parse(stdout.slice(start)) as JsonReport;
    } catch {
      report = undefined;
    }
  }
  if (!report) {
    return {
      tests: [],
      errors: [
        {
          message: sanitizeMessage(
            `Discovery failed (exit ${code ?? "killed"}): ${stderr || stdout}`,
            sandbox,
          ),
        },
      ],
    };
  }
  const tests: ListedTest[] = [];
  const walk = (s: JsonSuite, file: string | undefined): void => {
    const f = s.file ?? file;
    for (const spec of s.specs ?? []) {
      const caseIds = (spec.tests ?? [])
        .flatMap((t) => t.annotations ?? [])
        .filter((a) => a.type === "testCaseId" && a.description)
        .map((a) => a.description!.toLowerCase());
      tests.push({
        file: (spec.file ?? f ?? "").split("\\").join("/"),
        title: spec.title,
        caseIds: [...new Set(caseIds)],
      });
    }
    for (const child of s.suites ?? []) walk(child, f);
  };
  for (const s of report.suites ?? []) walk(s, undefined);
  const errorsOut = (report.errors ?? []).map((e) => {
    const p = relative(
      sandbox,
      e.location?.file ? path.resolve(sandbox, e.location.file) : undefined,
    );
    return {
      ...(p ? { path: p } : {}),
      ...(e.location?.line ? { line: e.location.line } : {}),
      message: sanitizeMessage(e.message ?? "Discovery error", sandbox),
    };
  });
  return { tests, errors: errorsOut };
}

/** Every declared test must be discovered with its case annotation, and discovery must report no errors. */
export function compareListed(
  listed: Listed,
  declared: DeclaredTest[],
): Finding[] {
  const out: Finding[] = listed.errors.map((e) => ({
    check: "discovery" as const,
    severity: "ERROR" as const,
    ...(e.path ? { path: e.path } : {}),
    ...(e.line ? { line: e.line } : {}),
    rule: "load-error",
    message: e.message,
  }));
  const found = new Set(listed.tests.flatMap((t) => t.caseIds));
  for (const t of declared) {
    const id = t.caseIds[0]?.toLowerCase();
    if (id && !found.has(id))
      out.push({
        check: "discovery",
        severity: "ERROR",
        path: t.path,
        line: t.line,
        caseId: id,
        rule: "not-discovered",
        message: "Playwright did not discover this test",
      });
  }
  const declaredCount = declared.length;
  if (!listed.errors.length && listed.tests.length !== declaredCount)
    out.push({
      check: "discovery",
      severity: "ERROR",
      rule: "test-count",
      message: `Playwright discovered ${listed.tests.length} tests; the files declare ${declaredCount}`,
    });
  return out;
}
