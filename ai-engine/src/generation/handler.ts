import type { AgentType, WorkerEvent } from "@qai/contracts";
import {
  PermanentJobError,
  type HandlerResult,
  type JobContext,
  type JobHandler,
} from "@qai/worker-runtime";
import { AGENTS, GENERATION_AGENTS } from "../agents/definitions.js";
import { PROMPT_VERSION, systemPrompt, userPrompt } from "../agents/prompts.js";
import { AiError } from "../gateway/errors.js";
import { AiGateway, ProviderRegistry } from "../gateway/gateway.js";
import { systemClock, type Clock } from "../gateway/resilience.js";
import { contentHash } from "../gateway/schema.js";
import type { AdapterFactory, Tier } from "../gateway/types.js";
import { JobRuntime } from "../runtime.js";
import { evidenceDrafts, selectDrafts } from "./rules.js";
import {
  addTotals,
  ZERO_TOTALS,
  type Basis,
  type Draft,
  type DraftContent,
  type GenerationContext,
  type Totals,
} from "./types.js";

export interface GenerationDeps {
  adapterFactory: AdapterFactory;
  registry: ProviderRegistry;
  clock?: Clock;
}

const BATCH = 100;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const BASES = new Set<Basis>(["OBSERVED", "DOCUMENTED", "INFERRED", "UNKNOWN"]);

/** Design agents per requested category (the backend maps categories the same way in its docs). */
const CATEGORY_AGENTS: Record<string, AgentType[]> = {
  UI: ["ui-rendering-design"],
  FUNCTIONAL: ["ui-functionality-design"],
  SMOKE: ["ui-functionality-design"],
  REGRESSION: ["ui-functionality-design"],
  NEGATIVE: ["ui-functionality-design"],
  BOUNDARY: ["ui-functionality-design"],
  API: ["api-test-design"],
  INTEGRATION: ["integration-test-design"],
  SECURITY: ["security-test-design"],
  ACCESSIBILITY: ["accessibility-test-design"],
  VISUAL: ["visual-regression-design"],
  PERFORMANCE: ["performance-test-design"],
  END_TO_END: ["e2e-workflow-design"],
};

/** The agents a run activates: the requested ones, else those of the requested categories, else what the evidence supports. */
export function selectAgents(ctx: GenerationContext): AgentType[] {
  const req = ctx.request;
  const valid = (a: unknown): a is AgentType =>
    typeof a === "string" &&
    (GENERATION_AGENTS as readonly string[]).includes(a);
  let wanted: AgentType[];
  if (req.agents?.length) wanted = req.agents.filter(valid);
  else if (req.categories?.length)
    wanted = req.categories.flatMap((c) => CATEGORY_AGENTS[c] ?? []);
  else {
    wanted = [];
    if (ctx.pages.length)
      wanted.push("ui-rendering-design", "ui-functionality-design");
    if (ctx.endpoints.length) wanted.push("api-test-design");
    if (ctx.requirements.length) wanted.push("e2e-workflow-design");
  }
  return GENERATION_AGENTS.filter((a) => wanted.includes(a));
}

