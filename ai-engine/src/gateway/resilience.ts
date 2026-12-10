import { AiError } from "./errors.js";

/** Time source and sleeper, injectable so tests never depend on wall-clock timing. */
export interface Clock {
  now(): number;
  sleep(ms: number, signal?: AbortSignal): Promise<void>;
}

export const systemClock: Clock = {
  now: () => Date.now(),
  sleep: (ms, signal) =>
    new Promise<void>((resolve, reject) => {
      if (signal?.aborted) {
        reject(new AiError("CANCELLED", "request cancelled"));
        return;
      }
      const timer = setTimeout(() => {
        signal?.removeEventListener("abort", onAbort);
        resolve();
      }, ms);
      const onAbort = (): void => {
        clearTimeout(timer);
        reject(new AiError("CANCELLED", "request cancelled"));
      };
      signal?.addEventListener("abort", onAbort, { once: true });
    }),
};

/**
 * Exponential backoff with full jitter, bounded by maxMs. A provider's Retry-After wins when it is longer.
 * random is injectable for deterministic tests.
 */
export function backoffMs(
  attempt: number,
  baseMs: number,
  maxMs: number,
  retryAfterMs?: number,
  random: () => number = Math.random,
): number {
  const ceiling = Math.min(maxMs, baseMs * 2 ** attempt);
  const jittered = Math.floor(random() * ceiling);
  return Math.max(jittered, retryAfterMs ?? 0);
}

/** Counting semaphore with FIFO waiters; waiting is abortable. */
export class Semaphore {
  private available: number;
  private readonly waiters: Array<{
    resolve: () => void;
    reject: (e: unknown) => void;
  }> = [];

  constructor(readonly capacity: number) {
    if (!Number.isInteger(capacity) || capacity < 1)
      throw new Error("capacity must be >= 1");
    this.available = capacity;
  }

  get inUse(): number {
    return this.capacity - this.available;
  }

  async acquire(signal?: AbortSignal): Promise<() => void> {
    if (signal?.aborted) throw new AiError("CANCELLED", "request cancelled");
    if (this.available > 0) {
      this.available -= 1;
      return this.releaser();
    }
    await new Promise<void>((resolve, reject) => {
      const waiter = {
        resolve: () => {
          signal?.removeEventListener("abort", onAbort);
          resolve();
        },
        reject,
      };
      const onAbort = (): void => {
        const i = this.waiters.indexOf(waiter);
        if (i >= 0) this.waiters.splice(i, 1);
        reject(new AiError("CANCELLED", "request cancelled"));
      };
      signal?.addEventListener("abort", onAbort, { once: true });
      this.waiters.push(waiter);
    });
    return this.releaser();
  }

  private releaser(): () => void {
    let released = false;
    return () => {
      if (released) return;
      released = true;
      const next = this.waiters.shift();
      if (next) next.resolve();
      else this.available += 1;
    };
  }
}

/** Requests-per-minute limiter over a sliding 60 s window. Waits (abortably) for a free slot. */
export class RateLimiter {
  private readonly stamps: number[] = [];

  constructor(
    readonly perMinute: number,
    private readonly clock: Clock = systemClock,
  ) {
    if (!Number.isInteger(perMinute) || perMinute < 1)
      throw new Error("perMinute must be >= 1");
  }

  async take(signal?: AbortSignal): Promise<void> {
    for (;;) {
      const now = this.clock.now();
      while (this.stamps.length && now - (this.stamps[0] ?? now) >= 60_000)
        this.stamps.shift();
      if (this.stamps.length < this.perMinute) {
        this.stamps.push(now);
        return;
      }
      const wait = 60_000 - (now - (this.stamps[0] ?? now));
      await this.clock.sleep(Math.max(1, wait), signal);
    }
  }

  /** Pushes the window forward after a provider 429 so that parallel callers back off too. */
  penalize(ms: number): void {
    const until = this.clock.now() + ms - 60_000;
    while (this.stamps.length < this.perMinute) this.stamps.push(until);
    for (let i = 0; i < this.stamps.length; i++)
      this.stamps[i] = Math.max(this.stamps[i] ?? until, until);
  }
}

export type CircuitState = "CLOSED" | "OPEN" | "HALF_OPEN";

/**
 * Per-provider circuit breaker: opens after failureThreshold consecutive provider faults, rejects for cooldownMs,
 * then lets a single trial request through (HALF_OPEN); success closes it, failure re-opens it.
 */
export class CircuitBreaker {
  private failures = 0;
  private openedAt = 0;
  private state: CircuitState = "CLOSED";
  private trialInFlight = false;

  constructor(
    private readonly failureThreshold = 5,
    private readonly cooldownMs = 30_000,
    private readonly clock: Clock = systemClock,
  ) {}

  get current(): CircuitState {
    if (
      this.state === "OPEN" &&
      this.clock.now() - this.openedAt >= this.cooldownMs
    )
      return "HALF_OPEN";
    return this.state;
  }

  /** Throws CIRCUIT_OPEN when requests are not allowed right now. */
  before(provider: string): void {
    const s = this.current;
    if (s === "OPEN")
      throw new AiError("CIRCUIT_OPEN", `${provider} circuit open`);
    if (s === "HALF_OPEN") {
      if (this.trialInFlight)
        throw new AiError("CIRCUIT_OPEN", `${provider} circuit half-open`);
      this.state = "HALF_OPEN";
      this.trialInFlight = true;
    }
  }

  success(): void {
    this.failures = 0;
    this.trialInFlight = false;
    this.state = "CLOSED";
  }

  failure(): void {
    this.trialInFlight = false;
    this.failures += 1;
    if (this.state === "HALF_OPEN" || this.failures >= this.failureThreshold) {
      this.state = "OPEN";
      this.openedAt = this.clock.now();
    }
  }

  /** A request that ended without telling us anything about provider health (e.g. cancelled). */
  neutral(): void {
    this.trialInFlight = false;
    if (this.state === "HALF_OPEN") {
      this.state = "OPEN";
    }
  }
}
