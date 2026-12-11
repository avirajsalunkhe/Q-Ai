import { readdir, readFile, stat, writeFile } from "node:fs/promises";
import path from "node:path";
import {
  PermanentJobError,
  type HandlerResult,
  type JobHandler,
} from "@qai/worker-runtime";
import { ExecutionClient } from "./client.js";
import { sanitize } from "./run.js";
import { LocalProcessExecutor } from "./executor.js";
import { createWorkspace, removeWorkspace } from "./workspace.js";

const MAX_REPORT_FILES = 3_000;

const TYPES: Record<string, string> = {
  ".html": "text/html",
  ".js": "text/javascript",
  ".css": "text/css",
  ".json": "application/json",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpeg": "image/jpeg",
  ".jpg": "image/jpeg",
  ".webm": "video/webm",
  ".zip": "application/zip",
  ".xml": "application/xml",
  ".ttf": "font/ttf",
  ".woff2": "font/woff2",
};

async function walk(dir: string, prefix = ""): Promise<string[]> {
  const out: string[] = [];
  for (const e of await readdir(dir, { withFileTypes: true })) {
    const rel = prefix ? `${prefix}/${e.name}` : e.name;
    if (e.isDirectory()) out.push(...(await walk(path.join(dir, e.name), rel)));
    else if (e.isFile()) out.push(rel);
  }
  return out;
}

/**
 * execution.report: merges the shards' blob reports (Playwright merge-reports) into one HTML, JSON and JUnit report
 * of the run and stores them as run artifacts. Merging reads report data only; no test code runs.
 */
export function executionReportHandler(): JobHandler {
  return async (ctx): Promise<HandlerResult> => {
    const { job } = ctx;
    if (!job.projectId)
      throw new PermanentJobError(
        "NO_PROJECT",
        "execution.report needs a project",
      );
    const client = new ExecutionClient(
      ctx.backend,
      job.id,
      job.projectId,
      ctx.workerId,
      ctx.correlationId,
    );
    const rc = await client.reportContext();
    const ws = await createWorkspace(`report-${rc.runId.slice(0, 8)}`);
    try {
      if (rc.blobs.length === 0) {
        await client.reportFinished(false, "No shard produced a report");
        return { result: { files: 0 } };
      }
      const blobDir = path.join(ws.out, "blobs");
      const { mkdir } = await import("node:fs/promises");
      await mkdir(blobDir, { recursive: true });
      for (const b of rc.blobs) {
        const name = path.basename(b.name).replace(/[^A-Za-z0-9._-]/g, "_");
        await writeFile(path.join(blobDir, name), await client.blob(b.id));
      }
      // Merging runs no test code; it must read the paths recorded in the blobs, so it is not file-confined.
      const ex = new LocalProcessExecutor(ws, false);
      const html = path.join(ws.out, "html");
      const res = await ex.run({
        args: [
          `${ex.paths.nodeModules}/@playwright/test/cli.js`,
          "merge-reports",
          "--reporter=html,json,junit",
          blobDir,
        ],
        env: {
          NODE_PATH: ex.paths.nodeModules,
          PLAYWRIGHT_HTML_OUTPUT_DIR: html,
          PLAYWRIGHT_HTML_OPEN: "never",
          PLAYWRIGHT_JSON_OUTPUT_FILE: path.join(ws.out, "report.json"),
          PLAYWRIGHT_JUNIT_OUTPUT_FILE: path.join(ws.out, "junit.xml"),
          CI: "1",
          NO_COLOR: "1",
        },
        timeoutMs: 600_000,
        stop: ctx.signal,
        graceMs: 0,
        onLine: () => undefined,
      });
      const files = await walk(html).catch(() => [] as string[]);
      if (files.length === 0) {
        const reason = `merge-reports produced no HTML report (exit ${res.code ?? "killed"}): ${sanitize(res.stderr, ws).slice(0, 600)}`;
        await client.reportFinished(false, reason);
        return { outcome: "PARTIALLY_SUCCEEDED", result: { files: 0 } };
      }
      let stored = 0;
      // Everything left out is named in the event and the job result: a report is never presented as complete.
      const omitted: string[] = [];
      if (files.length > MAX_REPORT_FILES)
        omitted.push(`${files.length - MAX_REPORT_FILES} HTML file(s) over the ${MAX_REPORT_FILES}-file limit`);
      for (const rel of files.slice(0, MAX_REPORT_FILES)) {
        const full = path.join(html, ...rel.split("/"));
        if ((await stat(full)).size > 256 * 1024 * 1024) {
          omitted.push(`${rel} (over 256 MB)`);
          continue;
        }
        const safe = rel
          .split("/")
          .map((s) =>
            s
              .replace(/[^A-Za-z0-9._@+-]/g, "_")
              .replace(/^[^A-Za-z0-9_]+/, "x"),
          )
          .join("/");
        await client.upload({
          kind: "REPORT_HTML",
          name: safe,
          contentType:
            TYPES[path.extname(rel).toLowerCase()] ??
            "application/octet-stream",
          bytes: await readFile(full),
        });
        stored++;
      }
      const built = [`HTML (${stored} files)`];
      for (const [file, kind, type, label] of [
        ["report.json", "REPORT_JSON", "application/json", "JSON"],
        ["junit.xml", "REPORT_JUNIT", "application/xml", "JUnit"],
      ] as const) {
        const full = path.join(ws.out, file);
        const bytes = await readFile(full).catch(() => undefined);
        if (!bytes) {
          omitted.push(`${label} report (merge-reports exit ${res.code ?? "killed"} wrote no ${file})`);
          continue;
        }
        await client.upload({ kind, name: file, contentType: type, bytes });
        built.push(label);
      }
      await client.reportFinished(true);
      await ctx.emitEvent({
        eventType: "execution.report_built",
        stage: "EXECUTION",
        severity: omitted.length ? "WARN" : "INFO",
        message:
          `Merged ${rc.blobs.length} shard report(s): ${built.join(", ")}` +
          (omitted.length ? `; missing: ${omitted.join("; ")}` : ""),
        runId: rc.runId,
      });
      const result = { files: stored, blobs: rc.blobs.length, omitted };
      return omitted.length ? { outcome: "PARTIALLY_SUCCEEDED", result } : { result };
    } finally {
      await removeWorkspace(ws).catch(() => undefined);
    }
  };
}