/** Maps a validated TestCaseDraftsOutput to drafts (empty strings of the all-required output become absent). */
export function mapAgentOutput(
  agent: AgentType,
  output: unknown,
  ctx: GenerationContext,
): Draft[] {
  const drafts = (output as { drafts?: unknown[] } | undefined)?.drafts;
  if (!Array.isArray(drafts)) return [];
  const modules = new Set(ctx.modules.map((m) => m.id));
  const opt = (s: unknown): string | undefined =>
    typeof s === "string" && s.trim() ? s.trim() : undefined;
  const basis = (b: unknown): Basis =>
    BASES.has(b as Basis) ? (b as Basis) : "UNKNOWN";
  const strings = (v: unknown): string[] =>
    Array.isArray(v)
      ? v.filter((s): s is string => typeof s === "string" && !!s.trim())
      : [];
  const out: Draft[] = [];
  for (const raw of drafts) {
    const d = raw as Record<string, unknown>;
    const moduleId = opt(d["moduleId"]);
    const content: DraftContent = {
      title: String(d["title"] ?? ""),
      description: opt(d["description"]),
      intent: opt(d["intent"]),
      category: String(d["category"] ?? ""),
      subcategory: String(d["subcategory"] ?? ""),
      priority: String(d["priority"] ?? ""),
      severity: String(d["severity"] ?? ""),
      tags: strings(d["tags"]),
      preconditions: strings(d["preconditions"]),
      testData: (Array.isArray(d["testData"]) ? d["testData"] : []).map((t) => {
        const x = t as Record<string, unknown>;
        return {
          name: String(x["name"] ?? ""),
          description: String(x["description"] ?? ""),
          ...(x["sensitive"] === true ? { sensitive: true } : {}),
        };
      }),
      steps: (Array.isArray(d["steps"]) ? d["steps"] : []).map((s) => {
        const x = s as Record<string, unknown>;
        const expected = opt(x["expected"]);
        return expected
          ? {
              action: String(x["action"] ?? ""),
              expected,
              basis: basis(x["basis"]),
            }
          : { action: String(x["action"] ?? "") };
      }),
      expectedResults: (Array.isArray(d["expectedResults"])
        ? d["expectedResults"]
        : []
      ).map((e) => {
        const x = e as Record<string, unknown>;
        return { text: String(x["text"] ?? ""), basis: basis(x["basis"]) };
      }),
      evidenceRefs: (Array.isArray(d["evidenceRefs"]) ? d["evidenceRefs"] : [])
        .map((r) => r as Record<string, unknown>)
        .filter((r) => typeof r["id"] === "string" && UUID.test(r["id"]))
        .map((r) => ({ kind: String(r["kind"]), id: String(r["id"]) })),
      requiredRole: opt(d["requiredRole"]),
      environmentRestrictions: strings(d["environmentRestrictions"]),
      mutationRisk:
        (d["mutationRisk"] as DraftContent["mutationRisk"]) ?? "NONE",
      automationFeasibility:
        (d["automationFeasibility"] as DraftContent["automationFeasibility"]) ??
        "PARTIAL",
      confidence: (d["confidence"] as DraftContent["confidence"]) ?? "LOW",
      dependencies: strings(d["dependencies"]),
      assumptions: strings(d["assumptions"]),
    };
    out.push({
      ...(moduleId && modules.has(moduleId) ? { moduleId } : {}),
      agent,
      content,
    });
  }
  return out;
}

/** generation.test-cases: evidence rules always, design agents when AI is requested and a provider is usable. */
export function generationHandler(deps: GenerationDeps): JobHandler {
  return (ctx) => new Generation(ctx, deps).run();
}

class Generation {
  private readonly clock: Clock;
  private readonly base: string;
  private totals: Totals = { ...ZERO_TOTALS };
  private submitted = 0;

  constructor(
    private readonly ctx: JobContext,
    private readonly deps: GenerationDeps,
  ) {
    this.clock = deps.clock ?? systemClock;
    if (!ctx.job.projectId)
      throw new PermanentJobError(
        "PROJECT_REQUIRED",
        "Generation jobs must belong to a project",
      );
    this.base = `/internal/v1/generation/jobs/${encodeURIComponent(ctx.job.id)}`;
  }

  private async call(
    method: "GET" | "POST",
    path: string,
    body?: unknown,
  ): Promise<unknown> {
    const res = await this.ctx.backend.workerRequest(
      method,
      this.base + path,
      this.ctx.workerId,
      this.ctx.correlationId,
      body,
    );
    return res.body;
  }

  private async event(
    eventType: string,
    severity: WorkerEvent["severity"],
    message: string,
    metadata?: Record<string, unknown>,
    agentId?: string,
  ): Promise<void> {
    await this.ctx.emitEvent({
      eventType,
      stage: "TEST_DESIGN",
      severity,
      message: message.slice(0, 2000),
      ...(metadata ? { metadata } : {}),
      ...(agentId ? { agentId } : {}),
    });
  }

