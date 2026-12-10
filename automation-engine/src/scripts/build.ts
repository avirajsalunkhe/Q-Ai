import { createHash } from "node:crypto";
import {
  ContractValidator,
  type ScriptBuildContext,
  type ScriptBuildResult,
} from "@qai/contracts";
import {
  BackendError,
  PermanentJobError,
  type BackendClient,
  type JobHandler,
} from "@qai/worker-runtime";
import type { Finding } from "./policy.js";
import { declaredTests, testBodies } from "./policy.js";
import { render, type CaseInput, type RenderedTest } from "./render.js";
import {
  PLAYWRIGHT_VERSION,
  validate,
  type RepoFile,
  type Validation,
} from "./validate.js";

const validator = new ContractValidator();
const SCHEMA = "test-script.schema.json";
/** Render-validate rounds: each round removes the cases whose tests failed, until the rest is clean. */
const MAX_ROUNDS = 4;
const MAX_DIAGNOSTICS = 500;

type Rejected = ScriptBuildResult["rejected"][number];

/** Job-scoped calls to the backend's internal script endpoints (lease-checked there). */
class ScriptClient {
  private readonly base: string;
  constructor(
    private readonly backend: BackendClient,
    jobId: string,
    private readonly workerId: string,
    private readonly correlationId: string,
  ) {
    this.base = `/internal/v1/scripts/jobs/${encodeURIComponent(jobId)}`;
  }

  async context(): Promise<ScriptBuildContext> {
    const body = await this.call("GET", "/context");
    return validator.assert<ScriptBuildContext>(
      SCHEMA,
      body,
      "ScriptBuildContext",
    );
  }

  async result(result: ScriptBuildResult): Promise<unknown> {
    validator.assert<ScriptBuildResult>(SCHEMA, result, "ScriptBuildResult");
    return this.call("POST", "/result", result);
  }

  private async call(
    method: "GET" | "POST",
    path: string,
    body?: unknown,
  ): Promise<unknown> {
    try {
      const res = await this.backend.workerRequest(
        method,
        `${this.base}${path}`,
        this.workerId,
        this.correlationId,
        body,
      );
      return res.body;
    } catch (err) {
      if (
        err instanceof BackendError &&
        err.status >= 400 &&
        err.status < 500 &&
        err.status !== 429
      )
        throw new PermanentJobError(
          `SCRIPTS_${err.status}`,
          `Backend rejected ${method} ${path}: ${err.message}`.slice(0, 500),
        );
      throw err;
    }
  }
}

function sha256(content: string): string {
  return createHash("sha256").update(content, "utf8").digest("hex");
}

function diagnostic(f: Finding): ScriptBuildResult["diagnostics"][number] {
  return {
    check: f.check,
    severity: f.severity,
    ...(f.path ? { path: f.path } : {}),
    ...(f.line ? { line: f.line } : {}),
    ...(f.column ? { column: f.column } : {}),
    ...(f.rule ? { rule: f.rule.slice(0, 100) } : {}),
    ...(f.caseId ? { caseId: f.caseId } : {}),
    message: f.message.slice(0, 1000),
  };
}

/**
 * Attributes error findings to the generated tests they come from: a finding with a case id, inside a test's
 * lines, or anywhere in a generated spec or its test data (then every case of that file). Errors elsewhere (the
 * framework or a kept file) cannot be fixed by dropping a case.
 */
export function attribute(
  errors: Finding[],
  tests: RenderedTest[],
  generatedPaths: ReadonlySet<string>,
): { byCase: Map<string, Finding[]>; unattributed: Finding[] } {
  const byCase = new Map<string, Finding[]>();
  const unattributed: Finding[] = [];
  const add = (caseId: string, f: Finding) =>
    byCase.set(caseId, [...(byCase.get(caseId) ?? []), f]);
  for (const f of errors) {
    const own = f.caseId
      ? tests.find((t) => t.caseId.toLowerCase() === f.caseId!.toLowerCase())
      : undefined;
    if (own) {
      add(own.caseId, f);
      continue;
    }
    const spec = f.path?.startsWith("test-data/")
      ? f.path.slice("test-data/".length).replace(/\.json$/, ".spec.ts")
      : f.path;
    if (!spec || !generatedPaths.has(spec)) {
      unattributed.push(f);
      continue;
    }
    const inFile = tests.filter((t) => t.path === spec);
    const at =
      f.line !== undefined && spec === f.path
        ? inFile.find((t) => f.line! >= t.startLine && f.line! <= t.endLine)
        : undefined;
    const targets = at ? [at] : inFile;
    if (!targets.length) unattributed.push(f);
    for (const t of targets) add(t.caseId, f);
  }
  return { byCase, unattributed };
}

