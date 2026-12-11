#!/usr/bin/env node
// Phase completion gate (docs/verification/README.md). Fails closed: exit 0 only when every mandatory requirement of
// the selected phases is VERIFIED by evidence that exists, passed, was produced from the current code, and no
// completion condition is violated. Anything missing or unreadable is a failure, never a pass.
// Usage: node scripts/verification/gate.mjs [--phase N]... [--render]
//   --render also regenerates REQUIREMENT_TRACEABILITY.md, TEST_RESULTS.md, phase-N/README.md and the gate summary in
//   VERIFICATION_REPORT.md from the manifest and the recorded evidence (the exit code is unaffected).
import {
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  statSync,
  writeFileSync,
} from "node:fs";
import path from "node:path";
import { codeState, MANIFEST_FILE, RESULTS_FILE, ROOT } from "./lib.mjs";

const STATUSES = [
  "NOT_STARTED",
  "IN_PROGRESS",
  "IMPLEMENTED",
  "VERIFIED",
  "FAILED",
  "BLOCKED",
];
const REQUIRED_DOCS = [
  "docs/IMPLEMENTATION_STATUS.md",
  "docs/PHASE_HANDOFF.md",
  "docs/REQUIREMENT_TRACEABILITY.md",
  "docs/VERIFICATION_REPORT.md",
  "docs/KNOWN_ISSUES.md",
  "docs/TEST_RESULTS.md",
  "docs/DECISIONS.md",
];
/** Production sources: placeholder markers here fail the gate (tests and fixtures may use them). */
const PRODUCTION_DIRS = [
  "backend/src/main",
  "ai-engine/src",
  "automation-engine/src",
  "frontend/src",
  "packages/worker-runtime/src",
  "packages/contracts/schemas",
];
const PLACEHOLDER =
  /\b(TODO|FIXME|XXX|HACK)\b|not implemented yet|lorem ipsum/i;

const args = process.argv.slice(2);
const render = args.includes("--render");
const phases = args.flatMap((a, i) =>
  a === "--phase" ? [Number(args[i + 1])] : [],
);
if (phases.some((p) => !Number.isInteger(p) || p < 1 || p > 10)) {
  console.error("--phase takes a number from 1 to 10");
  process.exit(2);
}

const failures = [];
const byPhase = {};
const fail = (area, message) => failures.push({ area, message });

function readJson(file, label) {
  if (!existsSync(file)) {
    fail("evidence", `${label} missing: ${path.relative(ROOT, file)}`);
    return undefined;
  }
  try {
    return JSON.parse(readFileSync(file, "utf8").replace(/^\uFEFF/, ""));
  } catch (error) {
    fail("evidence", `${label} unreadable: ${error.message}`);
    return undefined;
  }
}

const manifest = readJson(MANIFEST_FILE, "manifest");
const results = readJson(RESULTS_FILE, "test results");
if (!manifest) {
  report();
  process.exit(1);
}

// ---- manifest shape -------------------------------------------------------------------------------------------
const requirements = Array.isArray(manifest.requirements)
  ? manifest.requirements
  : [];
if (!requirements.length) fail("manifest", "no requirements");
const ids = new Set();
for (const r of requirements) {
  const where = r.id ?? "(no id)";
  if (!/^P(0[1-9]|10)-R\d{3}$/.test(r.id ?? ""))
    fail("manifest", `${where}: id must look like P01-R001`);
  if (ids.has(r.id)) fail("manifest", `${where}: duplicate id`);
  ids.add(r.id);
  if (!Number.isInteger(r.phase) || Number(r.id?.slice(1, 3)) !== r.phase)
    fail("manifest", `${where}: phase does not match id`);
  if (!STATUSES.includes(r.status))
    fail("manifest", `${where}: status ${r.status} not allowed`);
  if (typeof r.requirement !== "string" || r.requirement.length < 5)
    fail("manifest", `${where}: requirement text missing`);
  if (typeof r.mandatory !== "boolean")
    fail("manifest", `${where}: mandatory must be true or false`);
  if (r.mandatory === false && !r.notMandatoryBecause)
    fail(
      "manifest",
      `${where}: optional requirement needs notMandatoryBecause`,
    );
  for (const k of [
    "files",
    "endpoints",
    "tables",
    "tests",
    "runtime",
    "issues",
  ])
    if (r[k] !== undefined && !Array.isArray(r[k]))
      fail("manifest", `${where}: ${k} must be a list`);
  for (const f of r.files ?? [])
    if (!existsSync(path.join(ROOT, f)))
      fail("manifest", `${where}: file ${f} does not exist`);
}
const selected = requirements.filter(
  (r) => !phases.length || phases.includes(r.phase),
);

