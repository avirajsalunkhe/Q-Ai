import type {
  AgentType,
  OrchestratorPlan,
  TestCategory,
  WorkerEvent,
} from "@qai/contracts";
import {
  PermanentJobError,
  type HandlerResult,
  type JobContext,
  type JobHandler,
} from "@qai/worker-runtime";
import {
  AGENTS,
  isAgentType,
  type AgentDefinition,
} from "../agents/definitions.js";
import {
  compactCrawl,
  compactReport,
  type CompactCrawl,
} from "../agents/preprocess.js";
import {
  PROMPT_VERSION,
  systemPrompt,
  userPrompt,
  type PromptInput,
} from "../agents/prompts.js";
import { untrusted } from "../agents/untrusted.js";
import { AiError } from "../gateway/errors.js";
import {
  AiGateway,
  ProviderRegistry,
  type GatewayEvent,
  type ToolResult,
} from "../gateway/gateway.js";
import { systemClock, type Clock } from "../gateway/resilience.js";
import { contentHash } from "../gateway/schema.js";
import {
  EMPTY_USAGE,
  type AdapterFactory,
  type Tier,
  type ToolCall,
  type Usage,
} from "../gateway/types.js";
import {
  JobRuntime,
  type EngineConfig,
  type PersistedTask,
} from "../runtime.js";
import {
  CRAWL_TOOL_SCHEMA,
  runCrawl,
  runDiscovery,
  type CrawlDeps,
} from "../tools/crawl.js";
import type { PlanNode } from "./dag.js";
import { runGraph, type TaskOutcome, type UpstreamOutput } from "./executor.js";
import {
  acceptPlan,
  deterministicPlan,
  type DiscoveryOptions,
  type OrchestrationRequest,
  type PlanDecision,
} from "./planner.js";

export interface OrchestrationDeps {
  adapterFactory: AdapterFactory;
  registry: ProviderRegistry;
  clock?: Clock;
  /** Crawl poll interval (tests use a small value). */
  crawlPollMs?: number;
}

const CATEGORIES: ReadonlySet<string> = new Set([
  "FUNCTIONAL",
  "SMOKE",
  "REGRESSION",
  "UI",
  "API",
  "ACCESSIBILITY",
  "PERFORMANCE",
  "SECURITY",
  "NEGATIVE",
  "BOUNDARY",
  "END_TO_END",
  "INTEGRATION",
  "VISUAL",
]);

/** Errors after which another attempt of the same task cannot help. */
const FINAL_CODES = new Set([
  "NO_PROVIDER",
  "AUTHENTICATION",
  "BAD_REQUEST",
  "TOOL_DENIED",
  "BACKEND_ERROR",
]);

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const BROWSERS = new Set(["CHROMIUM", "FIREFOX", "WEBKIT"]);

/** Studio exploration options for application discovery (needs the environment; ignored otherwise). */
function discoveryOptions(
  payload: Record<string, unknown>,
): DiscoveryOptions | undefined {
  const env = payload["environmentId"];
  if (typeof env !== "string" || !UUID.test(env)) return undefined;
  const opts: DiscoveryOptions = {
    environmentId: env,
    mode: payload["mode"] === "MUTATION" ? "MUTATION" : "READ_ONLY",
  };
  const profile = payload["authProfileId"];
  if (typeof profile === "string" && UUID.test(profile))
    opts.authProfileId = profile;
  // Discovery maps the application once; the first requested browser is used (later phases run every browser).
  const browser = Array.isArray(payload["browsers"])
    ? payload["browsers"].find((b) => typeof b === "string" && BROWSERS.has(b))
    : undefined;
  if (browser) opts.browser = browser as DiscoveryOptions["browser"];
  const vp = payload["viewport"] as
    { width?: unknown; height?: unknown } | undefined;
  if (vp && Number.isInteger(vp.width) && Number.isInteger(vp.height)) {
    opts.viewport = { width: vp.width as number, height: vp.height as number };
  }
  if (typeof payload["headless"] === "boolean")
    opts.headless = payload["headless"];
  return opts;
}

