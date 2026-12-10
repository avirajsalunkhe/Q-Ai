import { AiError } from "../src/gateway/errors.js";
import type { GatewayPort } from "../src/gateway/gateway.js";
import type { Clock } from "../src/gateway/resilience.js";
import type {
  Adapter,
  ProviderAdapter,
  ProviderConfig,
  ProviderRequest,
  ProviderResponse,
  Usage,
} from "../src/gateway/types.js";

/** Deterministic clock: sleeping advances virtual time immediately (no wall-clock waits in unit tests). */
export class FakeClock implements Clock {
  time = 1_000_000;
  readonly sleeps: number[] = [];
  now(): number {
    return this.time;
  }
  async sleep(ms: number, signal?: AbortSignal): Promise<void> {
    if (signal?.aborted) throw new AiError("CANCELLED", "request cancelled");
    this.sleeps.push(ms);
    this.time += ms;
  }
}

export const USAGE: Usage = {
  inputTokens: 100,
  outputTokens: 50,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
};

export function provider(
  key: string,
  overrides: Partial<ProviderConfig> = {},
): ProviderConfig {
  return {
    providerKey: key,
    adapter: "ANTHROPIC",
    credentialId: `cred-${key}`,
    maxConcurrency: 4,
    requestsPerMinute: 1000,
    requestTimeoutMs: 30_000,
    models: [
      {
        modelId: `${key}-fast`,
        tier: "FAST",
        maxOutputTokens: 32_000,
        contextWindowTokens: 1_000_000,
      },
      {
        modelId: `${key}-balanced`,
        tier: "BALANCED",
        maxOutputTokens: 32_000,
        contextWindowTokens: 1_000_000,
      },
      {
        modelId: `${key}-deep`,
        tier: "DEEP",
        maxOutputTokens: 64_000,
        contextWindowTokens: 1_000_000,
      },
    ],
    ...overrides,
  };
}

export type Step =
  | ProviderResponse
  | AiError
  | ((req: ProviderRequest) => Promise<ProviderResponse>);

/** A provider that replays scripted responses or errors; records every request it receives. */
export class ScriptedAdapter implements ProviderAdapter {
  readonly requests: ProviderRequest[] = [];
  inFlight = 0;
  maxInFlight = 0;

  constructor(
    readonly adapter: Adapter,
    private readonly steps: Step[],
    private readonly fallback?: Step,
  ) {}

  async send(req: ProviderRequest): Promise<ProviderResponse> {
    this.requests.push(req);
    this.inFlight += 1;
    this.maxInFlight = Math.max(this.maxInFlight, this.inFlight);
    try {
      const step = this.steps.shift() ?? this.fallback;
      if (!step) throw new Error("no scripted response left");
      if (step instanceof AiError) throw step;
      if (typeof step === "function") return await step(req);
      return step;
    } finally {
      this.inFlight -= 1;
    }
  }
}

export function answer(value: unknown, usage: Usage = USAGE): ProviderResponse {
  return {
    text: JSON.stringify(value),
    toolCalls: [],
    stopReason: "end",
    usage,
    model: "scripted",
  };
}

/** In-memory backend: budgets (simple token ceiling), usage ledger, cache, key reveals. */
export class MemoryPort implements GatewayPort {
  reveals: string[] = [];
  reservations = new Map<
    string,
    { tokens: number; state: "RESERVED" | "SETTLED" | "RELEASED" }
  >();
  settled: Array<{ provider: string; model: string; usage: Usage }> = [];
  cache = new Map<
    string,
    { provider: string; model: string; value: unknown }
  >();
  usedTokens = 0;
  private seq = 0;

  constructor(public tokenBudget = Number.MAX_SAFE_INTEGER) {}

  async revealKey(credentialId: string): Promise<string> {
    this.reveals.push(credentialId);
    return `test-key-for-${credentialId}`;
  }

  async reserve(
    _p: string,
    _m: string,
    promptTokens: number,
    maxOutputTokens: number,
  ): Promise<{ id: string }> {
    const active = [...this.reservations.values()]
      .filter((r) => r.state === "RESERVED")
      .reduce((a, r) => a + r.tokens, 0);
    if (
      this.usedTokens + active + promptTokens + maxOutputTokens >
      this.tokenBudget
    )
      throw new AiError("BUDGET_EXHAUSTED", "AI budget exhausted");
    const id = `r${++this.seq}`;
    this.reservations.set(id, {
      tokens: promptTokens + maxOutputTokens,
      state: "RESERVED",
    });
    return { id };
  }

  async settle(
    id: string,
    provider: string,
    model: string,
    usage: Usage,
  ): Promise<{ costMicros: number }> {
    const r = this.reservations.get(id);
    if (!r || r.state !== "RESERVED") throw new Error("reservation closed");
    r.state = "SETTLED";
    this.usedTokens += usage.inputTokens + usage.outputTokens;
    this.settled.push({ provider, model, usage });
    return { costMicros: usage.inputTokens + usage.outputTokens };
  }

  async release(id: string): Promise<void> {
    const r = this.reservations.get(id);
    if (r && r.state === "RESERVED") r.state = "RELEASED";
  }

  async cacheGet(
    key: string,
  ): Promise<{ provider: string; model: string; value: unknown } | null> {
    return this.cache.get(key) ?? null;
  }

  async cachePut(
    key: string,
    provider: string,
    model: string,
    value: unknown,
  ): Promise<void> {
    this.cache.set(key, { provider, model, value });
  }

  openReservations(): number {
    return [...this.reservations.values()].filter((r) => r.state === "RESERVED")
      .length;
  }
}

/** A promise you resolve from the outside (controls interleaving without timers). */
export function deferred<T = void>(): {
  promise: Promise<T>;
  resolve: (v: T) => void;
  reject: (e: unknown) => void;
} {
  let resolve!: (v: T) => void;
  let reject!: (e: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

export const VALID_ANALYSIS = {
  summary: "ok",
  findings: [],
  testIdeas: [
    {
      title: "Login works",
      category: "FUNCTIONAL",
      priority: "HIGH",
      rationale: "core flow",
    },
  ],
};
