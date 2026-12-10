import type { Queue } from "@qai/contracts";
import { loadWorkerConfig, type WorkerService } from "./config.js";
import { startHealthServer } from "./health.js";
import { createLogger } from "./logger.js";
import { Worker, type JobHandler } from "./worker.js";

/**
 * Standard entry point for a worker service: load config, register handlers, start the health
 * server and consumer loops, and shut down gracefully on SIGINT/SIGTERM.
 */
/** Optional lifecycle hooks of a worker service (e.g. closing browser processes). */
export interface WorkerServiceHooks {
  /** Runs after running jobs were stopped, before the process exits. */
  onShutdown?: () => Promise<void>;
}

export async function runWorkerService(
  service: WorkerService,
  defaultQueues: Queue[],
  handlers: Record<string, JobHandler>,
  version = "0.1.0",
  hooks: WorkerServiceHooks = {},
): Promise<void> {
  const config = loadWorkerConfig(service, defaultQueues, process.env, version);
  const logger = createLogger(service, config.logLevel, config.workerId);
  const worker = new Worker(config, logger);
  for (const [type, handler] of Object.entries(handlers))
    worker.register(type, handler);

  const health = await startHealthServer(config.healthPort, service, worker);
  logger.info({ port: config.healthPort }, "health server listening");

  let stopping = false;
  const shutdown = async (signal: string): Promise<void> => {
    if (stopping) return;
    stopping = true;
    logger.info({ signal }, "shutdown requested");
    await worker.stop();
    if (hooks.onShutdown) {
      await hooks.onShutdown().catch((err: unknown) =>
        logger.error({ err: String(err) }, "shutdown hook failed"),
      );
    }
    health.close();
    process.exit(0);
  };
  process.on("SIGINT", () => void shutdown("SIGINT"));
  process.on("SIGTERM", () => void shutdown("SIGTERM"));

  try {
    await worker.start();
  } catch (err) {
    logger.fatal({ err: String(err) }, "worker failed to start");
    await worker.stop();
    health.close();
    process.exit(1);
  }
}