/** Normalizes the job payload (Studio's exploration.run or a generic ai.orchestrate job). */
export function parseRequest(
  type: string,
  payload: Record<string, unknown>,
): OrchestrationRequest {
  const str = (v: unknown, max: number): string | undefined =>
    typeof v === "string" && v.trim() ? v.trim().slice(0, max) : undefined;
  const int = (v: unknown, min: number, max: number, dflt: number): number =>
    typeof v === "number" && Number.isInteger(v)
      ? Math.min(max, Math.max(min, v))
      : dflt;
  const categories = (
    Array.isArray(payload["categories"]) ? payload["categories"] : []
  ).filter(
    (c): c is TestCategory => typeof c === "string" && CATEGORIES.has(c),
  );
  const agents = (
    Array.isArray(payload["agents"]) ? payload["agents"] : []
  ).filter((a): a is AgentType => isAgentType(a) && a !== "orchestrator");
  const inputs = payload["inputs"];
  const depth = int(payload["explorationDepth"], 0, 5, 2);
  return {
    kind: type === "exploration.run" ? "exploration" : "generic",
    url: str(payload["url"], 2048),
    prompt: str(payload["prompt"] ?? payload["instruction"], 8000),
    categories: [...new Set(categories)],
    moduleName: str(payload["moduleName"], 200),
    agents: agents.length ? agents : undefined,
    inputs:
      inputs && typeof inputs === "object" && !Array.isArray(inputs)
        ? (inputs as Record<string, unknown>)
        : undefined,
    explorationDepth: depth,
    maxPages: int(payload["maxPages"], 1, 50, Math.min(50, 10 + depth * 10)),
    preferredProvider: str(payload["provider"], 64),
    preferredModel: str(payload["model"], 100),
    maxOutputTokens:
      typeof payload["maxTokens"] === "number"
        ? int(payload["maxTokens"], 256, 200_000, 16_000)
        : undefined,
    maxRunMinutes: int(payload["maxRunMinutes"], 1, 240, 60),
    discovery: discoveryOptions(payload),
  };
}

interface TaskSummary {
  key: string;
  agent: string;
  dependsOn: string[];
  state: string;
  provider?: string;
  model?: string;
  inputTokens: number;
  outputTokens: number;
  costMicros: number;
  reused?: boolean;
  error?: { code: string; message: string };
}

/** exploration.run / ai.orchestrate: the multi-agent orchestrator. */
export function orchestrationHandler(deps: OrchestrationDeps): JobHandler {
  return (ctx) => new Orchestration(ctx, deps).run();
}

class Orchestration {
  private readonly clock: Clock;
  private readonly rt: JobRuntime;
  private readonly req: OrchestrationRequest;
  private readonly summaries = new Map<string, TaskSummary>();
  private gateway!: AiGateway;
  private config!: EngineConfig;
  private crawl?: CompactCrawl;
  private context: Record<string, unknown> = {};
  private finished = 0;
  private total = 0;

  constructor(
    private readonly ctx: JobContext,
    private readonly deps: OrchestrationDeps,
  ) {
    this.clock = deps.clock ?? systemClock;
    const projectId = ctx.job.projectId;
    if (!projectId)
      throw new PermanentJobError(
        "PROJECT_REQUIRED",
        "AI jobs must belong to a project",
      );
    this.rt = new JobRuntime(
      ctx.backend,
      ctx.job.id,
      projectId,
      ctx.workerId,
      ctx.correlationId,
    );
    this.req = parseRequest(ctx.job.type, ctx.job.payload ?? {});
  }

