import { hostname } from "node:os";
import { QUEUES, type Queue } from "@qai/contracts";

export type WorkerService = "ai-engine" | "automation-engine";

export interface WorkerConfig {
  service: WorkerService;
  version: string;
  workerId: string;
  queues: [Queue, ...Queue[]];
  backendUrl: string;
  internalToken: string;
  redisUrl: string;
  /** From QAI_REDIS_PASSWORD; kept out of the URL so it never appears in logged connection strings. */
  redisPassword: string | undefined;
  concurrency: number;
  leaseSeconds: number;
  /** Pending stream entries idle longer than this are reclaimed from crashed consumers (XAUTOCLAIM). */
  claimIdleMs: number;
  blockMs: number;
  healthPort: number;
  shutdownGraceMs: number;
  httpTimeoutMs: number;
  logLevel: string;
}

type Env = Record<string, string | undefined>;

export class ConfigError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ConfigError";
  }
}

function int(
  env: Env,
  name: string,
  fallback: number,
  min: number,
  max: number,
): number {
  const raw = env[name];
  if (raw === undefined || raw === "") return fallback;
  const value = Number(raw);
  if (!Number.isInteger(value) || value < min || value > max) {
    throw new ConfigError(
      `${name} must be an integer between ${min} and ${max} (got "${raw}")`,
    );
  }
  return value;
}

function isQueue(value: string): value is Queue {
  return (QUEUES as readonly string[]).includes(value);
}

function isNonEmpty<T>(items: T[]): items is [T, ...T[]] {
  return items.length > 0;
}

function required(env: Env, name: string): string {
  const value = env[name];
  if (!value) throw new ConfigError(`${name} is required`);
  return value;
}

/** Reads and validates worker configuration from environment variables. Fails fast on invalid values. */
export function loadWorkerConfig(
  service: WorkerService,
  defaultQueues: Queue[],
  env: Env = process.env,
  version = "0.1.0",
): WorkerConfig {
  const internalToken = required(env, "QAI_INTERNAL_TOKEN");
  if (internalToken.length < 32)
    throw new ConfigError("QAI_INTERNAL_TOKEN must be at least 32 characters");

  const requested: string[] = env["WORKER_QUEUES"]
    ? env["WORKER_QUEUES"].split(",").map((q) => q.trim())
    : defaultQueues;
  const queues = requested.filter(isQueue);
  if (queues.length !== requested.length) {
    throw new ConfigError(
      `WORKER_QUEUES contains an unknown queue (got "${requested.join(",")}", known: ${QUEUES.join(", ")})`,
    );
  }
  if (!isNonEmpty(queues))
    throw new ConfigError("WORKER_QUEUES must name at least one queue");

  const backendUrl = env["QAI_BACKEND_URL"] ?? "http://localhost:8080";
  if (!/^https?:\/\//.test(backendUrl))
    throw new ConfigError("QAI_BACKEND_URL must be an http(s) URL");

  const workerId =
    env["WORKER_ID"] ?? `${service}-${hostname()}-${process.pid}`;
  if (!/^[A-Za-z0-9._:-]{3,128}$/.test(workerId))
    throw new ConfigError("WORKER_ID must match ^[A-Za-z0-9._:-]{3,128}$");

  const leaseSeconds = int(env, "WORKER_LEASE_SECONDS", 60, 5, 600);
  return {
    service,
    version,
    workerId,
    queues,
    backendUrl: backendUrl.replace(/\/+$/, ""),
    internalToken,
    redisUrl: env["REDIS_URL"] ?? "redis://localhost:6379",
    redisPassword: env["QAI_REDIS_PASSWORD"] || undefined,
    concurrency: int(env, "WORKER_CONCURRENCY", 2, 1, 64),
    leaseSeconds,
    claimIdleMs: int(env, "WORKER_CLAIM_IDLE_MS", 60_000, 1_000, 3_600_000),
    blockMs: int(env, "WORKER_BLOCK_MS", 5_000, 100, 60_000),
    healthPort: int(
      env,
      "WORKER_HEALTH_PORT",
      service === "ai-engine" ? 8091 : 8092,
      0,
      65535,
    ),
    shutdownGraceMs: int(env, "WORKER_SHUTDOWN_GRACE_MS", 20_000, 0, 600_000),
    httpTimeoutMs: int(env, "WORKER_HTTP_TIMEOUT_MS", 10_000, 500, 120_000),
    logLevel: env["LOG_LEVEL"] ?? "info",
  };
}
