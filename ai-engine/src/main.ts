import { runWorkerService, systemEchoHandler } from "@qai/worker-runtime";
import { ProviderRegistry } from "./gateway/gateway.js";
import { defaultAdapterFactory } from "./gateway/providers/index.js";
import { generationHandler } from "./generation/handler.js";
import { orchestrationHandler } from "./orchestrator/job.js";
import { scriptAuthorHandler } from "./scripts/handler.js";

// One registry per process: provider concurrency/rate limits and circuit breakers are shared by all jobs.
const registry = new ProviderRegistry();
const orchestrate = orchestrationHandler({
  adapterFactory: defaultAdapterFactory,
  registry,
});

await runWorkerService("ai-engine", ["ai"], {
  "system.echo": systemEchoHandler("ai-engine"),
  // AI Studio requests: read-only crawl plus the multi-agent pipeline.
  "exploration.run": orchestrate,
  // Generic multi-agent jobs (explicit agents, categories and inputs), e.g. failure analysis or maintenance.
  "ai.orchestrate": orchestrate,
  // Test case generation: deterministic evidence rules plus the design agents (validated by the backend).
  "generation.test-cases": generationHandler({
    adapterFactory: defaultAdapterFactory,
    registry,
  }),
  // Playwright test bodies for cases without a deterministic rendering (validated by the automation engine).
  "script.author": scriptAuthorHandler({
    adapterFactory: defaultAdapterFactory,
    registry,
  }),
});