  async run(): Promise<HandlerResult> {
    const { ctx, req } = this;
    if (req.kind === "exploration" && !req.url)
      throw new PermanentJobError(
        "URL_REQUIRED",
        "Exploration requests need a URL",
      );
    this.config = await this.rt.config();
    if (this.config.providers.length === 0) {
      await this.event(
        "orchestrator.no_provider",
        "AI_REQUEST",
        "ERROR",
        "No enabled, approved and allowed AI provider with an active API key is available for this project",
      );
      throw new PermanentJobError(
        "NO_AI_PROVIDER",
        "No usable AI provider for this project",
      );
    }
    this.gateway = new AiGateway({
      providers: this.config.providers,
      fallbackEnabled: this.config.fallbackEnabled,
      adapterFactory: this.deps.adapterFactory,
      port: this.rt,
      registry: this.deps.registry,
      clock: this.clock,
    });
    const signal = AbortSignal.any([
      ctx.signal,
      AbortSignal.timeout(req.maxRunMinutes * 60_000),
    ]);
    const persisted = await this.rt.tasks();
    // Recovery (worker restart, resume after pause): a persisted task graph is reused; finished tasks keep
    // their outputs and only unfinished ones run again. A crash before the graph was saved re-plans.
    const recovering = persisted.some((t) => t.agentType !== "orchestrator");
    await this.event(
      "orchestrator.started",
      "AGENT_TASK",
      "INFO",
      recovering
        ? `Resuming orchestration (${persisted.filter((t) => t.state === "SUCCEEDED").length} of ${persisted.length} tasks already done)`
        : "Orchestration started",
      {
        recovering,
        providers: this.config.providers.map((p) => p.providerKey),
      },
    );

    if (req.kind === "exploration" && req.url)
      await this.crawlTarget(req.url, recovering, signal);
    this.context = await this.rt.context();

    const decision = recovering
      ? this.recoveredPlan(persisted)
      : await this.plan(signal);
    const nodes = this.applyOverrides(decision.nodes);
    if (!recovering) {
      for (const n of nodes) await this.saveNode(n, "QUEUED");
    }
    this.total = nodes.length;
    const completed = new Map<string, unknown>();
    for (const t of persisted)
      if (
        t.state === "SUCCEEDED" &&
        t.output &&
        nodes.some((n) => n.key === t.taskKey)
      ) {
        completed.set(t.taskKey, t.output);
        this.finished += 1;
      }

    const graph = await runGraph({
      nodes,
      completed,
      concurrency: Math.max(1, Math.min(this.config.maxParallelAgents, 16)),
      signal,
      run: (node, upstream, s) => this.runTask(node, upstream, s),
      onSkip: async (node, reason) => {
        await this.saveNode(node, "CANCELLED", {
          error: { code: "DEPENDENCY_UNAVAILABLE", message: reason },
        });
        this.summary(node).state = "SKIPPED";
        await this.event(
          "agent.task_skipped",
          "AGENT_TASK",
          "WARN",
          `${AGENTS[node.agent].title} skipped: ${reason}`,
          { agent: node.agent },
          node.key,
        );
      },
      onCancel: async (node, reason) => {
        await this.saveNode(node, "CANCELLED", {
          error: { code: "CANCELLED", message: reason },
        });
        this.summary(node).state = "CANCELLED";
      },
    });
    for (const n of nodes) {
      const s = this.summary(n);
      const state = graph.states.get(n.key);
      if (state && s.state === "QUEUED") s.state = state;
      if (state === "SUCCEEDED" && completed.has(n.key)) s.reused = true;
    }

    const result = this.consolidate(decision, graph.outputs, graph.stoppedBy);
    if (ctx.signal.aborted) {
      // Cancel or pause: the worker reports the outcome; finished tasks are kept for resume.
      return {
        result,
        checkpoint: {
          recoverable: true,
          completedTasks: [...graph.outputs.keys()],
        },
      };
    }
    const succeeded = [...graph.states.values()].filter(
      (s) => s === "SUCCEEDED",
    ).length;
    const budgetStop = graph.stoppedBy === "AI_BUDGET_EXHAUSTED";
    const timedOut = signal.aborted && !ctx.signal.aborted;
    await this.event(
      "orchestrator.finished",
      "AGENT_TASK",
      succeeded === nodes.length ? "INFO" : "WARN",
      `${succeeded} of ${nodes.length} agent tasks succeeded` +
        (budgetStop ? "; stopped because the AI budget is exhausted" : "") +
        (timedOut ? "; stopped at the run time limit" : ""),
      { succeeded, total: nodes.length, ...(result["totals"] as object) },
      undefined,
      100,
    );
    if (succeeded === 0) {
      throw new PermanentJobError(
        budgetStop
          ? "AI_BUDGET_EXHAUSTED"
          : timedOut
            ? "RUN_TIME_EXCEEDED"
            : "AI_TASKS_FAILED",
        budgetStop
          ? "The AI budget is exhausted"
          : timedOut
            ? "The run time limit was reached"
            : "No agent task succeeded",
      );
    }
    return {
      outcome: succeeded === nodes.length ? "SUCCEEDED" : "PARTIALLY_SUCCEEDED",
      result,
    };
  }

  // --- planning -----------------------------------------------------------------------------------------------

  private async plan(signal: AbortSignal): Promise<PlanDecision> {
    const { req } = this;
    if (!req.prompt) {
      const nodes = deterministicPlan(req);
      await this.planEvent({
        nodes,
        categories: req.categories,
        source: "deterministic",
      });
      return { nodes, categories: req.categories, source: "deterministic" };
    }
    const planner: PlanNode = {
      key: "plan",
      agent: "orchestrator",
      objective: AGENTS.orchestrator.responsibilities,
      dependsOn: [],
    };
    await this.saveNode(planner, "QUEUED");
    const outcome = await this.runTask(planner, {}, signal);
    let decision: PlanDecision;
    if (outcome.state === "SUCCEEDED" && outcome.output) {
      decision = acceptPlan(req, outcome.output as OrchestratorPlan);
    } else {
      decision = {
        nodes: deterministicPlan(req),
        categories: req.categories,
        source: "deterministic",
        rejected: ["planning failed"],
      };
    }
    if (outcome.stopJob)
      throw new PermanentJobError(
        outcome.stopJob,
        "The AI budget is exhausted",
      );
    await this.planEvent(decision);
    return decision;
  }

