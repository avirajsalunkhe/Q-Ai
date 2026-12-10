import { describe, expect, it } from "vitest";
import { AiError } from "../src/gateway/errors.js";
import {
  AiGateway,
  ProviderRegistry,
  parseJson,
  pickModel,
  type GatewayEvent,
} from "../src/gateway/gateway.js";
import {
  CircuitBreaker,
  Semaphore,
  backoffMs,
} from "../src/gateway/resilience.js";
import { toProviderSchema, agentOutputSchema } from "../src/gateway/schema.js";
import type { ProviderAdapter } from "../src/gateway/types.js";
import {
  FakeClock,
  MemoryPort,
  ScriptedAdapter,
  VALID_ANALYSIS,
  answer,
  deferred,
  provider,
  type Step,
} from "./helpers.js";

function setup(opts: {
  steps?: Record<string, Step[]>;
  providers?: string[];
  fallback?: boolean;
  port?: MemoryPort;
  maxConcurrency?: number;
}) {
  const clock = new FakeClock();
  const port = opts.port ?? new MemoryPort();
  const adapters = new Map<string, ScriptedAdapter>();
  const keys = opts.providers ?? ["alpha"];
  const created: string[] = [];
  const gateway = new AiGateway({
    providers: keys.map((k) =>
      provider(
        k,
        opts.maxConcurrency ? { maxConcurrency: opts.maxConcurrency } : {},
      ),
    ),
    fallbackEnabled: opts.fallback ?? false,
    port,
    clock,
    random: () => 0.5,
    registry: new ProviderRegistry(clock),
    adapterFactory: (adapter, apiKey): ProviderAdapter => {
      const key = apiKey.replace("test-key-for-cred-", "");
      created.push(key);
      const a = new ScriptedAdapter(
        adapter,
        opts.steps?.[key] ?? [],
        answer(VALID_ANALYSIS),
      );
      adapters.set(key, a);
      return a;
    },
  });
  return { gateway, port, clock, adapters, created };
}

const base = {
  agent: "ui-functionality",
  tier: "BALANCED" as const,
  system: "system",
  prompt: "prompt",
  output: "AnalysisOutput" as const,
  maxOutputTokens: 1000,
};

