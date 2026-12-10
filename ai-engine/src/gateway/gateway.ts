import { AiError } from "./errors.js";
import {
  CircuitBreaker,
  RateLimiter,
  Semaphore,
  backoffMs,
  systemClock,
  type Clock,
} from "./resilience.js";
import {
  agentOutputSchema,
  canonicalJson,
  estimateTokens,
  sha256,
  toProviderSchema,
  validateAgentOutput,
  type AgentOutputName,
} from "./schema.js";
import {
  EMPTY_USAGE,
  type AdapterFactory,
  type ChatMessage,
  type ModelConfig,
  type ProviderAdapter,
  type ProviderConfig,
  type ProviderResponse,
  type Tier,
  type ToolCall,
  type ToolSpec,
  type Usage,
} from "./types.js";

/** Backend services the gateway needs (lease-bound to one job). */
export interface GatewayPort {
  revealKey(credentialId: string): Promise<string>;
  /** Throws AiError BUDGET_EXHAUSTED when the request would exceed a budget. */
  reserve(
    provider: string,
    model: string,
    promptTokens: number,
    maxOutputTokens: number,
  ): Promise<{ id: string }>;
  settle(
    reservationId: string,
    provider: string,
    model: string,
    usage: Usage,
    latencyMs: number,
    attemptId?: string,
  ): Promise<{ costMicros: number }>;
  release(reservationId: string): Promise<void>;
  cacheGet(
    key: string,
  ): Promise<{ provider: string; model: string; value: unknown } | null>;
  cachePut(
    key: string,
    provider: string,
    model: string,
    value: unknown,
    usage: Usage,
  ): Promise<void>;
}

export interface ToolResult {
  content: string;
  isError?: boolean;
}

export interface GenerateRequest {
  agent: string;
  tier: Tier;
  system: string;
  prompt: string;
  output: AgentOutputName;
  maxOutputTokens: number;
  preferredProvider?: string;
  preferredModel?: string;
  tools?: ToolSpec[];
  /** Executes a tool call after the caller's permission check. Required when tools are given. */
  executeTool?: (call: ToolCall) => Promise<ToolResult>;
  /** Upper bound of model turns in a tool loop. */
  maxTurns?: number;
  attemptId?: string;
  signal: AbortSignal;
  /** Use the project response cache (ignored for tool loops). Default true. */
  cache?: boolean;
  onEvent?: (event: GatewayEvent) => void;
}

export type GatewayEvent =
  | {
      type: "retry";
      provider: string;
      model: string;
      attempt: number;
      delayMs: number;
      code: string;
    }
  | { type: "fallback"; from: string; to: string; code: string }
  | { type: "cache_hit"; provider: string; model: string };

export interface GenerateResult<T> {
  value: T;
  provider: string;
  model: string;
  usage: Usage;
  costMicros: number;
  cached: boolean;
  requests: number;
}

export interface GatewayOptions {
  providers: ProviderConfig[];
  fallbackEnabled: boolean;
  adapterFactory: AdapterFactory;
  port: GatewayPort;
  registry?: ProviderRegistry;
  clock?: Clock;
  random?: () => number;
  maxRetries?: number;
  baseBackoffMs?: number;
  maxBackoffMs?: number;
}

/** Process-wide per-provider limits and health, shared by every job and agent of this worker. */
export class ProviderRegistry {
  private readonly entries = new Map<
    string,
    {
      breaker: CircuitBreaker;
      limiter: RateLimiter;
      semaphore: Semaphore;
      key: string;
    }
  >();

  constructor(private readonly clock: Clock = systemClock) {}

  get(p: ProviderConfig): {
    breaker: CircuitBreaker;
    limiter: RateLimiter;
    semaphore: Semaphore;
  } {
    const key = `${p.maxConcurrency}/${p.requestsPerMinute}`;
    const existing = this.entries.get(p.providerKey);
    if (existing && existing.key === key) return existing;
    const entry = {
      breaker: existing?.breaker ?? new CircuitBreaker(5, 30_000, this.clock),
      limiter: new RateLimiter(p.requestsPerMinute, this.clock),
      semaphore: new Semaphore(p.maxConcurrency),
      key,
    };
    this.entries.set(p.providerKey, entry);
    return entry;
  }
}

const TIER_ORDER: Record<Tier, Tier[]> = {
  FAST: ["FAST", "BALANCED", "DEEP"],
  BALANCED: ["BALANCED", "DEEP", "FAST"],
  DEEP: ["DEEP", "BALANCED", "FAST"],
};