  private async planEvent(d: PlanDecision): Promise<void> {
    if (d.rejected?.length) {
      await this.event(
        "orchestrator.plan_rejected",
        "AGENT_TASK",
        "WARN",
        "The AI plan was not valid for this job; using the deterministic plan",
        { reasons: d.rejected },
      );
    }
    await this.event(
      "orchestrator.plan_created",
      "AGENT_TASK",
      "INFO",
      `Planned ${d.nodes.length} agent tasks (${d.source})`,
      {
        source: d.source,
        categories: d.categories,
        tasks: d.nodes.map((n) => ({
          key: n.key,
          agent: n.agent,
          dependsOn: n.dependsOn,
        })),
      },
    );
  }

  private recoveredPlan(persisted: PersistedTask[]): PlanDecision {
    const nodes: PlanNode[] = persisted
      .filter((t) => t.agentType !== "orchestrator" && isAgentType(t.agentType))
      .map((t) => ({
        key: t.taskKey,
        agent: t.agentType as AgentType,
        objective: AGENTS[t.agentType as AgentType].responsibilities,
        dependsOn: t.dependsOn,
      }));
    return { nodes, categories: this.req.categories, source: "deterministic" };
  }

  /** Drops agents the project disabled; edges to them are removed. */
  private applyOverrides(nodes: PlanNode[]): PlanNode[] {
    const disabled = new Set(
      Object.entries(this.config.agentOverrides ?? {})
        .filter(([, o]) => o?.enabled === false)
        .map(([a]) => a),
    );
    const kept = nodes.filter((n) => !disabled.has(n.agent));
    const keys = new Set(kept.map((n) => n.key));
    return kept.map((n) => ({
      ...n,
      dependsOn: n.dependsOn.filter((d) => keys.has(d)),
    }));
  }

  // --- crawl (deterministic evidence collection) ---------------------------------------------------------------

  private childDeps(signal: AbortSignal): CrawlDeps {
    return {
      backend: this.ctx.backend,
      projectId: this.rt.projectId,
      parentJobId: this.ctx.job.id,
      correlationId: this.ctx.correlationId,
      signal,
      clock: this.clock,
      ...(this.deps.crawlPollMs ? { pollMs: this.deps.crawlPollMs } : {}),
    };
  }

  /**
   * Collects evidence about a URL: application discovery (environment, sign-in profile, safety policy, knowledge
   * graph) for Studio explorations, the anonymous read-only crawl for generic jobs without an environment.
   */
  private async collect(
    url: string,
    limits: { maxPages: number; maxDepth: number; maxRunSeconds: number },
    signal: AbortSignal,
  ): Promise<{
    compact: CompactCrawl;
    discovery: boolean;
    pages: Array<{ url: string; title: string }>;
    blocked: number;
    truncated: boolean;
  }> {
    const d: DiscoveryOptions | undefined = this.req.discovery;
    if (d) {
      const report = await runDiscovery(this.childDeps(signal), {
        environmentId: d.environmentId,
        url,
        maxPages: limits.maxPages,
        maxDepth: limits.maxDepth,
        maxRunSeconds: limits.maxRunSeconds,
        mode: d.mode,
        parentJobId: this.ctx.job.id,
        ...(this.req.moduleName ? { moduleName: this.req.moduleName } : {}),
        ...(d.authProfileId ? { authProfileId: d.authProfileId } : {}),
        ...(d.browser ? { browser: d.browser } : {}),
        ...(d.viewport ? { viewport: d.viewport } : {}),
        ...(d.headless !== undefined ? { headless: d.headless } : {}),
      });
      return {
        compact: compactReport(report),
        discovery: true,
        pages: report.pages,
        blocked: report.stats.actionsBlocked + report.stats.requestsBlocked,
        truncated: report.coverage.status !== "BOUNDED",
      };
    }
    const result = await runCrawl(this.childDeps(signal), { url, ...limits });
    return {
      compact: compactCrawl(result),
      discovery: false,
      pages: result.pages,
      blocked: result.stats.requestsBlocked,
      truncated: result.stats.truncated,
    };
  }