describe("AiGateway", () => {
  it("lets many agents share one provider key (revealed once per job)", async () => {
    const { gateway, port, created } = setup({});
    const signal = new AbortController().signal;
    await Promise.all(
      ["a", "b", "c", "d"].map((p) =>
        gateway.generate({ ...base, prompt: p, agent: p, signal }),
      ),
    );
    expect(port.reveals).toEqual(["cred-alpha"]);
    expect(created).toEqual(["alpha"]);
    expect(port.settled).toHaveLength(4);
  });

  it("picks the model by tier from configuration (no hard-coded ids)", () => {
    const p = provider("alpha");
    expect(pickModel(p, "DEEP")?.modelId).toBe("alpha-deep");
    expect(pickModel(p, "FAST", "alpha-deep")?.modelId).toBe("alpha-deep");
    expect(
      pickModel(
        { ...p, models: p.models.filter((m) => m.tier === "BALANCED") },
        "FAST",
      )?.modelId,
    ).toBe("alpha-balanced");
  });

  it("respects rate limits: honours Retry-After with jittered backoff and reports the retry", async () => {
    const { gateway, clock, adapters } = setup({
      steps: {
        alpha: [
          new AiError("RATE_LIMITED", "429", 7_000),
          answer(VALID_ANALYSIS),
        ],
      },
    });
    const events: GatewayEvent[] = [];
    const res = await gateway.generate({
      ...base,
      signal: new AbortController().signal,
      onEvent: (e) => events.push(e),
    });
    expect(res.value).toEqual(VALID_ANALYSIS);
    expect(adapters.get("alpha")?.requests).toHaveLength(2);
    expect(clock.sleeps.some((ms) => ms >= 7_000)).toBe(true);
    expect(events).toContainEqual(
      expect.objectContaining({ type: "retry", code: "RATE_LIMITED" }),
    );
  });

  it("gives up after the bounded number of retries", async () => {
    const overloaded = new AiError("OVERLOADED", "busy");
    const { gateway, adapters, port } = setup({
      steps: {
        alpha: [overloaded, overloaded, overloaded, overloaded, overloaded],
      },
    });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "OVERLOADED",
    });
    expect(adapters.get("alpha")?.requests).toHaveLength(4);
    expect(port.openReservations()).toBe(0);
  });

  it("stops safely when the budget is exhausted: no provider request is sent", async () => {
    const { gateway, created } = setup({ port: new MemoryPort(10) });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "BUDGET_EXHAUSTED",
    });
    expect(created).toEqual(["alpha"]);
  });

  it("rejects invalid outputs after one repair attempt", async () => {
    const bad = {
      summary: "x",
      findings: [{ title: "no severity" }],
      testIdeas: [],
    };
    const { gateway, adapters } = setup({
      steps: { alpha: [answer(bad), answer({ nope: true })] },
    });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "INVALID_OUTPUT",
    });
    const requests = adapters.get("alpha")?.requests ?? [];
    expect(requests).toHaveLength(2);
    expect(requests[1]?.messages.at(-1)?.content).toContain(
      "did not match the required JSON schema",
    );
  });

  it("accepts a repaired output and never accepts non-JSON", async () => {
    const { gateway } = setup({
      steps: {
        alpha: [
          { ...answer(null), text: "Sure! here it is" },
          answer(VALID_ANALYSIS),
        ],
      },
    });
    const res = await gateway.generate({
      ...base,
      signal: new AbortController().signal,
    });
    expect(res.value).toEqual(VALID_ANALYSIS);
    expect(res.requests).toBe(2);
  });

  it("falls back only when the project enabled it, in policy order", async () => {
    const down = new AiError("SERVER_ERROR", "500");
    const failing = [down, down, down, down];
    const noFallback = setup({
      providers: ["alpha", "beta"],
      steps: { alpha: [...failing] },
    });
    await expect(
      noFallback.gateway.generate({
        ...base,
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({ code: "SERVER_ERROR" });
    expect(noFallback.created).toEqual(["alpha"]);

    const withFallback = setup({
      providers: ["alpha", "beta"],
      fallback: true,
      steps: { alpha: [...failing] },
    });
    const events: GatewayEvent[] = [];
    const res = await withFallback.gateway.generate({
      ...base,
      signal: new AbortController().signal,
      onEvent: (e) => events.push(e),
    });
    expect(res.provider).toBe("beta");
    expect(events).toContainEqual({
      type: "fallback",
      from: "alpha",
      to: "beta",
      code: "SERVER_ERROR",
    });
  });

  it("does not fall back on errors caused by the request itself", async () => {
    const { gateway, created } = setup({
      providers: ["alpha", "beta"],
      fallback: true,
      steps: { alpha: [new AiError("BAD_REQUEST", "400")] },
    });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "BAD_REQUEST",
    });
    expect(created).toEqual(["alpha"]);
  });

  it("propagates cancellation to the active provider request and releases its reservation", async () => {
    const started = deferred();
    const controller = new AbortController();
    const { gateway, port } = setup({
      steps: {
        alpha: [
          (req) =>
            new Promise((_, reject) => {
              started.resolve();
              req.signal.addEventListener("abort", () =>
                reject(new AiError("CANCELLED", "cancelled")),
              );
            }),
        ],
      },
    });
    const pending = gateway.generate({ ...base, signal: controller.signal });
    await started.promise;
    controller.abort("cancel");
    await expect(pending).rejects.toMatchObject({ code: "CANCELLED" });
    expect(port.openReservations()).toBe(0);
    expect(port.settled).toHaveLength(0);
  });

  it("serves identical requests from the cache and de-duplicates concurrent ones", async () => {
    const gate = deferred();
    const { gateway, adapters } = setup({
      steps: {
        alpha: [async () => (await gate.promise, answer(VALID_ANALYSIS))],
      },
    });
    const signal = new AbortController().signal;
    const first = gateway.generate({ ...base, signal });
    const second = gateway.generate({ ...base, signal });
    gate.resolve();
    const [a, b] = await Promise.all([first, second]);
    expect(a.cached).toBe(false);
    expect(b.cached).toBe(true);
    expect(b.usage.inputTokens).toBe(0);
    const third = await gateway.generate({ ...base, signal });
    expect(third.cached).toBe(true);
    expect(adapters.get("alpha")?.requests).toHaveLength(1);
  });

  it("enforces the provider concurrency limit across agents", async () => {
    const gates = Array.from({ length: 6 }, () => deferred());
    let i = 0;
    const steps: Step[] = gates.map(() => async () => {
      const g = gates[i++];
      await g?.promise;
      return answer(VALID_ANALYSIS);
    });
    const { gateway, adapters } = setup({
      steps: { alpha: steps },
      maxConcurrency: 2,
    });
    const signal = new AbortController().signal;
    const all = Promise.all(
      gates.map((_, n) =>
        gateway.generate({ ...base, prompt: `p${n}`, signal }),
      ),
    );
    for (const g of gates) {
      await new Promise((r) => setImmediate(r));
      g.resolve();
    }
    await all;
    expect(adapters.get("alpha")?.maxInFlight).toBeLessThanOrEqual(2);
  });

  it("rejects tool calls the agent was not offered", async () => {
    const { gateway } = setup({
      steps: {
        alpha: [
          {
            text: "",
            toolCalls: [{ id: "1", name: "run_shell", input: {} }],
            stopReason: "tool_use",
            usage: {
              inputTokens: 1,
              outputTokens: 1,
              cacheReadTokens: 0,
              cacheWriteTokens: 0,
            },
            model: "m",
          },
        ],
      },
    });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "TOOL_DENIED",
    });
  });

  it("fails with NO_PROVIDER when nothing is configured", async () => {
    const gateway = new AiGateway({
      providers: [],
      fallbackEnabled: true,
      port: new MemoryPort(),
      adapterFactory: () => {
        throw new Error("unused");
      },
    });
    await expect(
      gateway.generate({ ...base, signal: new AbortController().signal }),
    ).rejects.toMatchObject({
      code: "NO_PROVIDER",
    });
  });
});