/**
 * Provider-independent AI gateway for one job. Agents ask for a tier and a structured output; the gateway picks
 * the provider/model from configuration, enforces budgets, limits and retries, validates the output and records
 * usage. Fallback goes only to providers the backend returned for this job (enabled, approved for data sharing,
 * allowed by the project policy) and only when the project enabled fallback.
 */
export class AiGateway {
  private readonly adapters = new Map<string, Promise<ProviderAdapter>>();
  private readonly inflight = new Map<
    string,
    Promise<GenerateResult<unknown>>
  >();
  private readonly clock: Clock;
  private readonly registry: ProviderRegistry;
  private readonly random: () => number;
  private readonly maxRetries: number;
  private readonly baseBackoffMs: number;
  private readonly maxBackoffMs: number;

  constructor(private readonly opts: GatewayOptions) {
    this.clock = opts.clock ?? systemClock;
    this.registry = opts.registry ?? new ProviderRegistry(this.clock);
    this.random = opts.random ?? Math.random;
    this.maxRetries = opts.maxRetries ?? 3;
    this.baseBackoffMs = opts.baseBackoffMs ?? 1_000;
    this.maxBackoffMs = opts.maxBackoffMs ?? 30_000;
  }

  /** Providers in the order they would be tried for a request. */
  candidates(preferred?: string): ProviderConfig[] {
    const all = this.opts.providers;
    if (all.length === 0) return [];
    const first = all.find((p) => p.providerKey === preferred) ?? all[0];
    if (!first) return [];
    if (!this.opts.fallbackEnabled) return [first];
    return [first, ...all.filter((p) => p !== first)];
  }

  async generate<T>(req: GenerateRequest): Promise<GenerateResult<T>> {
    const providers = this.candidates(req.preferredProvider);
    if (providers.length === 0)
      throw new AiError(
        "NO_PROVIDER",
        "No enabled, approved and allowed AI provider with an active API key for this project",
      );
    let lastError: AiError | undefined;
    for (const [i, provider] of providers.entries()) {
      const model = pickModel(provider, req.tier, req.preferredModel);
      if (!model) {
        lastError = new AiError(
          "NO_PROVIDER",
          `${provider.providerKey} has no model for ${req.tier}`,
        );
        continue;
      }
      try {
        return await this.generateOn<T>(provider, model, req);
      } catch (err) {
        const e =
          err instanceof AiError
            ? err
            : new AiError("NETWORK", "unexpected provider failure");
        if (!e.allowsFallback || i === providers.length - 1) throw e;
        lastError = e;
        const next = providers[i + 1];
        if (next)
          req.onEvent?.({
            type: "fallback",
            from: provider.providerKey,
            to: next.providerKey,
            code: e.code,
          });
      }
    }
    throw lastError ?? new AiError("NO_PROVIDER", "No AI provider available");
  }

  private async generateOn<T>(
    provider: ProviderConfig,
    model: ModelConfig,
    req: GenerateRequest,
  ): Promise<GenerateResult<T>> {
    const schema = agentOutputSchema(req.output);
    const useCache = req.cache !== false && !req.tools?.length;
    const cacheKey = sha256(
      canonicalJson({
        v: 1,
        provider: provider.providerKey,
        model: model.modelId,
        system: req.system,
        prompt: req.prompt,
        output: req.output,
        schema,
      }),
    );
    if (useCache) {
      const pending = this.inflight.get(cacheKey);
      if (pending) {
        // Identical request already in flight: share its answer; its usage is accounted to the first caller.
        const shared = (await pending) as GenerateResult<T>;
        return {
          ...shared,
          cached: true,
          usage: EMPTY_USAGE,
          costMicros: 0,
          requests: 0,
        };
      }
      const work = this.run<T>(provider, model, req, schema, cacheKey);
      this.inflight.set(cacheKey, work);
      try {
        return await work;
      } finally {
        this.inflight.delete(cacheKey);
      }
    }
    return this.run<T>(provider, model, req, schema);
  }

