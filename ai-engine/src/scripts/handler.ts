import type { WorkerEvent } from "@qai/contracts";
import {
  BackendError,
  PermanentJobError,
  type HandlerResult,
  type JobContext,
  type JobHandler,
} from "@qai/worker-runtime";
import { AGENTS } from "../agents/definitions.js";
import { PROMPT_VERSION, systemPrompt, userPrompt } from "../agents/prompts.js";
import { AiError } from "../gateway/errors.js";
import { AiGateway, ProviderRegistry } from "../gateway/gateway.js";
import { systemClock, type Clock } from "../gateway/resilience.js";
import { contentHash } from "../gateway/schema.js";
import type { AdapterFactory, Tier } from "../gateway/types.js";
import { JobRuntime } from "../runtime.js";

export interface ScriptAuthorDeps {
  adapterFactory: AdapterFactory;
  registry: ProviderRegistry;
  clock?: Clock;
}

const AGENT = "script-authoring" as const;
/** Cases per model call: keeps each prompt inside the agent's input budget and each answer inside its output limit. */
export const CHUNK = 10;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

type AiStatus = "USED" | "NO_PROVIDER" | "BUDGET_EXHAUSTED" | "FAILED";

interface AuthorCase {
  case: Record<string, unknown> & { id: string };
  diagnostics?: unknown[];
}
interface AuthorContext {
  runId: string;
  attempt: number;
  cases: AuthorCase[];
  provider?: string;
  model?: string;
}

/** The parts of a case the model needs (ids, behaviour, evidence) and the diagnostics of its previous attempt. */
export function promptCase(item: AuthorCase): Record<string, unknown> {
  const c = item.case;
  const pick = (k: string) => (c[k] === undefined ? {} : { [k]: c[k] });
  return {
    ...pick("id"),
    ...pick("key"),
    ...pick("title"),
    ...pick("category"),
    ...pick("intent"),
    ...pick("requiredRole"),
    ...pick("preconditions"),
    ...pick("steps"),
    ...pick("expectedResults"),
    ...pick("testData"),
    ...pick("evidence"),
    ...(item.diagnostics?.length
      ? { previousAttemptDiagnostics: item.diagnostics.slice(0, 20) }
      : {}),
  };
}

/** Bodies of asked cases only (one per case, bounded size); everything else in the output is ignored. */
export function acceptedBodies(
  output: unknown,
  asked: ReadonlySet<string>,
): Array<{ caseId: string; body: string }> {
  const bodies = (output as { bodies?: unknown } | undefined)?.bodies;
  if (!Array.isArray(bodies)) return [];
  const seen = new Set<string>();
  const out: Array<{ caseId: string; body: string }> = [];
  for (const raw of bodies) {
    const b = raw as { caseId?: unknown; body?: unknown };
    if (typeof b.caseId !== "string" || typeof b.body !== "string") continue;
    const id = b.caseId.toLowerCase();
    if (
      !UUID.test(id) ||
      !asked.has(id) ||
      seen.has(id) ||
      !b.body.trim() ||
      b.body.length > 20_000
    )
      continue;
    seen.add(id);
    out.push({ caseId: id, body: b.body });
  }
  return out;
}

/** script.author: the script-authoring agent writes test bodies; the automation engine validates them next. */
export function scriptAuthorHandler(deps: ScriptAuthorDeps): JobHandler {
  return (ctx) => new Authoring(ctx, deps).run();
}

class Authoring {
  private readonly clock: Clock;
  private readonly base: string;

  constructor(
    private readonly ctx: JobContext,
    private readonly deps: ScriptAuthorDeps,
  ) {
    this.clock = deps.clock ?? systemClock;
    if (!ctx.job.projectId)
      throw new PermanentJobError(
        "PROJECT_REQUIRED",
        "Script jobs must belong to a project",
      );
    this.base = `/internal/v1/scripts/jobs/${encodeURIComponent(ctx.job.id)}`;
  }

  private async call(
    method: "GET" | "POST",
    path: string,
    body?: unknown,
  ): Promise<unknown> {
    try {
      const res = await this.ctx.backend.workerRequest(
        method,
        this.base + path,
        this.ctx.workerId,
        this.ctx.correlationId,
        body,
      );
      return res.body;
    } catch (err) {
      if (
        err instanceof BackendError &&
        err.status >= 400 &&
        err.status < 500 &&
        err.status !== 429
      )
        throw new PermanentJobError(
          `SCRIPTS_${err.status}`,
          `Backend rejected ${method} ${path}: ${err.message}`.slice(0, 500),
        );
      throw err;
    }
  }

