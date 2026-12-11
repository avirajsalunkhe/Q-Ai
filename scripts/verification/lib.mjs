// Shared helpers of the verification collector and the phase gate. No dependencies beyond Node.
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const ROOT = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  "..",
  "..",
);
export const RUN_DIR = path.join(ROOT, "test-results", "verification");
export const RESULTS_FILE = path.join(
  ROOT,
  "docs",
  "verification",
  "test-results.json",
);
export const MANIFEST_FILE = path.join(
  ROOT,
  "docs",
  "verification",
  "manifest.json",
);

/** Node workspaces whose vitest runs write test-results/junit.xml. */
export const NODE_WORKSPACES = [
  "packages/contracts",
  "packages/worker-runtime",
  "ai-engine",
  "automation-engine",
  "frontend",
];

export function git(...args) {
  return execFileSync("git", args, {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
  }).trim();
}

/**
 * Fingerprint of the code under test: every tracked or untracked, non-ignored file outside docs/ (documentation and
 * the evidence itself may change without invalidating test results). Any code change makes recorded evidence stale.
 */
export function codeState() {
  const files = git("ls-files", "-co", "--exclude-standard", "-z")
    .split("\0")
    .filter((f) => f && !f.startsWith("docs/"))
    .sort();
  const h = createHash("sha256");
  for (const f of files) {
    let content;
    try {
      content = readFileSync(path.join(ROOT, f));
    } catch (error) {
      // A listed path that cannot be read (deleted after listing) still changes the fingerprint.
      content = Buffer.from(`unreadable:${error.code ?? "unknown"}`);
    }
    h.update(f)
      .update("\0")
      .update(createHash("sha256").update(content).digest())
      .update("\n");
  }
  return { sha256: h.digest("hex"), files: files.length };
}

const ENTITIES = {
  "&lt;": "<",
  "&gt;": ">",
  "&quot;": '"',
  "&apos;": "'",
  "&amp;": "&",
};
function unescapeXml(s) {
  return s
    .replace(/&(lt|gt|quot|apos|amp);/g, (m) => ENTITIES[m])
    .replace(/&#(\d+);/g, (_, d) => String.fromCodePoint(Number(d)));
}

function attrs(s) {
  const out = {};
  for (const m of s.matchAll(/([\w:.-]+)="([^"]*)"/g))
    out[m[1]] = unescapeXml(m[2]);
  return out;
}

/** Test cases of a JUnit XML report (surefire, failsafe and vitest all use this shape). */
export function parseJUnit(xml) {
  const cases = [];
  for (const m of xml.matchAll(
    /<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g,
  )) {
    const a = attrs(m[1]);
    const body = m[2] ?? "";
    let status = "passed";
    if (/<error\b/.test(body)) status = "error";
    else if (/<failure\b/.test(body)) status = "failed";
    else if (/<skipped\b/.test(body)) status = "skipped";
    cases.push({
      classname: a.classname ?? "",
      name: a.name ?? "",
      status,
      time: Number(a.time ?? 0),
    });
  }
  return cases;
}

/** Secrets never enter evidence: values of known secret keys and bearer tokens are redacted. */
export function sanitize(text) {
  let out = String(text);
  const env = process.env;
  for (const [k, v] of Object.entries(env)) {
    if (v && v.length >= 8 && /PASSWORD|SECRET|TOKEN|KEY|CREDENTIAL/i.test(k))
      out = out.split(v).join(`[${k}]`);
  }
  return out
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]{12,}/g, "$1[redacted]")
    .replace(/(eyJ[A-Za-z0-9_-]{8,}\.)[A-Za-z0-9._-]+/g, "$1[redacted]");
}
