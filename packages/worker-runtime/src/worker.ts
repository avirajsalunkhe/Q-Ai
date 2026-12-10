import { Redis } from "ioredis";
import {
  ContractValidator,
  queueStream,
  type CompleteRequest,
  type Job,
  type JobEnvelope,
  type WorkerEvent,
} from "@qai/contracts";
import {
  BackendClient,
  LEASE_LOST,
  newCorrelationId,
} from "./backend-client.js";
import { backoffDelay, sleep } from "./backoff.js";
import type { WorkerConfig } from "./config.js";
import { toErrorInfo } from "./errors.js";
import type { Logger } from "./logger.js";
import { StreamConsumer, type StreamMessage } from "./stream-consumer.js";

export type StopReason = "cancel" | "pause" | "lease-lost" | "shutdown";

export interface JobContext {
  job: Job;
  correlationId: string;
  /** Id of this worker (the lease owner); job-scoped internal endpoints require it. */
  workerId: string;
  /** Backend client for job-scoped internal calls (use workerRequest with workerId). */
  backend: BackendClient;
  logger: Logger;
  /** Aborted when the job is cancelled, paused, loses its lease or the worker shuts down. Check signal.reason (a StopReason). */
  signal: AbortSignal;
  /** Attach progress to the next lease heartbeat. */
  reportProgress(progress: Record<string, unknown>): void;
  /**
   * Report an observable step to the project's Live Logs (best effort: failures are logged, never thrown).
   * Never put secrets, cookies, request bodies or model reasoning in message or metadata; the backend redacts
   * known patterns but the handler is the first line of defence. Await it to keep events in order.
   */
  emitEvent(event: WorkerEvent): Promise<void>;
}

export interface HandlerResult {
  outcome?: "SUCCEEDED" | "PARTIALLY_SUCCEEDED";
  result?: Record<string, unknown>;
  /** Returned when the handler stopped because of a pause request. */
  checkpoint?: Record<string, unknown>;
}

export type JobHandler = (ctx: JobContext) => Promise<HandlerResult>;

interface Running {
  jobId: string;
  controller: AbortController;
  done: Promise<void>;
}

/**
 * Runs job handlers for the configured queues with bounded concurrency.
 *
 * Protocol per stream message: validate envelope -> lease the job from the backend (MySQL is
 * authoritative) -> XACK -> run the handler while heart-beating the lease (which also carries the
 * cancellation and pause tokens) -> report the outcome. A duplicate or stale message simply fails to
 * lease and is acknowledged. If this process dies, the backend's lease reaper re-queues the job.
 */
export class Worker {
  private readonly handlers = new Map<string, JobHandler>();
  private readonly running = new Map<string, Running>();
  private readonly validator = new ContractValidator();
  private readonly backend: BackendClient;
  private readonly redis: Redis;
  private readonly blockingConnections: Redis[] = [];
  private readonly consumers: StreamConsumer[];
  private readonly stopController = new AbortController();
  private loops: Promise<void>[] = [];
  private registryTimer: NodeJS.Timeout | undefined;
  private slotWaiters: Array<() => void> = [];
  private lastRegistryOk = false;
  private started = false;

  constructor(
    private readonly config: WorkerConfig,
    private readonly logger: Logger,
    backend?: BackendClient,
  ) {
    this.backend =
      backend ??
      new BackendClient({
        baseUrl: config.backendUrl,
        internalToken: config.internalToken,
        timeoutMs: config.httpTimeoutMs,
        logger,
        validator: this.validator,
      });
    this.redis = new Redis(config.redisUrl, {
      ...(config.redisPassword ? { password: config.redisPassword } : {}),
      maxRetriesPerRequest: null,
      enableReadyCheck: true,
      lazyConnect: true,
    });
    this.consumers = config.queues.map((q) => {
      const { stream, consumerGroup } = queueStream(q);
      const blocking = this.redis.duplicate();
      this.blockingConnections.push(blocking);
      return new StreamConsumer(
        this.redis,
        blocking,
        stream,
        consumerGroup,
        config.workerId,
      );
    });
  }

  register(type: string, handler: JobHandler): this {
    this.handlers.set(type, handler);
    return this;
  }

  get activeJobs(): number {
    return this.running.size;
  }

  /** Ready when Redis is connected, loops are running and the last registry heartbeat reached the backend. */
  isReady(): boolean {
    return (
      this.started &&
      !this.stopController.signal.aborted &&
      this.redis.status === "ready" &&
      this.lastRegistryOk
    );
  }

  async start(): Promise<void> {
    if (this.redis.status === "wait") await this.redis.connect();
    for (const c of this.consumers) await c.ensureGroup();
    this.started = true;
    await this.sendRegistryHeartbeat();
    this.registryTimer = setInterval(
      () => void this.sendRegistryHeartbeat(),
      15_000,
    );
    this.loops = this.consumers.map((c) => this.consumeLoop(c));
    this.logger.info(
      {
        queues: this.config.queues,
        concurrency: this.config.concurrency,
        types: [...this.handlers.keys()],
      },
      "worker started",
    );
  }

