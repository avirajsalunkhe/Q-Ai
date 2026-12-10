import type { AgentType, OrchestratorPlan, TestCategory } from "@qai/contracts";
import {
  AGENTS,
  AGENT_TYPES,
  GENERATION_AGENTS,
} from "../agents/definitions.js";
import { MAX_TASKS, validateGraph, type PlanNode } from "./dag.js";

export type JobKind = "exploration" | "generic";

/** What a job asks the engine to do (normalized from the job payload). */
export interface OrchestrationRequest {
  kind: JobKind;
  url?: string;
  prompt?: string;
  categories: TestCategory[];
  moduleName?: string;
  /** Generic jobs: the agents the caller wants (subset of what the job kind allows). */
  agents?: AgentType[];
  /** Generic jobs: caller-supplied inputs (e.g. failures to analyse). Treated as untrusted data. */
  inputs?: Record<string, unknown>;
  explorationDepth: number;
  maxPages: number;
  preferredProvider?: string;
  preferredModel?: string;
  maxOutputTokens?: number;
  maxRunMinutes: number;
  /** Studio exploration in an environment: run application discovery with these options. */
  discovery?: DiscoveryOptions;
}

export interface DiscoveryOptions {
  environmentId: string;
  authProfileId?: string;
  browser?: "CHROMIUM" | "FIREFOX" | "WEBKIT";
  viewport?: { width: number; height: number };
  headless?: boolean;
  mode: "READ_ONLY" | "MUTATION";
}

const EXPLORATION_AGENTS: AgentType[] = [
  "discovery",
  "ui-rendering",
  "ui-functionality",
  "api-analysis",
  "integration",
  "security-analysis",
  "optimization",
  "test-design",
  "script-generation",
  "validation",
];

/** Agents a job kind may run (the orchestrator itself is never a task). */
export function allowedAgents(req: OrchestrationRequest): Set<AgentType> {
  const base =
    req.kind === "exploration"
      ? EXPLORATION_AGENTS
      : AGENT_TYPES.filter(
          (a) =>
            a !== "orchestrator" &&
            a !== "script-authoring" &&
            !GENERATION_AGENTS.includes(a),
        );
  const requested = req.agents?.length ? new Set(req.agents) : undefined;
  return new Set(base.filter((a) => !requested || requested.has(a)));
}

const CATEGORY_AGENTS: Record<TestCategory, AgentType[]> = {
  UI: ["ui-rendering"],
  ACCESSIBILITY: ["ui-rendering"],
  FUNCTIONAL: ["ui-functionality"],
  SMOKE: ["ui-functionality"],
  REGRESSION: ["ui-functionality"],
  NEGATIVE: ["ui-functionality"],
  BOUNDARY: ["ui-functionality"],
  END_TO_END: ["ui-functionality", "integration"],
  API: ["api-analysis"],
  SECURITY: ["security-analysis"],
  PERFORMANCE: ["optimization"],
  INTEGRATION: ["integration"],
  VISUAL: ["ui-rendering"],
};

/** Canonical pipeline order (stable task order for deterministic plans). */
const ORDER: AgentType[] = [
  "discovery",
  "change-detection",
  "ui-rendering",
  "ui-functionality",
  "api-analysis",
  "integration",
  "security-analysis",
  "optimization",
  "failure-analysis",
  "test-design",
  "script-generation",
  "validation",
  "maintenance",
];

/**
 * Plan without AI: the agents implied by the requested categories plus the pipeline around them, wired by each
 * agent's declared upstream. Used when the request has no free-text instruction, and as the safe fallback when an
 * AI plan is invalid.
 */
export function deterministicPlan(req: OrchestrationRequest): PlanNode[] {
  const allowed = allowedAgents(req);
  const wanted = new Set<AgentType>();
  if (req.kind === "exploration") {
    wanted.add("discovery");
    const categories: TestCategory[] = req.categories.length
      ? req.categories
      : ["FUNCTIONAL"];
    for (const c of categories)
      for (const a of CATEGORY_AGENTS[c]) wanted.add(a);
    wanted.add("test-design");
    wanted.add("script-generation");
    wanted.add("validation");
  } else {
    for (const a of allowed) wanted.add(a);
  }
  const nodes: PlanNode[] = ORDER.filter(
    (a) => wanted.has(a) && allowed.has(a),
  ).map((agent) => ({
    key: agent,
    agent,
    objective: AGENTS[agent].responsibilities,
    dependsOn: [],
  }));
  return withCanonicalEdges(nodes);
}

/** Adds an edge from every node to every node of an agent type it declares as upstream. */
export function withCanonicalEdges(nodes: PlanNode[]): PlanNode[] {
  return nodes.map((n) => {
    const upstream = new Set(AGENTS[n.agent].upstream);
    const deps = new Set(n.dependsOn);
    for (const other of nodes)
      if (other !== n && upstream.has(other.agent)) deps.add(other.key);
    return { ...n, dependsOn: [...deps] };
  });
}

export interface PlanDecision {
  nodes: PlanNode[];
  categories: TestCategory[];
  source: "ai" | "deterministic";
  /** Why an AI plan was not used (sanitized). */
  rejected?: string[];
}

/**
 * Accepts an AI plan only if it is structurally valid for this job after the canonical edges are added; required
 * nodes (discovery for explorations) are added deterministically. Otherwise falls back to the deterministic plan.
 */
export function acceptPlan(
  req: OrchestrationRequest,
  plan: OrchestratorPlan,
): PlanDecision {
  const allowed = allowedAgents(req);
  const categories = [
    ...new Set<TestCategory>([...req.categories, ...plan.categories]),
  ];
  const nodes: PlanNode[] = plan.tasks.map((t) => ({
    key: t.key,
    agent: t.agent,
    objective: t.objective.slice(0, 1000),
    dependsOn: [...new Set(t.dependsOn)],
  }));
  if (
    req.kind === "exploration" &&
    !nodes.some((n) => n.agent === "discovery")
  ) {
    nodes.unshift({
      key: uniqueKey(nodes, "discovery"),
      agent: "discovery",
      objective: AGENTS.discovery.responsibilities,
      dependsOn: [],
    });
  }
  const errors = validateGraph(nodes, allowed, MAX_TASKS);
  const wired = errors.length ? nodes : withCanonicalEdges(nodes);
  const final = errors.length
    ? errors
    : validateGraph(wired, allowed, MAX_TASKS);
  if (final.length) {
    return {
      nodes: deterministicPlan({ ...req, categories }),
      categories,
      source: "deterministic",
      rejected: final.slice(0, 5),
    };
  }
  return { nodes: wired, categories, source: "ai" };
}

function uniqueKey(nodes: PlanNode[], base: string): string {
  let key = base;
  for (let i = 2; nodes.some((n) => n.key === key); i++) key = `${base}-${i}`;
  return key;
}
