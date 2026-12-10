import { runWorkerService, systemEchoHandler } from "@qai/worker-runtime";

// Phase 1: the AI worker proves the queue/lease/heartbeat contract. AI provider adapters and
// agent handlers are registered here in later phases (see docs/PHASE_HANDOFF.md).
await runWorkerService("ai-engine", ["ai"], {
  "system.echo": systemEchoHandler("ai-engine"),
});