// ---- evidence binding --------------------------------------------------------------------------------------------
const now = codeState();
if (results) {
  if (results.schema !== 1) fail("evidence", "test results: unknown schema");
  if (results.codeChangedDuringRun)
    fail(
      "evidence",
      "code changed while the tests ran: the run is not evidence",
    );
  if (results.codeState?.sha256 !== now.sha256)
    fail(
      "evidence",
      "code changed after the recorded run (fingerprint mismatch): rerun scripts/verify.ps1 -Evidence",
    );
  for (const p of results.problems ?? [])
    fail("evidence", `recorded run problem: ${p}`);
  for (const c of results.commands ?? [])
    if (c.result !== "PASS") fail("tests", `command gate failed: ${c.name}`);
  if (!(results.commands ?? []).length)
    fail("evidence", "no command gates recorded");
  const authorized = new Map(
    (manifest.authorizedSkips ?? []).map((s) => [s.test, s]),
  );
  for (const s of manifest.authorizedSkips ?? [])
    if (!s.reason || !s.requirement)
      fail(
        "manifest",
        `authorized skip ${s.test}: reason and requirement are required`,
      );
  for (const [key, suite] of Object.entries(results.suites ?? {})) {
    for (const c of suite.cases) {
      if (c.status === "failed" || c.status === "error")
        fail("tests", `${key} › ${c.name}: ${c.status}`);
      if (c.status === "skipped" && !authorized.has(`${key}#${c.name}`))
        fail("tests", `${key} › ${c.name}: skipped without authorization`);
    }
  }
}

/** Resolves a test reference: backend:Class[#method], node:workspace/file[#name part], smoke[#check name]. */
function resolve(ref) {
  if (!results) return { ok: false, why: "no recorded run" };
  const [suiteKey, casePart] = ref.split("#", 2);
  const suite = results.suites?.[suiteKey];
  if (!suite) return { ok: false, why: "not executed in the recorded run" };
  const cases = casePart
    ? suite.cases.filter(
        (c) => c.name === casePart || c.name.includes(casePart),
      )
    : suite.cases;
  if (!cases.length)
    return { ok: false, why: `no test case matching "${casePart}"` };
  const bad = cases.filter((c) => c.status !== "passed");
  if (bad.length)
    return {
      ok: false,
      why: `${bad.length} of ${cases.length} cases not passed`,
    };
  return { ok: true, cases: cases.length };
}

function runtimeEvidence(rel) {
  const file = path.join(ROOT, "docs", "verification", rel);
  if (!existsSync(file)) return { ok: false, why: "file missing" };
  const text = readFileSync(file, "utf8");
  if (!/^RESULT: PASS\s*$/m.test(text))
    return { ok: false, why: "does not record RESULT: PASS" };
  if (!/^Recorded: \d{4}-\d{2}-\d{2}/m.test(text))
    return { ok: false, why: "no Recorded: date" };
  return { ok: true };
}

// ---- requirements ------------------------------------------------------------------------------------------------
for (const r of selected) {
  const refs = r.tests ?? [];
  const runtime = r.runtime ?? [];
  r._evidence = [];
  if (r.status === "VERIFIED") {
    if (!refs.length && !runtime.length)
      fail("requirements", `${r.id}: VERIFIED without any evidence`);
    for (const ref of refs) {
      const v = resolve(ref);
      r._evidence.push({ ref, ...v });
      if (!v.ok) fail("requirements", `${r.id}: evidence ${ref}: ${v.why}`);
    }
    for (const rel of runtime) {
      const v = runtimeEvidence(rel);
      r._evidence.push({ ref: `runtime:${rel}`, ...v });
      if (!v.ok)
        fail("requirements", `${r.id}: runtime evidence ${rel}: ${v.why}`);
    }
  } else if (r.mandatory) {
    fail(
      "requirements",
      `${r.id} (phase ${r.phase}) is ${r.status}: ${r.requirement.slice(0, 110)}`,
    );
  }
}

