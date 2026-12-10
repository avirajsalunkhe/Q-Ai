/**
 * Q-AI execution reporter. Playwright loads it from the run workspace (copied there as `.qai/reporter.mjs`, so it may
 * import nothing but Node built-ins) and it writes one JSON event per line to stdout, prefixed with `@@qai `. The
 * worker turns these lines into live events and results; the blob reporter runs next to it for the merged reports.
 */
import { createHash } from "node:crypto";
import path from "node:path";
import type {
  FullConfig,
  FullResult,
  Reporter,
  Suite,
  TestCase,
  TestError,
  TestResult,
  TestStep,
} from "@playwright/test/reporter";

export const MARKER = "@@qai ";
const MAX_STEPS_PER_ATTEMPT = 60;

interface Described {
  key: string;
  project: string;
  path: string;
  titlePath: string[];
  line: number;
  tags: string[];
  caseId?: string;
}

export default class QaiReporter implements Reporter {
  private root = "";
  private readonly described = new Map<TestCase, Described>();
  private readonly steps = new Map<string, number>();

  printsToStdio(): boolean {
    return true;
  }

  onBegin(config: FullConfig, suite: Suite): void {
    this.root = config.rootDir;
    const tests = suite.allTests();
    for (const t of tests) this.emit({ t: "test", ...this.describe(t) });
    this.emit({ t: "begin", total: tests.length });
  }

  onTestBegin(test: TestCase, result: TestResult): void {
    this.emit({
      t: "start",
      key: this.describe(test).key,
      retry: result.retry,
      worker: result.workerIndex,
    });
  }

  onStepEnd(test: TestCase, result: TestResult, step: TestStep): void {
    if (step.category !== "test.step" && step.category !== "expect") return;
    const id = `${this.describe(test).key}:${result.retry}`;
    const n = (this.steps.get(id) ?? 0) + 1;
    this.steps.set(id, n);
    if (n > MAX_STEPS_PER_ATTEMPT) return;
    this.emit({
      t: "step",
      key: this.describe(test).key,
      retry: result.retry,
      category: step.category === "expect" ? "assertion" : "step",
      title: step.title.slice(0, 300),
      durationMs: Math.max(0, Math.round(step.duration)),
      ...(step.error ? { error: firstLine(step.error.message) } : {}),
    });
  }

  onTestEnd(test: TestCase, result: TestResult): void {
    const verdict = test.outcome();
    const final =
      verdict !== "unexpected" ||
      result.retry >= test.retries ||
      result.status === "interrupted" ||
      result.status === "skipped";
    const error = result.errors[0] ?? result.error;
    this.emit({
      t: "end",
      key: this.describe(test).key,
      retry: result.retry,
      status: result.status,
      durationMs: Math.max(0, Math.round(result.duration)),
      startedAt: result.startTime.toISOString(),
      verdict,
      final,
      ...(error ? { error: this.error(error) } : {}),
      attachments: result.attachments
        .filter((a) => typeof a.path === "string")
        .map((a) => ({
          name: a.name,
          contentType: a.contentType,
          path: a.path,
        })),
    });
  }

  onError(error: TestError): void {
    this.emit({ t: "error", error: this.error(error) });
  }

  onEnd(result: FullResult): void {
    this.emit({
      t: "done",
      status: result.status,
      durationMs: Math.max(0, Math.round(result.duration)),
    });
  }

  private describe(t: TestCase): Described {
    let d = this.described.get(t);
    if (d) return d;
    const project = t.parent.project()?.name ?? "";
    const rel = path
      .relative(this.root, t.location.file)
      .split(path.sep)
      .join("/");
    // titlePath(): ["", project, file, ...describes, title]
    const titlePath = t.titlePath().slice(3);
    const caseId = t.annotations.find(
      (a) => a.type === "testCaseId",
    )?.description;
    d = {
      key: createHash("sha256")
        .update(`${project}\n${rel}\n${titlePath.join(" › ")}`, "utf8")
        .digest("hex"),
      project,
      path: rel,
      titlePath,
      line: t.location.line,
      tags: t.tags,
      ...(caseId ? { caseId } : {}),
    };
    this.described.set(t, d);
    return d;
  }

  private error(e: TestError): Record<string, string> {
    const out: Record<string, string> = {
      message: (e.message ?? e.value ?? "Error").slice(0, 4000),
    };
    if (e.stack) out["stack"] = e.stack.slice(0, 8000);
    if (e.location) {
      const rel = path
        .relative(this.root, e.location.file)
        .split(path.sep)
        .join("/");
      out["location"] = `${rel}:${e.location.line}:${e.location.column}`;
    }
    return out;
  }

  private emit(event: Record<string, unknown>): void {
    process.stdout.write(MARKER + JSON.stringify(event) + "\n");
  }
}

function firstLine(s: string | undefined): string {
  return (s ?? "").split("\n")[0]!.slice(0, 300);
}
