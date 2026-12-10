import { runWorkerService, systemEchoHandler } from "@qai/worker-runtime";
import { browserCheckHandler } from "./browser-check.js";
import { crawlHandler } from "./crawl.js";

// Test execution handlers are registered here in later phases (see docs/PHASE_HANDOFF.md).
await runWorkerService("automation-engine", ["automation"], {
  "system.echo": systemEchoHandler("automation-engine"),
  "automation.browser-check": browserCheckHandler,
  // Read-only application crawl, requested by the AI orchestrator as a child job.
  "exploration.crawl": crawlHandler,
});