// ---- placeholders in production code -----------------------------------------------------------------------------
function walk(dir, out) {
  if (!existsSync(dir)) return out;
  for (const name of readdirSync(dir)) {
    const abs = path.join(dir, name);
    if (statSync(abs).isDirectory()) {
      if (name !== "node_modules" && name !== "generated") walk(abs, out);
    } else if (/\.(java|ts|tsx|mjs|js|json|sql|yml|yaml)$/.test(name))
      out.push(abs);
  }
  return out;
}
for (const d of PRODUCTION_DIRS) {
  for (const f of walk(path.join(ROOT, d), [])) {
    readFileSync(f, "utf8")
      .split(/\r?\n/)
      .forEach((line, i) => {
        if (PLACEHOLDER.test(line))
          fail(
            "placeholders",
            `${path.relative(ROOT, f)}:${i + 1}: ${line.trim().slice(0, 100)}`,
          );
      });
  }
}

// ---- documentation -----------------------------------------------------------------------------------------------
for (const d of REQUIRED_DOCS) {
  const abs = path.join(ROOT, d);
  if (!existsSync(abs) || statSync(abs).size < 200)
    fail("docs", `${d} missing or empty`);
}
for (const p of phases.length ? phases : [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]) {
  if (
    !existsSync(
      path.join(ROOT, "docs", "verification", `phase-${p}`, "README.md"),
    )
  )
    fail("docs", `docs/verification/phase-${p}/README.md missing`);
}

// ---- outcome -----------------------------------------------------------------------------------------------------
for (const r of requirements) {
  const s = (byPhase[r.phase] ??= {
    total: 0,
    mandatory: 0,
    ...Object.fromEntries(STATUSES.map((k) => [k, 0])),
  });
  s.total++;
  if (r.mandatory) s.mandatory++;
  s[r.status]++;
}
const phaseFails = (p) =>
  failures.some(
    (f) =>
      f.area !== "requirements" ||
      f.message.includes(`(phase ${p})`) ||
      f.message.startsWith(`P${String(p).padStart(2, "0")}-`),
  );

if (render) renderDocs();
report();
process.exit(failures.length ? 1 : 0);

function report() {
  const scope = phases.length ? `phase ${phases.join(", ")}` : "all phases";
  console.log(`Q-AI phase gate (${scope})`);
  for (const [p, s] of Object.entries(byPhase)) {
    if (phases.length && !phases.includes(Number(p))) continue;
    console.log(
      `  phase ${p}: ${s.total} requirements (${s.mandatory} mandatory): ${s.VERIFIED} verified, ${s.IMPLEMENTED} implemented, ` +
        `${s.BLOCKED} blocked, ${s.FAILED} failed, ${s.NOT_STARTED + s.IN_PROGRESS} not done -> ${phaseFails(Number(p)) ? "NOT VERIFIED" : "VERIFIED"}`,
    );
  }
  const areas = [...new Set(failures.map((f) => f.area))];
  for (const a of areas) {
    const list = failures.filter((f) => f.area === a);
    console.log(`  FAIL ${a} (${list.length})`);
    for (const f of list.slice(0, 40)) console.log(`    - ${f.message}`);
    if (list.length > 40) console.log(`    ... ${list.length - 40} more`);
  }
  console.log(
    failures.length
      ? `GATE: FAILED (${failures.length} condition(s))`
      : "GATE: PASSED",
  );
}

function cell(s) {
  return String(s ?? "")
    .replaceAll("|", "\\|")
    .replaceAll("\n", " ");
}