  async run(): Promise<HandlerResult> {
    const context = (await this.call("GET", "/context")) as GenerationContext;
    if (
      !context ||
      !Array.isArray(context.pages) ||
      !Array.isArray(context.requirements)
    ) {
      throw new Error("invalid generation context");
    }
    const max = Math.max(1, context.maxCases);
    await this.event(
      "generation.started",
      "INFO",
      `Generating test cases from ${context.pages.length} pages, ${context.endpoints.length} endpoints and ${context.requirements.length} requirements`,
      {
        pages: context.pages.length,
        elements: context.elements.length,
        endpoints: context.endpoints.length,
        requirements: context.requirements.length,
        truncated: context.truncated,
      },
    );

    const rules = evidenceDrafts(context);
    const ruleDrafts = selectDrafts(rules.drafts, context.request, max);
    await this.submit(ruleDrafts);
    await this.event(
      "generation.rules_finished",
      "INFO",
      `Evidence rules proposed ${ruleDrafts.length} drafts`,
      { drafts: ruleDrafts.length, gaps: rules.gaps.length },
    );

    const agents: Array<{
      agent: string;
      state: string;
      drafts: number;
      code?: string;
    }> = [];
    let aiStatus = "NOT_REQUESTED";
    if (context.request.useAi !== false && !this.ctx.signal.aborted) {
      aiStatus = await this.runAgents(context, max, agents);
    }
    const aborted = this.ctx.signal.aborted;
    const failed = agents.some((a) => a.state === "FAILED");
    const message =
      `Generation ${aborted ? "stopped" : "finished"}: ${this.totals.created} created, ${this.totals.updated} updated, ` +
      `${this.totals.unchanged} unchanged, ${this.totals.duplicate} duplicates, ${this.totals.proposed} held for approval, ${this.totals.invalid} invalid`;
    await this.event("generation.finished", failed ? "WARN" : "INFO", message, {
      ...this.totals,
      ai: aiStatus,
    });
    const result = {
      totals: this.totals,
      submitted: this.submitted,
      ai: aiStatus,
      agents,
      gaps: rules.gaps,
      truncated: context.truncated,
    };
    if (aborted) return { result, checkpoint: { recoverable: true } };
    return {
      outcome:
        failed || aiStatus === "FAILED" ? "PARTIALLY_SUCCEEDED" : "SUCCEEDED",
      result,
    };
  }

  private async submit(drafts: Draft[]): Promise<void> {
    for (let i = 0; i < drafts.length && !this.ctx.signal.aborted; i += BATCH) {
      const batch = drafts.slice(i, i + BATCH);
      const res = (await this.call("POST", "/drafts", { drafts: batch })) as
        { totals?: Partial<Totals> } | undefined;
      this.totals = addTotals(this.totals, res?.totals ?? {});
      this.submitted += batch.length;
      this.ctx.reportProgress({
        phase: "submitting",
        submitted: this.submitted,
        ...this.totals,
      });
    }
  }

  /** Runs the selected design agents (bounded parallelism) and submits what each proposes. */
  private async runAgents(
    context: GenerationContext,
    max: number,
    report: Array<{
      agent: string;
      state: string;
      drafts: number;
      code?: string;
    }>,
  ): Promise<string> {
    const selected = selectAgents(context);
    if (!selected.length) return "NO_AGENTS";
    const rt = new JobRuntime(
      this.ctx.backend,
      this.ctx.job.id,
      this.ctx.job.projectId!,
      this.ctx.workerId,
      this.ctx.correlationId,
    );
    const config = await rt.config();
    if (!config.providers.length) {
      await this.event(
        "generation.ai_skipped",
        "WARN",
        "No enabled, approved and allowed AI provider with an active API key is available; only evidence rules were used",
      );
      return "NO_PROVIDER";
    }
    const gateway = new AiGateway({
      providers: config.providers,
      fallbackEnabled: config.fallbackEnabled,
      adapterFactory: this.deps.adapterFactory,
      port: rt,
      registry: this.deps.registry,
      clock: this.clock,
    });
    const agents = selected.filter(
      (a) => config.agentOverrides?.[a]?.enabled !== false,
    );
    const queue = [...agents];
    const workers = Math.max(
      1,
      Math.min(config.maxParallelAgents, 4, queue.length),
    );
    let budgetStop = false;
    const next = async (): Promise<void> => {
      for (
        let agent = queue.shift();
        agent && !this.ctx.signal.aborted && !budgetStop;
        agent = queue.shift()
      ) {
        const r = await this.runAgent(
          agent,
          context,
          rt,
          gateway,
          config.agentOverrides?.[agent],
        );
        if (r.code === "BUDGET_EXHAUSTED") budgetStop = true;
        if (r.output) {
          const room = Math.max(0, max - this.submitted);
          const drafts = mapAgentOutput(agent, r.output, context).slice(
            0,
            room,
          );
          await this.submit(drafts);
          report.push({ agent, state: r.state, drafts: drafts.length });
        } else {
          report.push({
            agent,
            state: r.state,
            drafts: 0,
            ...(r.code ? { code: r.code } : {}),
          });
        }
      }
    };
    await Promise.all(Array.from({ length: workers }, next));
    return budgetStop
      ? "BUDGET_EXHAUSTED"
      : report.every((a) => a.state === "FAILED")
        ? "FAILED"
        : "USED";
  }