  private async run<T>(
    provider: ProviderConfig,
    model: ModelConfig,
    req: GenerateRequest,
    schema: Record<string, unknown>,
    cacheKey?: string,
  ): Promise<GenerateResult<T>> {
    if (cacheKey) {
      const hit = await this.opts.port.cacheGet(cacheKey);
      if (hit) {
        const checked = validateAgentOutput<T>(req.output, hit.value);
        if (checked.ok) {
          req.onEvent?.({
            type: "cache_hit",
            provider: hit.provider,
            model: hit.model,
          });
          return {
            value: checked.value,
            provider: hit.provider,
            model: hit.model,
            usage: EMPTY_USAGE,
            costMicros: 0,
            cached: true,
            requests: 0,
          };
        }
      }
    }
    const providerSchema = toProviderSchema(schema);
    const messages: ChatMessage[] = [{ role: "user", content: req.prompt }];
    const total: Usage = { ...EMPTY_USAGE };
    let cost = 0;
    let requests = 0;
    let repaired = false;
    const maxTurns = Math.max(1, Math.min(req.maxTurns ?? 6, 12));
    const maxOutput = Math.min(req.maxOutputTokens, model.maxOutputTokens);

    for (let turn = 0; turn < maxTurns + 1; turn++) {
      const res = await this.send(
        provider,
        model,
        req,
        messages,
        providerSchema,
        maxOutput,
      );
      requests += 1;
      add(total, res.response.usage);
      cost += res.costMicros;
      const r = res.response;
      if (r.stopReason === "refusal")
        throw new AiError(
          "REFUSED",
          `${provider.providerKey} declined the request`,
        );
      if (r.toolCalls.length > 0) {
        if (!req.executeTool || !req.tools?.length)
          throw new AiError(
            "TOOL_DENIED",
            "the model called a tool it was not offered",
          );
        if (turn >= maxTurns - 1)
          throw new AiError(
            "INVALID_OUTPUT",
            "tool loop exceeded its turn limit",
          );
        messages.push({
          role: "assistant",
          content: r.text,
          toolCalls: r.toolCalls,
          ...(r.providerContent ? { providerContent: r.providerContent } : {}),
        });
        for (const call of r.toolCalls) {
          const result = await req.executeTool(call);
          messages.push({
            role: "tool",
            toolCallId: call.id,
            name: call.name,
            content: result.content,
            ...(result.isError ? { isError: true } : {}),
          });
        }
        continue;
      }
      if (r.stopReason === "max_tokens")
        throw new AiError(
          "OUTPUT_TRUNCATED",
          "the answer exceeded the output token limit",
        );
      const parsed = parseJson(r.text);
      const checked =
        parsed === undefined
          ? ({
              ok: false,
              issues: [{ path: "", message: "not JSON" }],
            } as const)
          : validateAgentOutput<T>(req.output, parsed);
      if (checked.ok) {
        if (cacheKey)
          await this.opts.port.cachePut(
            cacheKey,
            provider.providerKey,
            model.modelId,
            checked.value,
            total,
          );
        return {
          value: checked.value,
          provider: provider.providerKey,
          model: model.modelId,
          usage: total,
          costMicros: cost,
          cached: false,
          requests,
        };
      }
      if (repaired)
        throw new AiError(
          "INVALID_OUTPUT",
          `output did not match ${req.output}: ${checked.issues
            .slice(0, 3)
            .map((i) => `${i.path || "/"} ${i.message}`)
            .join("; ")}`,
        );
      repaired = true;
      messages.push({ role: "assistant", content: r.text.slice(0, 20_000) });
      messages.push({
        role: "user",
        content:
          `The previous answer did not match the required JSON schema (${checked.issues
            .slice(0, 5)
            .map((i) => `${i.path || "/"} ${i.message}`)
            .join("; ")}). ` +
          "Reply again with only the corrected JSON document.",
      });
    }
    throw new AiError(
      "INVALID_OUTPUT",
      "no valid answer within the turn limit",
    );
  }