function renderDocs() {
  const stamp = results
    ? `${results.finishedAt} (commit ${String(results.commit).slice(0, 7)})`
    : "no recorded run";
  const lines = [
    "# Requirement traceability",
    "",
    "Generated by `node scripts/verification/gate.mjs --render` from `docs/verification/manifest.json` and the recorded",
    `run in \`docs/verification/test-results.json\` (${stamp}). Do not edit by hand.`,
    "",
    "Statuses: NOT_STARTED, IN_PROGRESS, IMPLEMENTED (built, not proven), VERIFIED (proven by the evidence listed),",
    "FAILED, BLOCKED. Only VERIFIED counts toward phase completion. Evidence column: ✓ resolved and passed in the recorded",
    "run, ✗ not resolved (reason given).",
    "",
  ];
  for (let p = 1; p <= 10; p++) {
    const list = requirements.filter((r) => r.phase === p);
    if (!list.length) continue;
    const s = byPhase[p];
    lines.push(`## Phase ${p}: ${manifest.phases?.[p] ?? ""}`, "");
    lines.push(
      `${s.total} requirements (${s.mandatory} mandatory): ${s.VERIFIED} VERIFIED, ${s.IMPLEMENTED} IMPLEMENTED, ${s.BLOCKED} BLOCKED, ` +
        `${s.FAILED} FAILED, ${s.NOT_STARTED} NOT_STARTED, ${s.IN_PROGRESS} IN_PROGRESS.`,
      "",
    );
    lines.push(
      "| ID | Requirement | Status | Implementation | API / tables | Evidence | Outstanding |",
      "|---|---|---|---|---|---|---|",
    );
    for (const r of list) {
      const ev = r._evidence?.length
        ? r._evidence
            .map(
              (e) =>
                `${e.ok ? "✓" : "✗"} \`${e.ref}\`${e.ok ? "" : ` (${e.why})`}`,
            )
            .join("<br>")
        : [...(r.tests ?? []), ...(r.runtime ?? []).map((x) => `runtime:${x}`)]
            .map((x) => `\`${x}\``)
            .join("<br>");
      lines.push(
        `| ${r.id} | ${cell(r.requirement)}${r.mandatory ? "" : " *(optional)*"} | ${r.status} | ${(r.files ?? []).map((f) => `\`${f}\``).join("<br>")} | ` +
          `${[...(r.endpoints ?? []), ...(r.tables ?? []).map((t) => `table \`${t}\``)].map(cell).join("<br>")} | ${ev} | ${cell((r.issues ?? []).join("; "))} |`,
      );
    }
    lines.push("");
  }
  writeFileSync(
    path.join(ROOT, "docs", "REQUIREMENT_TRACEABILITY.md"),
    lines.join("\n"),
  );

  if (results) {
    const t = [
      "# Test results",
      "",
      "Generated by `node scripts/verification/gate.mjs --render` from `docs/verification/test-results.json`, written by",
      "`scripts/verify.ps1 -Evidence`. Every number below comes from the JUnit reports of that run. Do not edit by hand.",
      "",
      `Run: ${results.startedAt} → ${results.finishedAt}, commit \`${String(results.commit).slice(0, 7)}\`` +
        `${results.codeState?.sha256 === now.sha256 ? "" : " (**stale: the code changed since this run**)"}, ` +
        `${results.environment?.platform}, Node ${results.environment?.node}.`,
      "",
      `Totals: **${results.totals.tests}** test cases, ${results.totals.passed} passed, ${results.totals.failed} failed, ${results.totals.skipped} skipped.`,
      "",
      "## Commands",
      "",
      "| Command | Result | Seconds |",
      "|---|---|---|",
      ...(results.commands ?? []).map(
        (c) => `| ${cell(c.name)} | ${c.result} | ${c.seconds} |`,
      ),
      "",
      "## Suites",
      "",
      "| Suite | Kind | Tests | Passed | Failed | Skipped |",
      "|---|---|---|---|---|---|",
      ...Object.entries(results.suites).map(
        ([k, s]) =>
          `| \`${k}\` | ${s.kind} | ${s.tests} | ${s.passed} | ${s.failed} | ${s.skipped} |`,
      ),
      "",
    ];
    const notPassed = Object.entries(results.suites).flatMap(([k, s]) =>
      s.cases
        .filter((c) => c.status !== "passed")
        .map((c) => `| \`${k}\` | ${cell(c.name)} | ${c.status} |`),
    );
    if (notPassed.length)
      t.push(
        "## Not passed",
        "",
        "| Suite | Case | Status |",
        "|---|---|---|",
        ...notPassed,
        "",
      );
    writeFileSync(path.join(ROOT, "docs", "TEST_RESULTS.md"), t.join("\n"));
  }

  for (let p = 1; p <= 10; p++) {
    const list = requirements.filter((r) => r.phase === p);
    const dir = path.join(ROOT, "docs", "verification", `phase-${p}`);
    mkdirSync(dir, { recursive: true });
    const s = byPhase[p] ?? { total: 0 };
    const open = list.filter((r) => r.status !== "VERIFIED");
    const runtimeFiles = existsSync(path.join(dir, "runtime"))
      ? readdirSync(path.join(dir, "runtime"))
      : [];
    writeFileSync(
      path.join(dir, "README.md"),
      [
        `# Phase ${p} verification: ${manifest.phases?.[p] ?? ""}`,
        "",
        "Generated by `node scripts/verification/gate.mjs --render`. Do not edit by hand.",
        "",
        `Requirement source: ${manifest.sources?.[p] ?? "unknown"}`,
        "",
        `Gate: **${phaseFails(p) ? "NOT VERIFIED" : "VERIFIED"}**. ${s.total} requirements: ${s.VERIFIED ?? 0} VERIFIED, ` +
          `${s.IMPLEMENTED ?? 0} IMPLEMENTED, ${s.BLOCKED ?? 0} BLOCKED, ${s.FAILED ?? 0} FAILED, ${(s.NOT_STARTED ?? 0) + (s.IN_PROGRESS ?? 0)} not done.`,
        "",
        "Full traceability: [REQUIREMENT_TRACEABILITY.md](../../REQUIREMENT_TRACEABILITY.md#phase-" +
          p +
          ")",
        "Test evidence: [TEST_RESULTS.md](../../TEST_RESULTS.md)",
        "",
        "## Not verified",
        "",
        ...(open.length
          ? open.map(
              (r) =>
                `* **${r.id}** ${r.status}${r.mandatory ? "" : " (optional)"}: ${r.requirement}${r.issues?.length ? ` — ${r.issues.join("; ")}` : ""}`,
            )
          : ["None."]),
        "",
        "## Runtime evidence records",
        "",
        ...(runtimeFiles.length
          ? runtimeFiles.map((f) => `* [runtime/${f}](runtime/${f})`)
          : ["None in this folder."]),
        "",
      ].join("\n"),
    );
  }

  const reportFile = path.join(ROOT, "docs", "VERIFICATION_REPORT.md");
  if (existsSync(reportFile)) {
    const text = readFileSync(reportFile, "utf8");
    const a = "<!-- gate:summary -->";
    const b = "<!-- /gate:summary -->";
    if (text.includes(a) && text.includes(b)) {
      const summary = [
        a,
        "",
        "| Phase | Requirements | Mandatory | Verified | Implemented | Blocked | Failed | Not done | Gate |",
        "|---|---|---|---|---|---|---|---|---|",
        ...Object.entries(byPhase).map(
          ([p, s]) =>
            `| ${p} | ${s.total} | ${s.mandatory} | ${s.VERIFIED} | ${s.IMPLEMENTED} | ${s.BLOCKED} | ${s.FAILED} | ${s.NOT_STARTED + s.IN_PROGRESS} | ${phaseFails(Number(p)) ? "NOT VERIFIED" : "VERIFIED"} |`,
        ),
        "",
        `Gate conditions failing: ${failures.length} (${[...new Set(failures.map((f) => f.area))].join(", ") || "none"}). Evidence run: ${stamp}.`,
        "",
        b,
      ].join("\n");
      writeFileSync(
        reportFile,
        text.slice(0, text.indexOf(a)) +
          summary +
          text.slice(text.indexOf(b) + b.length),
      );
    }
  }
}