function toFile(
  f: RepoFile,
  caseIds: string[],
): ScriptBuildResult["files"][number] {
  return {
    path: f.path,
    kind: f.kind as ScriptBuildResult["files"][number]["kind"],
    content: f.content,
    sha256: sha256(f.content),
    ...(caseIds.length ? { caseIds } : {}),
  };
}

function caseIdsByPath(v: Validation): Map<string, string[]> {
  const out = new Map<string, string[]>();
  for (const t of v.tests) {
    const id = t.caseIds[0];
    if (t.caseIds.length === 1 && id)
      out.set(t.path, [...(out.get(t.path) ?? []), id.toLowerCase()]);
  }
  return out;
}

function testsOf(v: Validation): ScriptBuildResult["tests"] {
  return v.tests
    .filter((t) => t.caseIds.length === 1)
    .map((t) => ({
      caseId: t.caseIds[0]!.toLowerCase(),
      path: t.path,
      title: t.title.slice(0, 600),
      line: t.line,
    }));
}

/** VALIDATE: an edited repository is valid as a whole, or rejected with its diagnostics (nothing is dropped). */
export async function validateEdit(
  ctx: ScriptBuildContext,
  signal?: AbortSignal,
): Promise<ScriptBuildResult> {
  const files: RepoFile[] = ctx.files.map((f) => ({
    path: f.path,
    kind: f.kind,
    content: f.content,
  }));
  const v = await validate(files, {
    knownCaseIds: new Set(
      (ctx.knownCaseIds ?? []).map((id) => id.toLowerCase()),
    ),
    expected: new Map(),
    ...(signal ? { signal } : {}),
  });
  const valid = !v.findings.some((f) => f.severity === "ERROR");
  const ids = caseIdsByPath(v);
  return {
    valid,
    files: valid ? files.map((f) => toFile(f, ids.get(f.path) ?? [])) : [],
    tests: valid ? testsOf(v) : [],
    rejected: [],
    unrendered: [],
    checks: v.checks,
    diagnostics: v.findings.slice(0, MAX_DIAGNOSTICS).map(diagnostic),
    ...(v.listedTests !== undefined ? { listedTests: v.listedTests } : {}),
    playwrightVersion: PLAYWRIGHT_VERSION,
  };
}