  private async crawlTarget(
    url: string,
    recovering: boolean,
    signal: AbortSignal,
  ): Promise<void> {
    const discovery = Boolean(this.req.discovery);
    await this.event(
      discovery
        ? "exploration.discovery_requested"
        : "exploration.crawl_requested",
      "EXPLORATION",
      "INFO",
      discovery
        ? "Application discovery requested"
        : "Read-only crawl requested",
      {
        maxPages: this.req.maxPages,
        maxDepth: this.req.explorationDepth,
        ...(this.req.discovery
          ? {
              authProfile: Boolean(this.req.discovery.authProfileId),
              mode: this.req.discovery.mode,
            }
          : {}),
      },
    );
    try {
      const got = await this.collect(
        url,
        {
          maxPages: this.req.maxPages,
          maxDepth: this.req.explorationDepth,
          maxRunSeconds: Math.min(1800, this.req.maxRunMinutes * 30),
        },
        signal,
      );
      this.crawl = got.compact;
      // Discovery stores pages, evidence and the knowledge graph itself; only the legacy crawl is recorded here.
      if (!recovering && !got.discovery) {
        await this.rt.recordEvidence(
          got.pages.map((p) => ({ url: p.url, title: p.title })),
          [
            {
              kind: "NOTE",
              summary: `Crawled ${got.pages.length} pages; ${got.blocked} requests blocked by policy`,
            },
            ...(this.crawl.endpoints.length
              ? [
                  {
                    kind: "NETWORK_LOG",
                    summary: this.crawl.endpoints
                      .map(
                        (e) => `${e.method} ${e.path} ${e.statuses.join("/")}`,
                      )
                      .join("\n")
                      .slice(0, 8000),
                  },
                ]
              : []),
          ],
        );
      }
      await this.event(
        discovery
          ? "exploration.discovery_finished"
          : "exploration.crawl_finished",
        "EXPLORATION",
        "INFO",
        `${discovery ? "Discovery" : "Crawl"} finished: ${got.pages.length} pages, ${this.crawl.endpoints.length} endpoints`,
        {
          pages: got.pages.length,
          blocked: got.blocked,
          truncated: got.truncated,
        },
      );
    } catch (err) {
      if (signal.aborted) throw err;
      // Agents still run on the existing project context; the gap is visible in Live Logs.
      await this.event(
        discovery ? "exploration.discovery_failed" : "exploration.crawl_failed",
        "EXPLORATION",
        "WARN",
        `${discovery ? "Discovery" : "Crawl"} unavailable (${err instanceof AiError ? err.message : "worker error"}); continuing with known project context`,
      );
    }
  }
  // --- one agent task ------------------------------------------------------------------------------------------