  /** Graceful shutdown: stop reading, give running jobs shutdownGraceMs to finish, then abort the rest. */
  async stop(): Promise<void> {
    if (this.stopController.signal.aborted) return;
    this.logger.info({ activeJobs: this.running.size }, "worker stopping");
    this.stopController.abort();
    clearInterval(this.registryTimer);
    this.releaseSlotWaiters();
    await Promise.allSettled(this.loops);
    const pending = [...this.running.values()];
    const graceful = Promise.allSettled(pending.map((r) => r.done));
    const timedOut = await Promise.race([
      graceful.then(() => false),
      sleep(this.config.shutdownGraceMs).then(() => true),
    ]);
    if (timedOut) {
      for (const r of this.running.values())
        r.controller.abort("shutdown" satisfies StopReason);
      await Promise.allSettled(pending.map((r) => r.done));
    }
    for (const c of this.blockingConnections) c.disconnect();
    this.redis.disconnect();
    this.logger.info("worker stopped");
  }

  private async consumeLoop(consumer: StreamConsumer): Promise<void> {
    const stop = this.stopController.signal;
    let failures = 0;
    let lastClaim = 0;
    while (!stop.aborted) {
      try {
        await this.waitForSlot();
        if (stop.aborted) break;
        const free = this.config.concurrency - this.running.size;
        let messages: StreamMessage[] = [];
        if (Date.now() - lastClaim > this.config.claimIdleMs / 2) {
          lastClaim = Date.now();
          messages = await consumer.claimStale(this.config.claimIdleMs, free);
          if (messages.length)
            this.logger.warn(
              { stream: consumer.stream, count: messages.length },
              "reclaimed stale stream entries",
            );
        }
        if (!messages.length)
          messages = await consumer.read(free, this.config.blockMs);
        for (const m of messages) this.dispatch(consumer, m);
        failures = 0;
      } catch (err) {
        if (stop.aborted) break;
        const delay = backoffDelay(failures++, 500, 30_000);
        this.logger.error(
          { err: String(err), stream: consumer.stream, delay },
          "stream read failed",
        );
        await sleep(delay, stop);
      }
    }
  }

  private dispatch(consumer: StreamConsumer, message: StreamMessage): void {
    const envelope = this.parseEnvelope(message);
    if (!envelope) {
      void consumer
        .deadLetter(message, "invalid envelope")
        .catch((err: unknown) =>
          this.logger.error(
            { err: String(err), id: message.id },
            "dead-letter failed",
          ),
        );
      return;
    }
    if (this.running.has(envelope.jobId)) {
      void consumer.ack(message.id);
      return;
    }
    if (!this.handlers.has(envelope.type)) {
      // Not ours: acknowledge without leasing so the job stays QUEUED for a worker that supports the type
      // (the backend re-dispatches it; it only dispatches when a capable worker is registered).
      this.logger.info(
        { jobId: envelope.jobId, jobType: envelope.type },
        "declined job of unsupported type",
      );
      void consumer.ack(message.id);
      return;
    }
    const controller = new AbortController();
    const entry: Running = {
      jobId: envelope.jobId,
      controller,
      done: Promise.resolve(),
    };
    this.running.set(envelope.jobId, entry);
    entry.done = this.process(consumer, message, envelope, controller)
      .catch((err: unknown) =>
        this.logger.error(
          { err: String(err), jobId: envelope.jobId },
          "job processing crashed",
        ),
      )
      .finally(() => {
        this.running.delete(envelope.jobId);
        this.releaseSlotWaiters();
      });
  }

  private parseEnvelope(message: StreamMessage): JobEnvelope | undefined {
    if (!message.envelope) return undefined;
    try {
      const result = this.validator.validate<JobEnvelope>(
        "job-envelope.schema.json",
        JSON.parse(message.envelope),
      );
      if (!result.ok)
        this.logger.warn(
          { id: message.id, issues: result.issues },
          "envelope failed contract validation",
        );
      return result.ok ? result.value : undefined;
    } catch {
      return undefined;
    }
  }