/** GENERATE: render, validate, drop the cases whose tests fail, repeat; only valid files are returned. */
export async function generate(
  ctx: ScriptBuildContext,
  signal?: AbortSignal,
): Promise<ScriptBuildResult> {
  const preserved: RepoFile[] = ctx.preserved.map((f) => ({
    path: f.path,
    kind: f.kind,
    content: f.content,
  }));
  const preservedPaths = new Set(preserved.map((f) => f.path));
  const preservedCaseIds = new Set<string>();
  for (const f of preserved)
    if (f.path.endsWith(".spec.ts"))
      for (const t of declaredTests(f)) for (const id of t.caseIds) preservedCaseIds.add(id.toLowerCase());
  const carried = new Map<string, string>();
  for (const f of ctx.files)
    if (f.path.endsWith(".spec.ts"))
      for (const [id, body] of testBodies(f)) carried.set(id, body);
  const known = new Set((ctx.knownCaseIds ?? []).map((id) => id.toLowerCase()));
  for (const c of ctx.cases) known.add(c.id.toLowerCase());

  const exclude = new Set<string>();
  const rejected: Rejected[] = [];
  let last:
    | {
        v: Validation;
        files: RepoFile[];
        unrendered: ScriptBuildResult["unrendered"];
      }
    | undefined;
  for (let round = 0; round < MAX_ROUNDS; round++) {
    signal?.throwIfAborted();
    const out = render(ctx.cases as CaseInput[], {
      exclude,
      preservedPaths,
      preservedCaseIds,
      carried,
    });
    for (const r of out.bodyRejections) {
      exclude.add(r.caseId);
      rejected.push({
        caseId: r.caseId,
        path: r.path,
        stage: "policy",
        content: r.content.slice(0, 20_000),
        diagnostics: [
          {
            check: "policy",
            severity: "ERROR",
            path: r.path,
            rule: "body",
            caseId: r.caseId,
            message: r.message,
          },
        ],
      });
    }
    const files: RepoFile[] = [
      ...out.files.map((f) => ({
        path: f.path,
        kind: f.kind,
        content: f.content,
      })),
      ...preserved,
    ];
    files.sort((a, b) => a.path.localeCompare(b.path));
    const expected = new Map(out.tests.map((t) => [t.caseId, t.path]));
    const v = await validate(files, {
      knownCaseIds: known,
      expected,
      ...(signal ? { signal } : {}),
    });
    const errors = v.findings.filter((f) => f.severity === "ERROR");
    last = { v, files, unrendered: out.unrendered };
    if (!errors.length) break;
    const generated = new Set(
      out.files.filter((f) => f.kind === "SPEC").map((f) => f.path),
    );
    const { byCase, unattributed } = attribute(errors, out.tests, generated);
    if (unattributed.length || !byCase.size) {
      // The framework or a kept file is invalid: nothing can be published.
      return {
        valid: false,
        files: [],
        tests: [],
        rejected,
        unrendered: out.unrendered,
        checks: v.checks,
        diagnostics: v.findings.slice(0, MAX_DIAGNOSTICS).map(diagnostic),
        ...(v.listedTests !== undefined ? { listedTests: v.listedTests } : {}),
        playwrightVersion: PLAYWRIGHT_VERSION,
      };
    }
    for (const [caseId, findings] of byCase) {
      const t = out.tests.find((x) => x.caseId === caseId)!;
      exclude.add(caseId);
      rejected.push({
        caseId,
        path: t.path,
        stage: findings[0]!.check,
        content: t.source.slice(0, 20_000),
        diagnostics: findings.slice(0, 20).map(diagnostic),
      });
    }
    last = undefined;
  }
  if (!last) {
    // Still failing after the last round: publish nothing rather than an unvalidated tree.
    return {
      valid: false,
      files: [],
      tests: [],
      rejected,
      unrendered: [],
      checks: [],
      diagnostics: [
        {
          check: "traceability",
          severity: "ERROR",
          rule: "rounds",
          message: `Validation did not converge in ${MAX_ROUNDS} rounds`,
        },
      ],
      playwrightVersion: PLAYWRIGHT_VERSION,
    };
  }
  const { v, files, unrendered } = last;
  const ids = caseIdsByPath(v);
  return {
    valid: true,
    files: files.map((f) => toFile(f, ids.get(f.path) ?? [])),
    tests: testsOf(v),
    rejected,
    unrendered,
    checks: v.checks,
    diagnostics: v.findings
      .filter((f) => f.severity === "WARNING")
      .slice(0, MAX_DIAGNOSTICS)
      .map(diagnostic),
    ...(v.listedTests !== undefined ? { listedTests: v.listedTests } : {}),
    playwrightVersion: PLAYWRIGHT_VERSION,
  };
}

/** script.build: build (or validate) the run's repository and hand the result to the backend, which publishes. */
export const scriptBuildHandler: JobHandler = async (ctx) => {
  const client = new ScriptClient(
    ctx.backend,
    ctx.job.id,
    ctx.workerId,
    ctx.correlationId,
  );
  const input = await client.context();
  await ctx.emitEvent({
    eventType: "script.build_started",
    stage: "SCRIPT_GENERATION",
    runId: input.runId,
    severity: "INFO",
    message:
      input.mode === "VALIDATE"
        ? `Validating the edited repository (${input.files.length} files)`
        : `Building scripts for ${input.cases.length} test cases (attempt ${input.attempt})`,
  });
  const result =
    input.mode === "VALIDATE"
      ? await validateEdit(input, ctx.signal)
      : await generate(input, ctx.signal);
  ctx.signal.throwIfAborted();
  await client.result(result);
  const failed = result.checks
    .filter((c) => c.status === "FAILED")
    .map((c) => c.name);
  await ctx.emitEvent({
    eventType: "script.build_finished",
    stage: "SCRIPT_GENERATION",
    runId: input.runId,
    severity: result.valid ? "INFO" : "WARN",
    message: result.valid
      ? `Validated ${result.tests.length} tests in ${result.files.length} files; ${result.rejected.length} rejected, ${result.unrendered.length} not automated`
      : `Validation failed (${failed.join(", ") || "no valid files"}); nothing will be published`,
  });
  return {
    result: {
      valid: result.valid,
      files: result.files.length,
      tests: result.tests.length,
      rejected: result.rejected.length,
      unrendered: result.unrendered.length,
    },
  };
};