  private async runTask(
    node: PlanNode,
    upstream: Record<string, UpstreamOutput>,
    signal: AbortSignal,
  ): Promise<TaskOutcome> {
    const def = AGENTS[node.agent];
    const override = this.config.agentOverrides?.[node.agent];
    const tier = (override?.tier as Tier | undefined) ?? def.tier;
    const maxOutputTokens = Math.min(
      override?.maxOutputTokens ?? def.limits.maxOutputTokens,
      this.req.maxOutputTokens ?? Number.MAX_SAFE_INTEGER,
    );
    const input: PromptInput = {
      objective: node.objective,
      categories: this.req.categories,
      moduleName: this.req.moduleName,
      url: this.req.url,
      instruction: this.req.prompt,
      crawl: this.crawl,
      context: this.context,
      inputs: this.req.inputs,
      upstream,
    };
    if (node.agent === "orchestrator") {
      input.context = { modules: this.context["modules"] };
    }
    const system = systemPrompt(def);
    const prompt = userPrompt(def, input);
    const inputHash = contentHash({
      v: PROMPT_VERSION,
      agent: def.type,
      tier,
      system,
      prompt,
      maxOutputTokens,
    });
    const summary = this.summary(node);
    const startedAt = new Date(this.clock.now()).toISOString();
    const usage: Usage = { ...EMPTY_USAGE };
    let cost = 0;
    let provider: string | undefined;
    let model: string | undefined;

    const reused = await this.rt.reusable(def.type, inputHash);
    if (reused) {
      await this.saveNode(node, "SUCCEEDED", {
        inputHash,
        output: reused,
        startedAt,
        finishedAt: startedAt,
      });
      Object.assign(summary, { state: "SUCCEEDED", reused: true });
      await this.progress();
      await this.event(
        "agent.task_reused",
        "AGENT_TASK",
        "INFO",
        `${def.title}: input unchanged, previous validated output reused`,
        { agent: def.type },
        node.key,
      );
      return { state: "SUCCEEDED", output: reused };
    }

    await this.saveNode(node, "RUNNING", { inputHash, startedAt });
    summary.state = "RUNNING";
    await this.event(
      "agent.task_started",
      stageOf(def),
      "INFO",
      `${def.title} started`,
      { agent: def.type, tier },
      node.key,
    );
    const began = this.clock.now();
    let lastError: AiError | undefined;
    for (let attempt = 1; attempt <= def.limits.maxAttempts; attempt++) {
      const attemptId = await this.rt.startAttempt(node.key, attempt);
      let toolCalls = 0;
      try {
        const res = await this.gateway.generate<Record<string, unknown>>({
          agent: def.type,
          tier,
          system,
          prompt,
          output: def.output,
          maxOutputTokens,
          preferredProvider: this.req.preferredProvider,
          preferredModel: this.req.preferredModel,
          attemptId,
          signal,
          ...(def.tools.length && def.limits.maxToolCalls > 0
            ? {
                tools: [
                  {
                    name: "crawl_application",
                    description:
                      "Crawl one more same-origin URL read-only (at most 5 pages).",
                    inputSchema: { ...CRAWL_TOOL_SCHEMA },
                  },
                ],
                maxTurns: def.limits.maxToolCalls + 2,
                executeTool: (call: ToolCall) =>
                  this.executeTool(def, node, call, ++toolCalls, signal),
              }
            : {}),
          onEvent: (e) => void this.gatewayEvent(e, node),
        });
        add(usage, res.usage);
        cost += res.costMicros;
        provider = res.provider;
        model = res.model;
        await this.rt.finishAttempt(attemptId, "SUCCEEDED");
        const durationMs = this.clock.now() - began;
        await this.saveNode(node, "SUCCEEDED", {
          inputHash,
          output: res.value,
          attempt,
          provider,
          model,
          usage,
          cost,
          startedAt,
          finishedAt: new Date(this.clock.now()).toISOString(),
        });
        Object.assign(summary, {
          state: "SUCCEEDED",
          provider,
          model,
          inputTokens: usage.inputTokens + usage.cacheReadTokens,
          outputTokens: usage.outputTokens,
          costMicros: cost,
        });
        await this.progress();
        await this.event(
          "agent.task_succeeded",
          stageOf(def),
          "INFO",
          `${def.title} finished${res.cached ? " (cached answer)" : ""}`,
          {
            agent: def.type,
            provider,
            model,
            attempt,
            durationMs,
            inputTokens: usage.inputTokens,
            outputTokens: usage.outputTokens,
            cacheReadTokens: usage.cacheReadTokens,
            costMicros: cost,
            cached: res.cached,
          },
          node.key,
          this.percent(),
        );
        return { state: "SUCCEEDED", output: res.value };
      } catch (err) {
        const e =
          err instanceof AiError
            ? err
            : new AiError("BACKEND_ERROR", "agent task failed");
        lastError = e;
        const cancelled = e.code === "CANCELLED" || signal.aborted;
        await this.rt.finishAttempt(
          attemptId,
          cancelled ? "CANCELLED" : "FAILED",
          { code: e.code, message: e.message },
        );
        if (cancelled) break;
        if (e.code === "BUDGET_EXHAUSTED") {
          await this.event(
            "ai.budget_exhausted",
            "AI_REQUEST",
            "ERROR",
            `${def.title}: AI budget exhausted; no further AI requests are sent for this job`,
            { agent: def.type },
            node.key,
          );
          break;
        }
        if (FINAL_CODES.has(e.code) || attempt === def.limits.maxAttempts)
          break;
        await this.event(
          "agent.task_retry",
          "AGENT_TASK",
          "WARN",
          `${def.title} attempt ${attempt} failed (${e.code}); retrying`,
          { agent: def.type, attempt, code: e.code },
          node.key,
        );
      }
    }
    const cancelled = lastError?.code === "CANCELLED" || signal.aborted;
    const error = {
      code: lastError?.code ?? "FAILED",
      message: lastError?.message ?? "failed",
    };
    await this.saveNode(node, cancelled ? "CANCELLED" : "FAILED", {
      inputHash,
      error,
      provider,
      model,
      usage,
      cost,
      startedAt,
      finishedAt: new Date(this.clock.now()).toISOString(),
    });
    Object.assign(summary, {
      state: cancelled ? "CANCELLED" : "FAILED",
      error,
      inputTokens: usage.inputTokens + usage.cacheReadTokens,
      outputTokens: usage.outputTokens,
      costMicros: cost,
    });
    if (cancelled) return { state: "CANCELLED", error };
    await this.progress();
    await this.event(
      "agent.task_failed",
      stageOf(def),
      "ERROR",
      `${def.title} failed: ${error.message}`,
      {
        agent: def.type,
        code: error.code,
        durationMs: this.clock.now() - began,
      },
      node.key,
      this.percent(),
    );
    return {
      state: "FAILED",
      error,
      ...(error.code === "BUDGET_EXHAUSTED"
        ? { stopJob: "AI_BUDGET_EXHAUSTED" }
        : def.onFailure === "fail-job"
          ? { stopJob: "AGENT_FAILED" }
          : {}),
    };
  }

