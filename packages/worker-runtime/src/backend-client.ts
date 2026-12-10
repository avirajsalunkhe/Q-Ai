import { randomUUID } from "node:crypto";
import {
  HEADERS,
  type CompleteRequest,
  type HeartbeatResponse,
  type Job,
  type SubmitJobRequest,
  type WorkerHeartbeat,
  type WorkerEvent,
  ContractValidator,
} from "@qai/contracts";
import { backoffDelay, sleep } from "./backoff.js";
import type { Logger } from "./logger.js";

export interface BackendClientOptions {
  baseUrl: string;
  internalToken: string;
  timeoutMs: number;
  /** Retries for network errors, 429 and 5xx. 4xx responses are never retried. */
  maxRetries?: number;
  logger?: Logger;
  validator?: ContractValidator;
  fetchImpl?: typeof fetch;
}

export class BackendError extends Error {
  constructor(
    readonly status: number,
    readonly code: string | undefined,
    message: string,
  ) {
    super(message);
    this.name = "BackendError";
  }
}

export const LEASE_LOST = Symbol("LEASE_LOST");

/** Typed client for the backend's internal worker API. Every response body is validated against the contracts. */
export class BackendClient {
  private readonly fetchImpl: typeof fetch;
  private readonly maxRetries: number;
  private readonly validator: ContractValidator;

  constructor(private readonly opts: BackendClientOptions) {
    this.fetchImpl = opts.fetchImpl ?? fetch;
    this.maxRetries = opts.maxRetries ?? 3;
    this.validator = opts.validator ?? new ContractValidator();
  }