  private async event(
    eventType: string,
    severity: WorkerEvent["severity"],
    message: string,
    runId: string,
    metadata?: Record<string, unknown>,
  ): Promise<void> {
    await this.ctx.emitEvent({
      eventType,
      stage: "SCRIPT_GENERATION",
      severity,
      message: message.slice(0, 2000),
      agentId: AGENT,
      ...(UUID.test(runId) ? { runId } : {}),
      ...(metadata ? { metadata } : {}),
    });
  }

  async run(): Promise<HandlerResult> {
    const context = (await this.call("GET", "/author-context")) as
      AuthorContext | undefined;
    if (!context || !Array.isArray(context.cases))
      throw new PermanentJobError("INVALID_CONTEXT", "Invalid author context");
    const cases = context.cases.filter(
      (c) => c?.case && typeof c.case.id === "string" && UUID.test(c.case.id),
    );
    const { bodies, ai, gaps } = await this.author(context, cases);
    if (this.ctx.signal.aborted)
      return {
        result: { bodies: bodies.length, ai },
        checkpoint: { recoverable: true },
      };
    await this.call("POST", "/bodies", { bodies, ai });
    await this.event(
      "script.authoring_answered",
      ai === "USED" ? "INFO" : "WARN",
      `Script-authoring agent wrote ${bodies.length} of ${cases.length} test bodies` +
        (gaps ? `; ${gaps} left as gaps` : ""),
      context.runId,
      { ai, bodies: bodies.length, gaps },
    );
    return {
      outcome: ai === "USED" ? "SUCCEEDED" : "PARTIALLY_SUCCEEDED",
      result: { bodies: bodies.length, cases: cases.length, gaps, ai },
    };
  }

  private async author(
    context: AuthorContext,
    cases: AuthorCase[],
  ): Promise<{
    bodies: Array<{ caseId: string; body: string }>;
    ai: AiStatus;
    gaps: number;
  }> {
    if (!cases.length) return { bodies: [], ai: "USED", gaps: 0 };
    const rt = new JobRuntime(
      this.ctx.backend,
      this.ctx.job.id,
      this.ctx.job.projectId!,
      this.ctx.workerId,
      this.ctx.correlationId,
    );
    const config = await rt.config();
    const override = config.agentOverrides?.[AGENT];
    if (!config.providers.length || override?.enabled === false) {
      await this.event(
        "script.authoring_skipped",
        "WARN",
        override?.enabled === false
          ? "The script-authoring agent is disabled for this project; cases without a deterministic rendering stay manual"
          : "No enabled, approved and allowed AI provider with an active API key is available; cases without a deterministic rendering stay manual",
        context.runId,
      );
      return { bodies: [], ai: "NO_PROVIDER", gaps: 0 };
    }
    const gateway = new AiGateway({
      providers: config.providers,
      fallbackEnabled: config.fallbackEnabled,
      adapterFactory: this.deps.adapterFactory,
      port: rt,
      registry: this.deps.registry,
      clock: this.clock,
    });
    const bodies: Array<{ caseId: string; body: string }> = [];
    let gaps = 0;
    let failed = 0;
    let chunks = 0;
    for (let i = 0; i < cases.length && !this.ctx.signal.aborted; i += CHUNK) {
      const chunk = cases.slice(i, i + CHUNK);
      chunks++;
      const r = await this.runChunk(
        `${AGENT}.b${i / CHUNK}`,
        chunk,
        context,
        rt,
        gateway,
        override ?? undefined,
      );
      if (r.output) {
        const asked = new Set(chunk.map((c) => c.case.id.toLowerCase()));
        bodies.push(...acceptedBodies(r.output, asked));
        const g = (r.output as { gaps?: unknown }).gaps;
        gaps += Array.isArray(g) ? g.length : 0;
      } else failed++;
      if (r.code === "BUDGET_EXHAUSTED")
        return { bodies, ai: "BUDGET_EXHAUSTED", gaps };
      if (r.code === "NO_PROVIDER" || r.code === "AUTHENTICATION")
        return { bodies, ai: bodies.length ? "USED" : "FAILED", gaps };
      this.ctx.reportProgress({
        phase: "authoring",
        cases: cases.length,
        done: Math.min(cases.length, i + CHUNK),
        bodies: bodies.length,
      });
    }
    return { bodies, ai: failed === chunks ? "FAILED" : "USED", gaps };
  }