  /** Tool calls are checked against the agent's explicit permissions before anything runs. */
  private async executeTool(
    def: AgentDefinition,
    node: PlanNode,
    call: ToolCall,
    n: number,
    signal: AbortSignal,
  ): Promise<ToolResult> {
    const deny = async (reason: string): Promise<ToolResult> => {
      await this.event(
        "agent.tool_denied",
        "AGENT_TASK",
        "WARN",
        `${def.title}: tool call denied (${reason})`,
        { agent: def.type, tool: call.name.slice(0, 64) },
        node.key,
      );
      return { content: `Tool call denied: ${reason}.`, isError: true };
    };
    if (
      call.name !== "crawl_application" ||
      !def.tools.includes("crawl_application")
    )
      return deny("tool not permitted for this agent");
    if (n > def.limits.maxToolCalls) return deny("tool call limit reached");
    const input = call.input as { url?: unknown } | null;
    const target = typeof input?.url === "string" ? input.url : "";
    if (!sameOrigin(target, this.req.url))
      return deny(
        "only same-origin URLs of the requested application may be crawled",
      );
    await this.event(
      "agent.tool_call",
      "EXPLORATION",
      "INFO",
      `${def.title} requested an additional read-only crawl`,
      { agent: def.type, tool: call.name },
      node.key,
    );
    try {
      const got = await this.collect(
        target,
        { maxPages: 5, maxDepth: 1, maxRunSeconds: 120 },
        signal,
      );
      return {
        content: untrusted("crawl_evidence", got.compact, 20_000),
      };
    } catch (err) {
      if (signal.aborted) throw err;
      return { content: "The crawl could not be completed.", isError: true };
    }
  }

  // --- persistence, events, result -----------------------------------------------------------------------------

  private summary(node: PlanNode): TaskSummary {
    let s = this.summaries.get(node.key);
    if (!s) {
      s = {
        key: node.key,
        agent: node.agent,
        dependsOn: node.dependsOn,
        state: "QUEUED",
        inputTokens: 0,
        outputTokens: 0,
        costMicros: 0,
      };
      this.summaries.set(node.key, s);
    }
    return s;
  }

  private async saveNode(
    node: PlanNode,
    state: "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED",
    extra: {
      inputHash?: string;
      output?: Record<string, unknown>;
      error?: { code: string; message: string };
      attempt?: number;
      provider?: string;
      model?: string;
      usage?: Usage;
      cost?: number;
      startedAt?: string;
      finishedAt?: string;
    } = {},
  ): Promise<void> {
    const def = AGENTS[node.agent];
    await this.rt.saveTask(node.key, {
      agentType: node.agent,
      kind: node.agent === "orchestrator" ? "plan" : "analysis",
      state,
      dependsOn: node.dependsOn,
      ...(extra.inputHash ? { inputHash: extra.inputHash } : {}),
      input: { objective: node.objective.slice(0, 1000) },
      ...(extra.output ? { output: extra.output } : {}),
      ...(extra.error ? { error: extra.error } : {}),
      attempt: extra.attempt ?? 0,
      maxAttempts: def.limits.maxAttempts,
      ...(extra.provider ? { provider: extra.provider } : {}),
      ...(extra.model ? { model: extra.model } : {}),
      inputTokens: extra.usage
        ? extra.usage.inputTokens +
          extra.usage.cacheReadTokens +
          extra.usage.cacheWriteTokens
        : 0,
      outputTokens: extra.usage?.outputTokens ?? 0,
      costMicros: extra.cost ?? 0,
      ...(extra.startedAt ? { startedAt: extra.startedAt } : {}),
      ...(extra.finishedAt ? { finishedAt: extra.finishedAt } : {}),
    });
  }

  private percent(): number {
    return this.total
      ? Math.min(99, Math.round((this.finished / this.total) * 100))
      : 0;
  }