  /** One provider request with budget reservation, limits, circuit breaker and bounded retries. */
  private async send(
    provider: ProviderConfig,
    model: ModelConfig,
    req: GenerateRequest,
    messages: ChatMessage[],
    providerSchema: Record<string, unknown>,
    maxOutput: number,
  ): Promise<{ response: ProviderResponse; costMicros: number }> {
    const { breaker, limiter, semaphore } = this.registry.get(provider);
    const adapter = await this.adapter(provider);
    const promptTokens = estimateTokens(
      req.system +
        JSON.stringify(messages) +
        (req.tools ? JSON.stringify(req.tools) : ""),
    );
    if (promptTokens + maxOutput > model.contextWindowTokens)
      throw new AiError(
        "BAD_REQUEST",
        "prompt exceeds the model's context window",
      );
    for (let attempt = 0; ; attempt++) {
      if (req.signal.aborted)
        throw new AiError("CANCELLED", "request cancelled");
      breaker.before(provider.providerKey);
      let reservation: { id: string };
      try {
        reservation = await this.opts.port.reserve(
          provider.providerKey,
          model.modelId,
          promptTokens,
          maxOutput,
        );
      } catch (err) {
        // Nothing was sent: the provider's health is unknown (e.g. budget exhausted).
        breaker.neutral();
        throw err;
      }
      let release: (() => void) | undefined;
      let settled = false;
      const started = this.clock.now();
      try {
        await limiter.take(req.signal);
        release = await semaphore.acquire(req.signal);
        const response = await adapter.send({
          model: model.modelId,
          system: req.system,
          messages,
          maxOutputTokens: maxOutput,
          outputSchema: { name: req.output, schema: providerSchema },
          ...(req.tools?.length ? { tools: req.tools } : {}),
          cacheSystemPrompt: true,
          timeoutMs: provider.requestTimeoutMs,
          signal: req.signal,
        });
        breaker.success();
        // The provider has billed this request: never release the reservation or retry from here on. If usage
        // cannot be recorded, the reservation keeps counting until its TTL and the task fails without retrying.
        settled = true;
        try {
          const { costMicros } = await this.opts.port.settle(
            reservation.id,
            provider.providerKey,
            model.modelId,
            response.usage,
            this.clock.now() - started,
            req.attemptId,
          );
          return { response, costMicros };
        } catch {
          throw new AiError("BACKEND_ERROR", "AI usage could not be recorded");
        }
      } catch (err) {
        const e =
          err instanceof AiError
            ? err
            : new AiError("NETWORK", "unexpected provider failure");
        if (e.code === "CANCELLED") breaker.neutral();
        else if (e.providerFault) breaker.failure();
        else if (e.code !== "BUDGET_EXHAUSTED") breaker.neutral();
        if (e.code === "RATE_LIMITED")
          limiter.penalize(e.retryAfterMs ?? this.baseBackoffMs);
        if (!e.retryable || attempt >= this.maxRetries) throw e;
        const delay = backoffMs(
          attempt,
          this.baseBackoffMs,
          this.maxBackoffMs,
          e.retryAfterMs,
          this.random,
        );
        req.onEvent?.({
          type: "retry",
          provider: provider.providerKey,
          model: model.modelId,
          attempt: attempt + 1,
          delayMs: delay,
          code: e.code,
        });
        release?.();
        release = undefined;
        await this.opts.port.release(reservation.id);
        settled = true;
        await this.clock.sleep(delay, req.signal);
      } finally {
        release?.();
        // Best effort: must not mask the original error; an unreleased reservation stops counting after the
        // backend's reservation TTL.
        if (!settled)
          await this.opts.port.release(reservation.id).catch(() => undefined);
      }
    }
  }

  private adapter(provider: ProviderConfig): Promise<ProviderAdapter> {
    let a = this.adapters.get(provider.providerKey);
    if (!a) {
      a = this.opts.port
        .revealKey(provider.credentialId)
        .then((key) => this.opts.adapterFactory(provider.adapter, key));
      this.adapters.set(provider.providerKey, a);
      a.catch(() => this.adapters.delete(provider.providerKey));
    }
    return a;
  }
}

export function pickModel(
  provider: ProviderConfig,
  tier: Tier,
  preferredModel?: string,
): ModelConfig | undefined {
  if (preferredModel) {
    const exact = provider.models.find((m) => m.modelId === preferredModel);
    if (exact) return exact;
  }
  for (const t of TIER_ORDER[tier]) {
    const m = provider.models.find((x) => x.tier === t);
    if (m) return m;
  }
  return undefined;
}

/** Parses a JSON answer, tolerating a surrounding Markdown code fence. */
export function parseJson(text: string): unknown {
  const trimmed = text.trim();
  const fenced = /^```(?:json)?\s*([\s\S]*?)\s*```$/i.exec(trimmed);
  const body = fenced?.[1] ?? trimmed;
  if (!body) return undefined;
  try {
    return JSON.parse(body) as unknown;
  } catch {
    return undefined;
  }
}

function add(total: Usage, u: Usage): void {
  total.inputTokens += u.inputTokens;
  total.outputTokens += u.outputTokens;
  total.cacheReadTokens += u.cacheReadTokens;
  total.cacheWriteTokens += u.cacheWriteTokens;
}