  private async process(
    consumer: StreamConsumer,
    message: StreamMessage,
    envelope: JobEnvelope,
    controller: AbortController,
  ): Promise<void> {
    const correlationId = envelope.correlationId;
    const log = this.logger.child({
      jobId: envelope.jobId,
      jobType: envelope.type,
      correlationId,
    });
    const job = await this.backend.lease(
      envelope.jobId,
      this.config.workerId,
      this.config.leaseSeconds,
      correlationId,
    );
    await consumer.ack(message.id);
    if (!job) {
      log.debug("job not leasable (duplicate, cancelled or finished); skipped");
      return;
    }
    log.info({ attempt: job.attempt }, "job leased");

    let progress: Record<string, unknown> | undefined;
    const heartbeat = this.startLeaseHeartbeat(
      job.id,
      correlationId,
      controller,
      log,
      () => {
        const p = progress;
        progress = undefined;
        return p;
      },
    );

    let body: CompleteRequest;
    const handler = this.handlers.get(job.type);
    try {
      if (!handler) {
        body = {
          workerId: this.config.workerId,
          outcome: "FAILED",
          error: {
            code: "UNSUPPORTED_JOB_TYPE",
            message: `No handler for ${job.type}`,
            retryable: false,
          },
        };
      } else {
        const result = await handler({
          job,
          correlationId,
          workerId: this.config.workerId,
          backend: this.backend,
          logger: log,
          signal: controller.signal,
          reportProgress: (p) => {
            progress = p;
          },
          emitEvent: async (event) => {
            if (controller.signal.reason === "lease-lost") return;
            try {
              await this.backend.emitEvents(
                job.id,
                this.config.workerId,
                [event],
                correlationId,
              );
            } catch (err) {
              log.warn(
                { err: String(err), eventType: event.eventType },
                "event not recorded",
              );
            }
          },
        });
        body = this.outcomeFor(controller.signal, result);
      }
    } catch (err) {
      body = controller.signal.aborted
        ? this.outcomeFor(controller.signal, {})
        : {
            workerId: this.config.workerId,
            outcome: "FAILED",
            error: toErrorInfo(err),
          };
    } finally {
      heartbeat.stop();
    }

    if (controller.signal.reason === "lease-lost") {
      log.warn(
        "lease lost; result discarded (the backend has re-queued or finished the job)",
      );
      return;
    }
    const accepted = await this.backend.complete(job.id, body, correlationId);
    log.info({ outcome: body.outcome, accepted }, "job released");
  }

  private outcomeFor(
    signal: AbortSignal,
    result: HandlerResult,
  ): CompleteRequest {
    const workerId = this.config.workerId;
    const reason = signal.aborted ? (signal.reason as StopReason) : undefined;
    if (reason === "cancel") return { workerId, outcome: "CANCELLED" };
    if (reason === "pause")
      return {
        workerId,
        outcome: "PAUSED",
        checkpoint: result.checkpoint ?? {},
      };
    if (reason === "shutdown") {
      return {
        workerId,
        outcome: "FAILED",
        error: {
          code: "WORKER_SHUTDOWN",
          message: "Worker shut down before the job finished",
          retryable: true,
        },
      };
    }
    return {
      workerId,
      outcome: result.outcome ?? "SUCCEEDED",
      ...(result.result ? { result: result.result } : {}),
    };
  }

  private startLeaseHeartbeat(
    jobId: string,
    correlationId: string,
    controller: AbortController,
    log: Logger,
    takeProgress: () => Record<string, unknown> | undefined,
  ): { stop(): void } {
    const intervalMs = Math.max(
      1_000,
      Math.floor((this.config.leaseSeconds * 1000) / 3),
    );
    let stopped = false;
    const tick = async (): Promise<void> => {
      if (stopped || controller.signal.aborted) return;
      try {
        const hb = await this.backend.heartbeat(
          jobId,
          this.config.workerId,
          this.config.leaseSeconds,
          correlationId,
          takeProgress(),
        );
        if (hb === LEASE_LOST)
          controller.abort("lease-lost" satisfies StopReason);
        else if (hb.cancelRequested)
          controller.abort("cancel" satisfies StopReason);
        else if (hb.pauseRequested)
          controller.abort("pause" satisfies StopReason);
        if (controller.signal.aborted)
          log.info(
            { reason: controller.signal.reason },
            "stop requested via lease heartbeat",
          );
      } catch (err) {
        log.warn(
          { err: String(err) },
          "lease heartbeat failed; will retry on next tick",
        );
      }
    };
    const timer = setInterval(() => void tick(), intervalMs);
    return {
      stop() {
        stopped = true;
        clearInterval(timer);
      },
    };
  }

  private async sendRegistryHeartbeat(): Promise<void> {
    try {
      await this.backend.workerHeartbeat(
        {
          workerId: this.config.workerId,
          service: this.config.service,
          queues: this.config.queues,
          concurrency: this.config.concurrency,
          activeJobs: this.running.size,
          version: this.config.version,
          jobTypes: [...this.handlers.keys()],
        },
        newCorrelationId(),
      );
      this.lastRegistryOk = true;
    } catch (err) {
      this.lastRegistryOk = false;
      this.logger.warn(
        { err: String(err) },
        "worker registry heartbeat failed",
      );
    }
  }

  private waitForSlot(): Promise<void> {
    if (this.running.size < this.config.concurrency) return Promise.resolve();
    return new Promise((resolve) => this.slotWaiters.push(resolve));
  }

  private releaseSlotWaiters(): void {
    const waiters = this.slotWaiters;
    this.slotWaiters = [];
    for (const w of waiters) w();
  }
}