  /** Acquires the job lease. Returns null when the job is no longer leasable (already taken, cancelled, finished). */
  async lease(
    jobId: string,
    workerId: string,
    leaseSeconds: number,
    correlationId: string,
  ): Promise<Job | null> {
    const res = await this.request(
      "POST",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}/lease`,
      { workerId, leaseSeconds },
      correlationId,
      [404, 409],
    );
    if (res.status === 404 || res.status === 409) return null;
    return this.validator.assert<Job>("job.schema.json", res.body);
  }

  /** Extends the lease and reads the cancellation/pause tokens. Returns LEASE_LOST when the backend no longer recognises this worker's lease. */
  async heartbeat(
    jobId: string,
    workerId: string,
    leaseSeconds: number,
    correlationId: string,
    progress?: Record<string, unknown>,
  ): Promise<HeartbeatResponse | typeof LEASE_LOST> {
    const res = await this.request(
      "POST",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}/heartbeat`,
      progress
        ? { workerId, leaseSeconds, progress }
        : { workerId, leaseSeconds },
      correlationId,
      [404, 409],
    );
    if (res.status === 404 || res.status === 409) return LEASE_LOST;
    return this.validator.assert<HeartbeatResponse>(
      "worker-protocol.schema.json",
      res.body,
      "HeartbeatResponse",
    );
  }

  /** Releases the job with an outcome. Returns false if the lease was already lost (the backend ignored the result). */
  async complete(
    jobId: string,
    body: CompleteRequest,
    correlationId: string,
  ): Promise<boolean> {
    this.validator.assert(
      "worker-protocol.schema.json",
      body,
      "CompleteRequest",
    );
    const res = await this.request(
      "POST",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}/complete`,
      body,
      correlationId,
      [404, 409],
    );
    return res.status < 300;
  }

  async workerHeartbeat(
    body: WorkerHeartbeat,
    correlationId: string,
  ): Promise<void> {
    this.validator.assert(
      "worker-protocol.schema.json",
      body,
      "WorkerHeartbeat",
    );
    await this.request(
      "POST",
      "/internal/v1/workers/heartbeat",
      body,
      correlationId,
    );
  }

  /** Appends Live Logs events for a job this worker leases. Returns false when the lease is no longer held. */
  async emitEvents(
    jobId: string,
    workerId: string,
    events: WorkerEvent[],
    correlationId: string,
  ): Promise<boolean> {
    const body = { workerId, events };
    this.validator.assert(
      "worker-protocol.schema.json",
      body,
      "WorkerEventsRequest",
    );
    const res = await this.request(
      "POST",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}/events`,
      body,
      correlationId,
      [404, 409],
    );
    return res.status < 300;
  }

  async submit(
    body: SubmitJobRequest,
    correlationId: string,
    idempotencyKey?: string,
  ): Promise<Job> {
    this.validator.assert(
      "worker-protocol.schema.json",
      body,
      "SubmitJobRequest",
    );
    const res = await this.request(
      "POST",
      "/internal/v1/jobs",
      body,
      correlationId,
      [],
      idempotencyKey,
    );
    return this.validator.assert<Job>("job.schema.json", res.body);
  }

  async getJob(jobId: string, correlationId: string): Promise<Job> {
    const res = await this.request(
      "GET",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}`,
      undefined,
      correlationId,
    );
    return this.validator.assert<Job>("job.schema.json", res.body);
  }

  /** Requests cancellation of a job (idempotent). Used to stop child jobs when the parent is cancelled. */
  async cancelJob(jobId: string, correlationId: string): Promise<void> {
    await this.request(
      "POST",
      `/internal/v1/jobs/${encodeURIComponent(jobId)}/cancel`,
      {},
      correlationId,
      [404, 409],
    );
  }

  /** Asks the backend's network policy (SSRF guard + allowlist) whether a project may reach a URL. */
  async checkUrl(
    projectId: string,
    url: string,
    correlationId: string,
    redirectFrom?: string,
  ): Promise<{ allowed: boolean; normalizedUrl?: string; reason?: string }> {
    const res = await this.request(
      "POST",
      "/internal/v1/network/check",
      redirectFrom ? { projectId, url, redirectFrom } : { projectId, url },
      correlationId,
    );
    const body = isRecord(res.body) ? res.body : {};
    return {
      allowed: body["allowed"] === true,
      normalizedUrl:
        typeof body["normalizedUrl"] === "string"
          ? body["normalizedUrl"]
          : undefined,
      reason: typeof body["reason"] === "string" ? body["reason"] : undefined,
    };
  }

  /**
   * Calls a job-scoped internal endpoint as the worker holding the job's lease (sends X-Qai-Worker-Id).
   * Statuses in acceptedErrorStatuses are returned instead of thrown. The caller validates the body.
   */
  async workerRequest(
    method: "GET" | "POST" | "PUT",
    path: string,
    workerId: string,
    correlationId: string,
    body?: unknown,
    acceptedErrorStatuses: number[] = [],
  ): Promise<{ status: number; body: unknown }> {
    if (!path.startsWith("/internal/v1/")) {
      throw new Error("workerRequest only reaches internal endpoints");
    }
    return this.request(
      method,
      path,
      body,
      correlationId,
      acceptedErrorStatuses,
      undefined,
      workerId,
    );
  }

  /**
   * A job-scoped internal call with a raw body (artifact upload) or a raw response (blob download), as the worker
   * holding the lease. Retried like {@link workerRequest}; the response is returned as bytes.
   */
  async workerRaw(
    method: "GET" | "POST",
    path: string,
    workerId: string,
    correlationId: string,
    body?: { bytes: Uint8Array; contentType: string },
    timeoutMs?: number,
  ): Promise<{ status: number; bytes: Buffer }> {
    if (!path.startsWith("/internal/v1/")) {
      throw new Error("workerRaw only reaches internal endpoints");
    }
    let attempt = 0;
    for (;;) {
      try {
        const headers: Record<string, string> = {
          [HEADERS.correlationId]: correlationId,
          [HEADERS.internalToken]: this.opts.internalToken,
          [HEADERS.workerId]: workerId,
        };
        if (body) headers["Content-Type"] = body.contentType;
        const res = await this.fetchImpl(`${this.opts.baseUrl}${path}`, {
          method,
          headers,
          body: body ? body.bytes : undefined,
          signal: AbortSignal.timeout(timeoutMs ?? this.opts.timeoutMs),
        });
        const bytes = Buffer.from(await res.arrayBuffer());
        if (res.ok) return { status: res.status, bytes };
        const parsed = safeJson(bytes.toString("utf8"));
        const code =
          isRecord(parsed) && typeof parsed["code"] === "string"
            ? parsed["code"]
            : undefined;
        const error = new BackendError(
          res.status,
          code,
          `${method} ${path} -> ${res.status}${code ? ` ${code}` : ""}`,
        );
        if (res.status !== 429 && res.status < 500) throw error;
        throw new TransientError(error);
      } catch (err) {
        const transient = err instanceof TransientError || isNetworkError(err);
        if (!transient || attempt >= this.maxRetries)
          throw err instanceof TransientError ? err.cause : err;
        attempt += 1;
        await sleep(backoffDelay(attempt - 1, 200, 5_000));
      }
    }
  }

  private async request(
    method: "GET" | "POST" | "PUT",
    path: string,
    body: unknown,
    correlationId: string,
    acceptedErrorStatuses: number[] = [],
    idempotencyKey?: string,
    workerId?: string,
  ): Promise<{ status: number; body: unknown }> {
    let attempt = 0;
    for (;;) {
      try {
        const headers: Record<string, string> = {
          Accept: "application/json",
          [HEADERS.correlationId]: correlationId,
          [HEADERS.internalToken]: this.opts.internalToken,
        };
        if (body !== undefined) headers["Content-Type"] = "application/json";
        if (idempotencyKey) headers[HEADERS.idempotencyKey] = idempotencyKey;
        if (workerId) headers[HEADERS.workerId] = workerId;
        const res = await this.fetchImpl(`${this.opts.baseUrl}${path}`, {
          method,
          headers,
          body: body === undefined ? undefined : JSON.stringify(body),
          signal: AbortSignal.timeout(this.opts.timeoutMs),
        });
        const text = await res.text();
        const parsed: unknown = text ? safeJson(text) : undefined;
        if (res.ok || acceptedErrorStatuses.includes(res.status))
          return { status: res.status, body: parsed };
        const code =
          isRecord(parsed) && typeof parsed["code"] === "string"
            ? parsed["code"]
            : undefined;
        const error = new BackendError(
          res.status,
          code,
          `${method} ${path} -> ${res.status}${code ? ` ${code}` : ""}`,
        );
        if (res.status !== 429 && res.status < 500) throw error;
        throw new TransientError(error);
      } catch (err) {
        const transient = err instanceof TransientError || isNetworkError(err);
        if (!transient || attempt >= this.maxRetries)
          throw err instanceof TransientError ? err.cause : err;
        const delay = backoffDelay(attempt, 200, 5_000);
        this.opts.logger?.warn(
          { path, attempt, delay, err: String(err) },
          "backend request failed, retrying",
        );
        attempt += 1;
        await sleep(delay);
      }
    }
  }
}

class TransientError extends Error {
  constructor(override readonly cause: BackendError) {
    super(cause.message);
  }
}

function isNetworkError(err: unknown): boolean {
  return (
    err instanceof TypeError ||
    (err instanceof DOMException &&
      (err.name === "TimeoutError" || err.name === "AbortError"))
  );
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return { raw: text.slice(0, 500) };
  }
}

function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === "object" && v !== null;
}

export function newCorrelationId(): string {
  return `w-${randomUUID()}`;
}
