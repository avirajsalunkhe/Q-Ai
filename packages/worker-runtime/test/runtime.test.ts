import { describe, expect, it, vi } from "vitest";
import {
  BackendClient,
  BackendError,
  ConfigError,
  LEASE_LOST,
  PermanentJobError,
  RetryableJobError,
  backoffDelay,
  loadWorkerConfig,
  parseXRead,
  toErrorInfo,
} from "../src/index.js";

const TOKEN = "x".repeat(40);
const uuid = "01936b1e-7a3c-7cc2-9b1e-0123456789ab";
const now = "2026-12-10T10:15:30.123Z";

describe("loadWorkerConfig", () => {
  it("applies defaults and validates", () => {
    const c = loadWorkerConfig("automation-engine", ["automation"], {
      QAI_INTERNAL_TOKEN: TOKEN,
    });
    expect(c.concurrency).toBe(2);
    expect(c.leaseSeconds).toBe(60);
    expect(c.redisPassword).toBeUndefined();
    expect(
      loadWorkerConfig("ai-engine", ["ai"], {
        QAI_INTERNAL_TOKEN: TOKEN,
        QAI_REDIS_PASSWORD: "pw-from-env",
      }).redisPassword,
    ).toBe("pw-from-env");
    expect(c.queues).toEqual(["automation"]);
  });

  it("fails fast on missing or weak token, bad numbers and unknown queues", () => {
    expect(() => loadWorkerConfig("ai-engine", ["ai"], {})).toThrow(
      ConfigError,
    );
    expect(() =>
      loadWorkerConfig("ai-engine", ["ai"], { QAI_INTERNAL_TOKEN: "short" }),
    ).toThrow(/32 characters/);
    expect(() =>
      loadWorkerConfig("ai-engine", ["ai"], {
        QAI_INTERNAL_TOKEN: TOKEN,
        WORKER_CONCURRENCY: "0",
      }),
    ).toThrow(/WORKER_CONCURRENCY/);
    expect(() =>
      loadWorkerConfig("ai-engine", ["ai"], {
        QAI_INTERNAL_TOKEN: TOKEN,
        WORKER_QUEUES: "gpu",
      }),
    ).toThrow(/unknown queue/);
  });
});

describe("backoffDelay", () => {
  it("grows exponentially and is capped", () => {
    const max = () => 0.999999;
    expect(backoffDelay(0, 100, 10_000, max)).toBe(99);
    expect(backoffDelay(3, 100, 10_000, max)).toBe(799);
    expect(backoffDelay(20, 100, 10_000, max)).toBe(9999);
    expect(backoffDelay(5, 100, 10_000, () => 0)).toBe(0);
  });
});

describe("toErrorInfo", () => {
  it("maps error classes to retryability", () => {
    expect(
      toErrorInfo(new RetryableJobError("UPSTREAM_TIMEOUT", "slow")).retryable,
    ).toBe(true);
    expect(
      toErrorInfo(new PermanentJobError("BAD_INPUT", "nope")).retryable,
    ).toBe(false);
    expect(toErrorInfo(new Error("boom"))).toMatchObject({
      code: "HANDLER_ERROR",
      retryable: true,
    });
    expect(toErrorInfo(new PermanentJobError("lower", "x")).code).toBe(
      "HANDLER_ERROR",
    );
  });
});

describe("parseXRead", () => {
  it("parses replies and tolerates malformed entries", () => {
    const reply = [
      [
        "qai:jobs:ai",
        [["1-0", ["envelope", '{"a":1}']], ["2-0", ["other", "x"]], "garbage"],
      ],
    ];
    expect(parseXRead(reply)).toEqual([
      { id: "1-0", envelope: '{"a":1}' },
      { id: "2-0", envelope: undefined },
    ]);
    expect(parseXRead(null)).toEqual([]);
  });
});

describe("BackendClient", () => {
  const job = {
    id: uuid,
    type: "system.echo",
    queue: "ai",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 3,
    correlationId: "corr-12345678",
    payload: {},
    cancelRequested: false,
    pauseRequested: false,
    createdAt: now,
    updatedAt: now,
  };

  function client(
    responses: Array<{ status: number; body?: unknown } | Error>,
  ) {
    const fetchImpl = vi.fn(
      async (_url: string | URL | Request, init?: RequestInit) => {
        expect(
          (init?.headers as Record<string, string>)["X-Qai-Internal-Token"],
        ).toBe(TOKEN);
        const next = responses.shift();
        if (!next) throw new Error("no more responses");
        if (next instanceof Error) throw next;
        return new Response(
          next.body === undefined ? "" : JSON.stringify(next.body),
          { status: next.status },
        );
      },
    );
    return {
      fetchImpl,
      client: new BackendClient({
        baseUrl: "http://backend",
        internalToken: TOKEN,
        timeoutMs: 1000,
        maxRetries: 2,
        fetchImpl: fetchImpl as unknown as typeof fetch,
      }),
    };
  }

  it("returns the leased job after validating it", async () => {
    const { client: c } = client([{ status: 200, body: job }]);
    await expect(
      c.lease(uuid, "worker-1", 30, "corr-12345678"),
    ).resolves.toMatchObject({ id: uuid });
  });

  it("returns null when the job is not leasable", async () => {
    const { client: c } = client([
      { status: 409, body: { code: "JOB_NOT_LEASABLE" } },
    ]);
    await expect(
      c.lease(uuid, "worker-1", 30, "corr-12345678"),
    ).resolves.toBeNull();
  });

  it("reports a lost lease on heartbeat 409", async () => {
    const { client: c } = client([{ status: 409 }]);
    await expect(
      c.heartbeat(uuid, "worker-1", 30, "corr-12345678"),
    ).resolves.toBe(LEASE_LOST);
  });

  it("retries 5xx and network errors, then succeeds", async () => {
    const { client: c, fetchImpl } = client([
      { status: 503 },
      new TypeError("fetch failed"),
      { status: 200, body: job },
    ]);
    await expect(
      c.lease(uuid, "worker-1", 30, "corr-12345678"),
    ).resolves.toMatchObject({ id: uuid });
    expect(fetchImpl).toHaveBeenCalledTimes(3);
  });

  it("does not retry 4xx and surfaces the error code", async () => {
    const { client: c, fetchImpl } = client([
      { status: 400, body: { code: "VALIDATION_FAILED" } },
    ]);
    await expect(c.getJob(uuid, "corr-12345678")).rejects.toMatchObject({
      status: 400,
      code: "VALIDATION_FAILED",
    });
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it("gives up after maxRetries", async () => {
    const { client: c } = client([
      { status: 500 },
      { status: 500 },
      { status: 500 },
    ]);
    await expect(c.getJob(uuid, "corr-12345678")).rejects.toBeInstanceOf(
      BackendError,
    );
  });

  it("rejects backend responses that violate the contract", async () => {
    const { client: c } = client([
      { status: 200, body: { ...job, state: "DONE" } },
    ]);
    await expect(
      c.lease(uuid, "worker-1", 30, "corr-12345678"),
    ).rejects.toThrow(/Contract violation/);
  });
});