  private async runChunk(
    taskKey: string,
    chunk: AuthorCase[],
    context: AuthorContext,
    rt: JobRuntime,
    gateway: AiGateway,
    override?: { tier?: string | null; maxOutputTokens?: number | null },
  ): Promise<{ output?: unknown; code?: string }> {
    const def = AGENTS[AGENT];
    const tier = (override?.tier as Tier | undefined) ?? def.tier;
    const maxOutputTokens = Math.min(
      override?.maxOutputTokens ?? def.limits.maxOutputTokens,
      def.limits.maxOutputTokens,
    );
    const system = systemPrompt(def);
    const prompt = userPrompt(def, {
      objective: `Write Playwright test bodies for these ${chunk.length} approved test cases (round ${context.attempt}).`,
      categories: [],
      context: {},
      inputs: { cases: chunk.map(promptCase) },
      upstream: {},
    });
    const inputHash = contentHash({
      v: PROMPT_VERSION,
      agent: AGENT,
      tier,
      system,
      prompt,
      maxOutputTokens,
    });
    const task = {
      agentType: AGENT,
      kind: "AGENT",
      dependsOn: [] as string[],
      attempt: 0,
      maxAttempts: def.limits.maxAttempts,
      inputTokens: 0,
      outputTokens: 0,
      costMicros: 0,
    };
    const startedAt = new Date(this.clock.now()).toISOString();
    // Unchanged cases and diagnostics: reuse the validated answer (no new cost, same bodies).
    const reused = await rt.reusable(AGENT, inputHash);
    if (reused) {
      await rt.saveTask(taskKey, {
        ...task,
        state: "SUCCEEDED",
        inputHash,
        output: reused,
        startedAt,
        finishedAt: startedAt,
      });
      return { output: reused };
    }
    await rt.saveTask(taskKey, {
      ...task,
      state: "RUNNING",
      inputHash,
      startedAt,
    });
    let last: AiError | undefined;
    for (let attempt = 1; attempt <= def.limits.maxAttempts; attempt++) {
      const attemptId = await rt.startAttempt(taskKey, attempt);
      try {
        const res = await gateway.generate<Record<string, unknown>>({
          agent: AGENT,
          tier,
          system,
          prompt,
          output: def.output,
          maxOutputTokens,
          ...(context.provider ? { preferredProvider: context.provider } : {}),
          ...(context.model ? { preferredModel: context.model } : {}),
          attemptId,
          signal: this.ctx.signal,
        });
        await rt.finishAttempt(attemptId, "SUCCEEDED");
        await rt.saveTask(taskKey, {
          ...task,
          state: "SUCCEEDED",
          inputHash,
          output: res.value,
          attempt,
          provider: res.provider,
          model: res.model,
          inputTokens: res.usage.inputTokens + res.usage.cacheReadTokens,
          outputTokens: res.usage.outputTokens,
          costMicros: res.costMicros,
          startedAt,
          finishedAt: new Date(this.clock.now()).toISOString(),
        });
        return { output: res.value };
      } catch (err) {
        last =
          err instanceof AiError
            ? err
            : new AiError("BACKEND_ERROR", "agent task failed");
        const cancelled = last.code === "CANCELLED" || this.ctx.signal.aborted;
        await rt.finishAttempt(attemptId, cancelled ? "CANCELLED" : "FAILED", {
          code: last.code,
          message: last.message,
        });
        if (
          cancelled ||
          ["BUDGET_EXHAUSTED", "NO_PROVIDER", "AUTHENTICATION"].includes(
            last.code,
          )
        )
          break;
      }
    }
    const cancelled = last?.code === "CANCELLED" || this.ctx.signal.aborted;
    const error = {
      code: last?.code ?? "FAILED",
      message: last?.message ?? "failed",
    };
    await rt.saveTask(taskKey, {
      ...task,
      state: cancelled ? "CANCELLED" : "FAILED",
      inputHash,
      error,
      attempt: def.limits.maxAttempts,
      startedAt,
      finishedAt: new Date(this.clock.now()).toISOString(),
    });
    await this.event(
      "agent.task_failed",
      "WARN",
      `${def.title} failed for ${chunk.length} cases (${error.code})`,
      context.runId,
      { code: error.code },
    );
    return { code: error.code };
  }
}