describe("resilience primitives", () => {
  it("opens the circuit after consecutive provider faults and half-opens after the cooldown", () => {
    const clock = new FakeClock();
    const breaker = new CircuitBreaker(3, 10_000, clock);
    for (let i = 0; i < 3; i++) {
      breaker.before("p");
      breaker.failure();
    }
    expect(() => breaker.before("p")).toThrow(AiError);
    clock.time += 10_000;
    breaker.before("p");
    expect(() => breaker.before("p")).toThrow(/half-open/);
    breaker.success();
    expect(breaker.current).toBe("CLOSED");
  });

  it("bounds backoff and lets Retry-After win", () => {
    expect(
      backoffMs(10, 1000, 30_000, undefined, () => 0.999),
    ).toBeLessThanOrEqual(30_000);
    expect(backoffMs(0, 1000, 30_000, 5_000, () => 0)).toBe(5_000);
  });

  it("semaphore waiters can be aborted", async () => {
    const s = new Semaphore(1);
    const release = await s.acquire();
    const c = new AbortController();
    const waiting = s.acquire(c.signal);
    c.abort();
    await expect(waiting).rejects.toMatchObject({ code: "CANCELLED" });
    release();
    expect(s.inUse).toBe(0);
  });
});

describe("schemas", () => {
  it("strips size bounds for providers but keeps them in the local contract", () => {
    const full = agentOutputSchema("TestDesignOutput");
    const sent = JSON.stringify(toProviderSchema(full));
    expect(sent).not.toContain("maxItems");
    expect(sent).not.toContain("maxLength");
    expect(sent).toContain('"additionalProperties":false');
    expect(JSON.stringify(full)).toContain("maxItems");
  });

  it("parses fenced JSON and rejects prose", () => {
    expect(parseJson('```json\n{"a":1}\n```')).toEqual({ a: 1 });
    expect(parseJson("hello")).toBeUndefined();
  });
});