  private async progress(): Promise<void> {
    this.finished += 1;
    this.ctx.reportProgress({
      tasksDone: this.finished,
      tasksTotal: this.total,
      percent: this.percent(),
    });
  }

  private async gatewayEvent(e: GatewayEvent, node: PlanNode): Promise<void> {
    if (e.type === "retry")
      await this.event(
        "ai.request_retry",
        "AI_REQUEST",
        "WARN",
        `${e.provider} request failed (${e.code}); retry ${e.attempt} in ${Math.round(e.delayMs / 100) / 10}s`,
        {
          provider: e.provider,
          model: e.model,
          attempt: e.attempt,
          delayMs: e.delayMs,
          code: e.code,
        },
        node.key,
      );
    else if (e.type === "fallback")
      await this.event(
        "ai.provider_fallback",
        "AI_REQUEST",
        "WARN",
        `Falling back from ${e.from} to ${e.to} (${e.code})`,
        { from: e.from, to: e.to, code: e.code },
        node.key,
      );
    else
      await this.event(
        "ai.cache_hit",
        "AI_REQUEST",
        "INFO",
        `Cached answer reused (${e.provider})`,
        { provider: e.provider, model: e.model },
        node.key,
      );
  }

  private async event(
    eventType: string,
    stage: WorkerEvent["stage"],
    severity: WorkerEvent["severity"],
    message: string,
    metadata?: Record<string, unknown>,
    agentId?: string,
    progressPercent?: number,
  ): Promise<void> {
    await this.ctx.emitEvent({
      eventType,
      stage,
      severity,
      message: message.slice(0, 2000),
      ...(metadata ? { metadata } : {}),
      ...(agentId ? { agentId } : {}),
      ...(this.req.moduleName ? { moduleName: this.req.moduleName } : {}),
      ...(progressPercent !== undefined ? { progressPercent } : {}),
    });
  }

  private consolidate(
    decision: PlanDecision,
    outputs: Map<string, unknown>,
    stoppedBy?: string,
  ): Record<string, unknown> {
    const tasks = [...this.summaries.values()].filter(
      (t) => t.agent !== "orchestrator" || t.state !== "QUEUED",
    );
    const totals = tasks.reduce(
      (a, t) => ({
        inputTokens: a.inputTokens + t.inputTokens,
        outputTokens: a.outputTokens + t.outputTokens,
        costMicros: a.costMicros + t.costMicros,
      }),
      { inputTokens: 0, outputTokens: 0, costMicros: 0 },
    );
    let testCases = 0;
    let scripts = 0;
    let findings = 0;
    let invalidCases = 0;
    for (const [key, value] of outputs) {
      const agent = this.summaries.get(key)?.agent;
      const v = value as Record<string, unknown[] | undefined>;
      if (agent === "test-design") testCases += v["testCases"]?.length ?? 0;
      if (agent === "script-generation") scripts += v["scripts"]?.length ?? 0;
      if (v["findings"]) findings += v["findings"].length;
      if (agent === "validation")
        invalidCases +=
          (v["verdicts"] as Array<{ valid?: boolean }> | undefined)?.filter(
            (x) => x.valid === false,
          ).length ?? 0;
    }
    return {
      plan: { source: decision.source, categories: decision.categories },
      tasks,
      summary: {
        testCases,
        scripts,
        findings,
        invalidCases,
        crawledPages: this.crawl?.pages.length ?? 0,
        endpoints: this.crawl?.endpoints.length ?? 0,
      },
      totals,
      ...(stoppedBy ? { stoppedBy } : {}),
      note: "Full validated agent outputs are stored per agent task (agent_tasks.output); model reasoning is never stored.",
    };
  }
}

function stageOf(def: AgentDefinition): WorkerEvent["stage"] {
  if (def.type === "test-design") return "TEST_DESIGN";
  if (def.type === "script-generation") return "SCRIPT_GENERATION";
  if (def.type === "validation") return "VALIDATION";
  if (def.type === "discovery") return "EXPLORATION";
  return "AGENT_TASK";
}

function sameOrigin(a: string, b: string | undefined): boolean {
  if (!b) return false;
  try {
    const x = new URL(a);
    const y = new URL(b);
    return (
      (x.protocol === "https:" || x.protocol === "http:") &&
      x.origin === y.origin
    );
  } catch {
    return false;
  }
}

function add(total: Usage, u: Usage): void {
  total.inputTokens += u.inputTokens;
  total.outputTokens += u.outputTokens;
  total.cacheReadTokens += u.cacheReadTokens;
  total.cacheWriteTokens += u.cacheWriteTokens;
}
