#!/usr/bin/env node
// Collects the evidence of one verification run (scripts/verify.ps1 -Evidence) into docs/verification/test-results.json:
// every executed test case from the backend surefire/failsafe reports and the vitest JUnit reports, the smoke checks,
// the command gates with exit codes, and the code fingerprint at the start and the end of the run.
// Usage: node scripts/verification/collect.mjs <start|finish>
import {
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  codeState,
  git,
  NODE_WORKSPACES,
  parseJUnit,
  RESULTS_FILE,
  ROOT,
  RUN_DIR,
  sanitize,
} from "./lib.mjs";

const mode = process.argv[2];
const START_FILE = path.join(RUN_DIR, "start.json");

if (mode === "start") {
  mkdirSync(RUN_DIR, { recursive: true });
  writeFileSync(
    START_FILE,
    JSON.stringify(
      {
        startedAt: new Date().toISOString(),
        commit: git("rev-parse", "HEAD"),
        codeState: codeState(),
      },
      null,
      2,
    ),
  );
  console.log("verification run started; code fingerprint recorded");
  process.exit(0);
}
if (mode !== "finish") {
  console.error("usage: collect.mjs <start|finish>");
  process.exit(2);
}
if (!existsSync(START_FILE)) {
  console.error(
    "no run in progress: collect.mjs start was not called (evidence refused)",
  );
  process.exit(1);
}

const start = JSON.parse(readFileSync(START_FILE, "utf8"));
const suites = {};
const problems = [];

function addSuite(key, kind, file, cases) {
  const s = (suites[key] ??= {
    kind,
    file,
    tests: 0,
    passed: 0,
    failed: 0,
    skipped: 0,
    cases: [],
  });
  for (const c of cases) {
    s.tests++;
    if (c.status === "passed") s.passed++;
    else if (c.status === "skipped") s.skipped++;
    else s.failed++;
    s.cases.push({ name: c.name, status: c.status });
  }
}

// Backend: unit (surefire) and integration (failsafe) reports.
for (const dir of ["surefire-reports", "failsafe-reports"]) {
  const abs = path.join(ROOT, "backend", "target", dir);
  if (!existsSync(abs)) {
    problems.push(`backend/target/${dir} missing`);
    continue;
  }
  for (const f of readdirSync(abs).filter((n) => /^TEST-.*\.xml$/.test(n))) {
    const cases = parseJUnit(readFileSync(path.join(abs, f), "utf8"));
    const byClass = new Map();
    for (const c of cases)
      byClass.set(c.classname, [...(byClass.get(c.classname) ?? []), c]);
    for (const [cls, list] of byClass) {
      const simple = cls.split(".").pop();
      addSuite(
        `backend:${simple}`,
        dir === "surefire-reports" ? "unit" : "integration",
        `backend/target/${dir}/${f}`,
        list,
      );
    }
  }
}

// Node workspaces: vitest JUnit reports (one per workspace, test files as classnames).
for (const ws of NODE_WORKSPACES) {
  const file = path.join(ROOT, ws, "test-results", "junit.xml");
  if (!existsSync(file)) {
    problems.push(`${ws}/test-results/junit.xml missing`);
    continue;
  }
  const cases = parseJUnit(readFileSync(file, "utf8"));
  const byFile = new Map();
  for (const c of cases)
    byFile.set(c.classname, [...(byFile.get(c.classname) ?? []), c]);
  for (const [cls, list] of byFile) {
    const rel = cls.replaceAll("\\", "/");
    addSuite(
      `node:${ws.split("/").pop()}/${rel}`,
      "node",
      `${ws}/${rel}`,
      list,
    );
  }
}

// Smoke test checks (scripts/smoke-test.mjs with QAI_SMOKE_RESULTS).
const smokeFile = path.join(RUN_DIR, "smoke.json");
if (existsSync(smokeFile)) {
  const smoke = JSON.parse(readFileSync(smokeFile, "utf8"));
  addSuite(
    "smoke",
    "runtime",
    "scripts/smoke-test.mjs",
    smoke.results.map((r) => ({
      name: r.name,
      status: r.ok ? "passed" : "failed",
    })),
  );
  const failures = smoke.results
    .filter((r) => !r.ok)
    .map((r) => ({ name: r.name, error: sanitize(r.error ?? "") }));
  if (failures.length) suites.smoke.failures = failures;
} else
  problems.push(
    "smoke results missing (run verify.ps1 -Evidence with the stack running)",
  );

const gatesFile = path.join(RUN_DIR, "gates.json");
const commands = existsSync(gatesFile)
  ? JSON.parse(readFileSync(gatesFile, "utf8").replace(/^﻿/, "")) // PowerShell 5.1 writes a BOM
  : [];
if (!commands.length) problems.push("command gate results missing");

const end = codeState();
const totals = Object.values(suites).reduce(
  (t, s) => ({
    tests: t.tests + s.tests,
    passed: t.passed + s.passed,
    failed: t.failed + s.failed,
    skipped: t.skipped + s.skipped,
  }),
  { tests: 0, passed: 0, failed: 0, skipped: 0 },
);
const out = {
  schema: 1,
  startedAt: start.startedAt,
  finishedAt: new Date().toISOString(),
  commit: start.commit,
  codeStateAtStart: start.codeState,
  codeState: end,
  codeChangedDuringRun: start.codeState.sha256 !== end.sha256,
  environment: {
    platform: `${os.type()} ${os.release()}`,
    node: process.versions.node,
  },
  commands,
  problems,
  totals,
  suites: Object.fromEntries(
    Object.entries(suites).sort(([a], [b]) => a.localeCompare(b)),
  ),
};
writeFileSync(RESULTS_FILE, `${JSON.stringify(out, null, 1)}\n`);
console.log(
  `evidence: ${totals.tests} test cases (${totals.passed} passed, ${totals.failed} failed, ${totals.skipped} skipped) in ` +
    `${Object.keys(suites).length} suites; ${problems.length} problem(s)` +
    (out.codeChangedDuringRun
      ? "; CODE CHANGED DURING THE RUN (evidence invalid)"
      : ""),
);
for (const p of problems) console.log(`  problem: ${p}`);
process.exit(problems.length || out.codeChangedDuringRun ? 1 : 0);