  private async runAgent(
    agent: AgentType,
    context: GenerationContext,
    rt: JobRuntime,
    gateway: AiGateway,
    override?: { tier?: string | null; maxOutputTokens?: number | null } | null,
  ): Promise<{ state: string; output?: unknown; code?: string }> {
    const def = AGENTS[agent];
    const tier = (override?.tier as Tier | undefined) ?? def.tier;
    const maxOutputTokens = Math.min(
      override?.maxOutputTokens ?? def.limits.maxOutputTokens,
      def.limits.maxOutputTokens,
    );
    const req = context.request;
    const system = systemPrompt(def);
    const prompt = userPrompt(def, {
      objective: def.responsibilities,
      categories: req.categories ?? [],
      instruction:
        typeof req.sources?.["prompt"] === "string"
          ? (req.sources["prompt"] as string).slice(0, 8000)
          : undefined,
      url:
        typeof req.sources?.["url"] === "string"
          ? (req.sources["url"] as string)
          : undefined,
      context: {
        modules: context.modules,
        pages: context.pages,
        elements: context.elements,
        endpoints: context.endpoints,
        requirements: context.requirements,
        testCases: context.testCases,
      },
      inputs: {
        scenarioTypes: req.scenarioTypes ?? [],
        maxCases: context.maxCases,
      },
      upstream: {},
    });
    const inputHash = contentHash({
      v: PROMPT_VERSION,
      agent,
      tier,
      system,
      prompt,
      maxOutputTokens,
    });
    const task = {
      agentType: agent,
      kind: "AGENT",
      dependsOn: [] as string[],
      attempt: 0,
      maxAttempts: def.limits.maxAttempts,
      inputTokens: 0,
      outputTokens: 0,
      costMicros: 0,
    };
    const startedAt = new Date(this.clock.now()).toISOString();

    // Unchanged evidence and prompt: reuse the validated output, so a repeated run proposes the same drafts.
    const reused = await rt.reusable(agent, inputHash);
    if (reused) {
      await rt.saveTask(agent, {
        ...task,
        state: "SUCCEEDED",
        inputHash,
        output: reused,
        startedAt,
        finishedAt: startedAt,
      });
      await this.event(
        "agent.task_reused",
        "INFO",
        `${def.title}: input unchanged, previous validated output reused`,
        { agent },
        agent,
      );
      return { state: "SUCCEEDED", output: reused };
    }
    await rt.saveTask(agent, {
      ...task,
      state: "RUNNING",
      inputHash,
      startedAt,
    });
    await this.event(
      "agent.task_started",
      "INFO",
      `${def.title} started`,
      { agent, tier },
      agent,
    );
    let last: AiError | undefined;
    for (let attempt = 1; attempt <= def.limits.maxAttempts; attempt++) {
      const attemptId = await rt.startAttempt(agent, attempt);
      try {
        const res = await gateway.generate<Record<string, unknown>>({
          agent,
          tier,
          system,
          prompt,
          output: def.output,
          maxOutputTokens,
          preferredProvider: req.provider,
          preferredModel: req.model,
          attemptId,
          signal: this.ctx.signal,
        });
        await rt.finishAttempt(attemptId, "SUCCEEDED");
        await rt.saveTask(agent, {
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
        await this.event(
          "agent.task_succeeded",
          "INFO",
          `${def.title} finished${res.cached ? " (cached answer)" : ""}`,
          {
            agent,
            provider: res.provider,
            model: res.model,
            costMicros: res.costMicros,
          },
          agent,
        );
        return { state: "SUCCEEDED", output: res.value };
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
          last.code === "BUDGET_EXHAUSTED" ||
          last.code === "NO_PROVIDER" ||
          last.code === "AUTHENTICATION"
        )
          break;
      }
    }
    const cancelled = last?.code === "CANCELLED" || this.ctx.signal.aborted;
    const error = {
      code: last?.code ?? "FAILED",
      message: last?.message ?? "failed",
    };
    await rt.saveTask(agent, {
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
      `${def.title} failed (${error.code}); its scenarios were not generated`,
      { agent, code: error.code },
      agent,
    );
    return { state: cancelled ? "CANCELLED" : "FAILED", code: error.code };
  }
}
