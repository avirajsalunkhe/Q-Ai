import {
  createLogger,
  runWorkerService,
  systemEchoHandler,
} from "@qai/worker-runtime";
import { browserCheckHandler } from "./browser-check.js";
import { BrowserPool, browserPoolOptionsFromEnv } from "./browser/pool.js";
import { crawlHandler } from "./crawl.js";
import { discoveryHandler } from "./discovery/explorer.js";
import { executionReportHandler } from "./execution/report.js";
import { executionRunHandler } from "./execution/run.js";
import { scriptBuildHandler } from "./scripts/build.js";
import { sweepStaleWorkspaces } from "./execution/workspace.js";

// One browser manager per worker process: browsers are shared, every job gets an isolated context.
const pool = new BrowserPool(browserPoolOptionsFromEnv());

// Workspaces abandoned by a crashed or killed worker: removed at start and hourly (never those of live runs).
const cleanupLog = createLogger(
  "automation-engine",
  process.env["LOG_LEVEL"] ?? "info",
);
const sweepWorkspaces = (): void => {
  sweepStaleWorkspaces().then(
    (removed) => {
      if (removed > 0)
        cleanupLog.info({ removed }, "removed abandoned execution workspaces");
    },
    (e: unknown) =>
      cleanupLog.warn({ err: String(e) }, "workspace cleanup failed"),
  );
};
sweepWorkspaces();
setInterval(sweepWorkspaces, 60 * 60 * 1000).unref();

await runWorkerService(
  "automation-engine",
  ["automation"],
  {
    "system.echo": systemEchoHandler("automation-engine"),
    "automation.browser-check": browserCheckHandler,
    // Autonomous read-only application discovery (Phase 5).
    "exploration.discover": discoveryHandler({ pool }),
    // Phase 4 read-only crawl; kept for jobs already queued by older orchestrators.
    "exploration.crawl": crawlHandler,
    // Playwright script generation and validation (Phase 7); never executes tests.
    "script.build": scriptBuildHandler,
    // Test execution (Phase 8): one job per shard, then one report job per run.
    "execution.run": executionRunHandler({
      pool,
      image: process.env["QAI_EXECUTION_DOCKER_IMAGE"] ?? "mcr.microsoft.com/playwright:v1.65.2-noble",
      cancelGraceMs: Number(process.env["QAI_EXECUTION_CANCEL_GRACE_MS"] ?? 30_000),
    }),
    "execution.report": executionReportHandler(),
  },
  "0.1.0",
  { onShutdown: () => pool.closeAll() },
);
