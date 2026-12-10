import { runWorkerService, systemEchoHandler } from "@qai/worker-runtime";
import { browserCheckHandler } from "./browser-check.js";
import { BrowserPool, browserPoolOptionsFromEnv } from "./browser/pool.js";
import { crawlHandler } from "./crawl.js";
import { discoveryHandler } from "./discovery/explorer.js";
import { scriptBuildHandler } from "./scripts/build.js";

// One browser manager per worker process: browsers are shared, every job gets an isolated context.
const pool = new BrowserPool(browserPoolOptionsFromEnv());

// Test execution handlers are registered here in Phase 8 (see docs/PHASE_HANDOFF.md).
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
  },
  "0.1.0",
  { onShutdown: () => pool.closeAll() },
);
