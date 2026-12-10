import { createHash, randomBytes } from "node:crypto";
import { existsSync } from "node:fs";
import {
  copyFile,
  mkdir,
  readdir,
  rm,
  stat,
  writeFile,
} from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import type { ExecutionSnapshot } from "@qai/contracts";
import { PermanentJobError } from "@qai/worker-runtime";
import type { Workspace } from "./executor.js";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const MAX_FILES = 5_000;
const MAX_BYTES = 200_000_000;
const SAFE_PATH =
  /^[A-Za-z0-9_][A-Za-z0-9._@+-]*(\/[A-Za-z0-9_][A-Za-z0-9._@+-]*)*$/;

/** Root of the execution workspaces (QAI_EXECUTION_WORKSPACE, default a folder in the OS temp directory). */
export function workspaceRoot(): string {
  return (
    process.env["QAI_EXECUTION_WORKSPACE"] ??
    path.join(os.tmpdir(), "qai-executions")
  );
}

export async function createWorkspace(label: string): Promise<Workspace> {
  const safe = label.replace(/[^A-Za-z0-9-]/g, "").slice(0, 40);
  const root = path.join(
    workspaceRoot(),
    `${safe}-${randomBytes(4).toString("hex")}`,
  );
  const ws: Workspace = {
    root,
    repo: path.join(root, "repo"),
    qai: path.join(root, "qai"),
    auth: path.join(root, "auth"),
    out: path.join(root, "out"),
    tmp: path.join(root, "tmp"),
  };
  for (const dir of [ws.repo, ws.qai, ws.auth, ws.out, ws.tmp])
    await mkdir(dir, { recursive: true });
  // Stops Playwright's tsconfig lookup at the workspace (it walks up from the reporter; folders above are not readable).
  await writeFile(
    path.join(root, "tsconfig.json"),
    JSON.stringify({ compilerOptions: {} }),
    "utf8",
  );
  return ws;
}

export async function removeWorkspace(ws: Workspace): Promise<void> {
  await rm(ws.root, {
    recursive: true,
    force: true,
    maxRetries: 5,
    retryDelay: 200,
  });
}

/**
 * Default age after which a workspace is considered abandoned: longer than the longest allowed run (24 h), so a
 * workspace of a run still in progress on another worker sharing this folder is never removed.
 */
export const STALE_WORKSPACE_MS = 25 * 60 * 60 * 1000;

/**
 * Removes workspaces left behind by a crashed or killed worker (normal runs remove their own). Only direct
 * subfolders of the root older than {@link STALE_WORKSPACE_MS} are removed; returns how many.
 */
export async function sweepStaleWorkspaces(
  root: string = workspaceRoot(),
  maxAgeMs: number = STALE_WORKSPACE_MS,
  now: number = Date.now(),
): Promise<number> {
  if (!existsSync(root)) return 0;
  let removed = 0;
  for (const entry of await readdir(root, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const dir = path.join(root, entry.name);
    const info = await stat(dir);
    if (now - info.mtimeMs < maxAgeMs) continue;
    await rm(dir, {
      recursive: true,
      force: true,
      maxRetries: 5,
      retryDelay: 200,
    });
    removed++;
  }
  return removed;
}

/** Writes the published repository version after checking every path and hash (content-addressed snapshot). */
export async function writeSnapshot(
  ws: Workspace,
  snapshot: ExecutionSnapshot,
): Promise<number> {
  if (snapshot.files.length > MAX_FILES)
    throw new PermanentJobError(
      "SNAPSHOT_TOO_LARGE",
      "The repository has too many files",
    );
  let total = 0;
  for (const f of snapshot.files) {
    if (
      !SAFE_PATH.test(f.path) ||
      f.path.split("/").some((s) => s === "." || s === "..")
    )
      throw new PermanentJobError(
        "SNAPSHOT_INVALID",
        `Unsafe repository path ${f.path.slice(0, 200)}`,
      );
    const bytes = Buffer.from(f.content, "utf8");
    total += bytes.length;
    if (total > MAX_BYTES)
      throw new PermanentJobError(
        "SNAPSHOT_TOO_LARGE",
        "The repository is too large",
      );
    const sha = createHash("sha256").update(bytes).digest("hex");
    if (sha !== f.sha256)
      throw new PermanentJobError(
        "SNAPSHOT_HASH_MISMATCH",
        `${f.path} does not match its published hash`,
      );
    const target = path.join(ws.repo, ...f.path.split("/"));
    if (!target.startsWith(ws.repo + path.sep))
      throw new PermanentJobError(
        "SNAPSHOT_INVALID",
        `Unsafe repository path ${f.path}`,
      );
    await mkdir(path.dirname(target), { recursive: true });
    await writeFile(target, bytes);
  }
  return snapshot.files.length;
}

/** Copies the reporter and proxy (self-contained modules) and writes the browser preflight into qai/. */
export async function writeSupportFiles(ws: Workspace): Promise<void> {
  await copyFile(compiled("reporter.js"), path.join(ws.qai, "reporter.mjs"));
  await copyFile(compiled("proxy.js"), path.join(ws.qai, "proxy.mjs"));
  await writeFile(path.join(ws.qai, "preflight.mjs"), PREFLIGHT, "utf8");
}

/** A compiled module of this folder (dist/execution when the sources run under a TypeScript loader). */
function compiled(name: string): string {
  const here = path.join(HERE, name);
  if (existsSync(here)) return here;
  const dist = path.join(HERE, "..", "..", "dist", "execution", name);
  if (existsSync(dist)) return dist;
  throw new Error(
    `${name} is not built; run npm run build -w @qai/automation-engine`,
  );
}

/**
 * Launches every requested browser once and prints one JSON line per target: installed engines are verified, never
 * assumed. Runs through the executor, so it checks the browsers the tests will really use (host or container).
 */
const PREFLIGHT = `import { createRequire } from "node:module";
const require = createRequire(process.env.QAI_NODE_MODULES + "/playwright/package.json");
const { chromium, firefox, webkit } = require("playwright");
const targets = JSON.parse(process.env.QAI_TARGETS ?? "[]");
const types = { CHROMIUM: [chromium], CHROME: [chromium, "chrome"], EDGE: [chromium, "msedge"], FIREFOX: [firefox], WEBKIT: [webkit] };
const seen = new Map();
for (const t of targets) {
  let r = seen.get(t.engine);
  if (!r) {
    const [type, channel] = types[t.engine];
    try {
      const b = await type.launch({ headless: true, timeout: 60000, ...(channel ? { channel } : {}) });
      r = { available: true, version: b.version() };
      await b.close();
    } catch (e) {
      const text = String(e && e.message || e);
      r = { available: false, reason: /Executable doesn't exist|is not found|not installed|distribution/i.test(text)
        ? t.engine.toLowerCase() + " is not installed where the tests run"
        : text.split("\\n")[0].slice(0, 300) };
    }
    seen.set(t.engine, r);
  }
  process.stdout.write("@@qai " + JSON.stringify({ t: "browser", project: t.project, engine: t.engine, device: t.device, ...r }) + "\\n");
}
`;
