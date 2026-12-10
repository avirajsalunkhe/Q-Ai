import { createHash } from "node:crypto";

/** A test as discovered by Playwright (`--list`) through the Q-AI reporter. */
export interface ListedTest {
  /** SHA-256 of project, path and title path: stable across runs and shards. */
  key: string;
  project: string;
  /** Repository-relative spec path with forward slashes. */
  path: string;
  /** Describe titles and the test title. */
  titlePath: string[];
  line: number;
  tags: string[];
  caseId?: string;
}

export interface Selection {
  /** Case tags (@TC-n) to run; empty = every test of the listed files. */
  grep: string[];
  /** Case tags never run (blocked). */
  excludeGrep: string[];
  /** Case tags that run serially after the parallel phase, on shard 0 only. */
  serialGrep: string[];
  /** RERUN_FAILED: exact test keys to run. */
  rerunKeys: string[];
}

export interface Selected {
  parallel: ListedTest[];
  serial: ListedTest[];
  blocked: ListedTest[];
}

export type AttemptStatus =
  "PASSED" | "FAILED" | "SKIPPED" | "TIMED_OUT" | "INTERRUPTED";
export type Outcome = AttemptStatus | "FLAKY" | "NOT_RUN";

export function testKey(
  project: string,
  path: string,
  titlePath: string[],
): string {
  return createHash("sha256")
    .update(`${project}\n${path}\n${titlePath.join(" › ")}`, "utf8")
    .digest("hex");
}

function lowerTags(t: ListedTest): Set<string> {
  return new Set(t.tags.map((x) => x.toLowerCase()));
}

function anyTag(t: ListedTest, tags: Set<string>): boolean {
  for (const tag of lowerTags(t)) if (tags.has(tag)) return true;
  return false;
}

/** Applies the server-side selection to the discovered tests. Blocked tags win over everything. */
export function select(tests: ListedTest[], sel: Selection): Selected {
  const lower = (xs: string[]): Set<string> =>
    new Set(xs.map((x) => x.toLowerCase()));
  const grep = lower(sel.grep);
  const exclude = lower(sel.excludeGrep);
  const serial = lower(sel.serialGrep);
  const keys = new Set(sel.rerunKeys);
  const out: Selected = { parallel: [], serial: [], blocked: [] };
  for (const t of tests) {
    if (keys.size > 0 && !keys.has(t.key)) continue;
    if (keys.size === 0 && grep.size > 0 && !anyTag(t, grep)) continue;
    if (anyTag(t, exclude)) out.blocked.push(t);
    else if (anyTag(t, serial)) out.serial.push(t);
    else out.parallel.push(t);
  }
  return out;
}

export interface Unit {
  project: string;
  path: string;
  tests: ListedTest[];
  weight: number;
}

const DEFAULT_TEST_MS = 5_000;

/** Whole files per browser project: the unit a shard runs (fixtures and beforeAll stay together). */
export function units(
  tests: ListedTest[],
  durations: Record<string, number>,
): Unit[] {
  const by = new Map<string, Unit>();
  for (const t of tests) {
    const id = `${t.project}|${t.path}`;
    let u = by.get(id);
    if (!u) {
      u = { project: t.project, path: t.path, tests: [], weight: 0 };
      by.set(id, u);
    }
    u.tests.push(t);
  }
  for (const [id, u] of by) {
    const avg = durations[id];
    u.weight = u.tests.length * (avg && avg > 0 ? avg : DEFAULT_TEST_MS);
  }
  return [...by.values()].sort(
    (a, b) =>
      b.weight - a.weight ||
      a.project.localeCompare(b.project) ||
      a.path.localeCompare(b.path),
  );
}

/**
 * Longest-processing-time-first assignment of units to shards: deterministic (every shard computes the same
 * assignment from the same inputs and keeps only its own units).
 */
export function balance(all: Unit[], shards: number, shard: number): Unit[] {
  if (shards <= 1) return all;
  const load = new Array<number>(shards).fill(0);
  const mine: Unit[] = [];
  for (const u of all) {
    let target = 0;
    for (let i = 1; i < shards; i++) if (load[i]! < load[target]!) target = i;
    load[target]! += u.weight;
    if (target === shard) mine.push(u);
  }
  return mine;
}

/**
 * Splits a shard's units into waves of whole files. Between waves the worker checks cancellation and the failure
 * limit, so a graceful cancel never interrupts a running test: it only stops scheduling the next wave.
 */
export function waves(us: Unit[], filesPerWave: number): Unit[][] {
  const size = Math.max(1, filesPerWave);
  const out: Unit[][] = [];
  for (let i = 0; i < us.length; i += size) out.push(us.slice(i, i + size));
  return out;
}

/** A `--test-list` line: `[project] › path › describe › title` (one exact test). */
export function testListLine(t: ListedTest): string {
  return [`[${t.project}]`, t.path, ...t.titlePath].join(" › ");
}

/** True when the title path cannot be expressed in a test list (it contains the separator). */
export function unlistable(t: ListedTest): boolean {
  return t.titlePath.some((x) => x.includes(" › ") || /[\r\n]/.test(x));
}

/** Playwright's attempt status -> contract AttemptStatus. */
export function attemptStatus(status: string): AttemptStatus {
  switch (status) {
    case "passed":
      return "PASSED";
    case "skipped":
      return "SKIPPED";
    case "timedOut":
      return "TIMED_OUT";
    case "interrupted":
      return "INTERRUPTED";
    default:
      return "FAILED";
  }
}

/**
 * Final outcome of a test from Playwright's verdict and its last attempt. Retries never change the attempt list; a
 * test that failed and then passed is FLAKY (distinct from PASSED).
 */
export function finalOutcome(
  verdict: "expected" | "unexpected" | "flaky" | "skipped",
  last: AttemptStatus,
): Outcome {
  if (verdict === "flaky") return "FLAKY";
  if (verdict === "skipped") return "SKIPPED";
  if (verdict === "expected") return last === "SKIPPED" ? "SKIPPED" : "PASSED";
  if (last === "PASSED") return "FAILED"; // passed although expected to fail (test.fail)
  return last;
}
