import { runWorkerService, systemEchoHandler } from "@qai/worker-runtime";
import { browserCheckHandler } from "./browser-check.js";

// Phase 1: queue/lease/heartbeat contract plus a real browser self-check. Exploration and
// execution handlers are registered here in later phases (see docs/PHASE_HANDOFF.md).
await runWorkerService("automation-engine", ["automation"], {
  "system.echo": systemEchoHandler("automation-engine"),
  "automation.browser-check": browserCheckHandler,
});
