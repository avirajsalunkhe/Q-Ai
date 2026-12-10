import type { AgentType } from "@qai/contracts";
import type { AgentOutputName } from "../gateway/schema.js";
import type { Tier } from "../gateway/types.js";

/** Slices of the shared evidence/context an agent may receive (anything else is withheld). */
export type ContextKey =
  | "request"
  | "crawl"
  | "modules"
  | "pages"
  | "testCases"
  | "evidence"
  | "changeSets"
  | "inputs";

export type ToolName = "crawl_application";

export interface AgentLimits {
  maxOutputTokens: number;
  /** Upper bound of the rendered prompt (characters) after context compression. */
  maxInputChars: number;
  maxAttempts: number;
  /** Model tool calls per task (0 = no tools). */
  maxToolCalls: number;
}

/**
 * fail-job: the whole job fails when this agent fails.
 * continue: dependents that need this agent's output are skipped; independent work continues.
 */
export type FailureBehaviour = "fail-job" | "continue";

export interface AgentDefinition {
  type: AgentType;
  title: string;
  responsibilities: string;
  output: AgentOutputName;
  /** Default model tier (a project can override it per agent). */
  tier: Tier;
  /** Input contract: the context slices it receives... */
  context: ContextKey[];
  /** ...and the upstream agents whose validated outputs it accepts (others are never passed). */
  upstream: AgentType[];
  /** Upstream agents whose failure does not block this agent (it runs with what is available). */
  optionalUpstream: AgentType[];
  tools: ToolName[];
  limits: AgentLimits;
  onFailure: FailureBehaviour;
}

const ANALYSIS_UPSTREAM: AgentType[] = ["discovery"];

const analysis = (
  type: AgentType,
  title: string,
  responsibilities: string,
  context: ContextKey[],
): AgentDefinition => ({
  type,
  title,
  responsibilities,
  output: "AnalysisOutput",
  tier: "BALANCED",
  context,
  upstream: ANALYSIS_UPSTREAM,
  optionalUpstream: ANALYSIS_UPSTREAM,
  tools: [],
  limits: {
    maxOutputTokens: 8_000,
    maxInputChars: 60_000,
    maxAttempts: 2,
    maxToolCalls: 0,
  },
  onFailure: "continue",
});

export const AGENTS: Readonly<Record<AgentType, AgentDefinition>> =
  Object.freeze({
    orchestrator: {
      type: "orchestrator",
      title: "Orchestrator",
      responsibilities:
        "Understand the user's testing instruction, identify the requested test categories and choose the smallest set of specialist agents (with dependencies) that fulfils it. You only plan; you never perform the work.",
      output: "OrchestratorPlan",
      tier: "FAST",
      context: ["request", "modules"],
      upstream: [],
      optionalUpstream: [],
      tools: [],
      limits: {
        maxOutputTokens: 4_000,
        maxInputChars: 20_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    discovery: {
      type: "discovery",
      title: "Discovery",
      responsibilities:
        "Map the application under test from the crawl evidence: group pages into functional modules and describe the main user flows. You may request one additional crawl of a same-origin URL if an important area is missing.",
      output: "DiscoveryOutput",
      tier: "BALANCED",
      context: ["request", "crawl", "modules", "pages"],
      upstream: [],
      optionalUpstream: [],
      tools: ["crawl_application"],
      limits: {
        maxOutputTokens: 8_000,
        maxInputChars: 80_000,
        maxAttempts: 2,
        maxToolCalls: 1,
      },
      onFailure: "continue",
    },
    "ui-rendering": analysis(
      "ui-rendering",
      "UI rendering",
      "Assess visual structure, layout, content and accessibility signals (headings, labels, landmarks) of the discovered pages and propose UI and accessibility tests.",
      ["request", "crawl"],
    ),
    "ui-functionality": analysis(
      "ui-functionality",
      "UI functionality",
      "Analyse forms, buttons, navigation and user flows for functional behaviour, validation, negative and boundary cases, and propose functional tests.",
      ["request", "crawl", "testCases"],
    ),
    "api-analysis": analysis(
      "api-analysis",
      "API analysis",
      "Analyse the observed HTTP endpoints (methods, paths, statuses; no bodies are available) and propose API contract, error-handling and negative tests.",
      ["request", "crawl"],
    ),
    integration: analysis(
      "integration",
      "Integration",
      "Identify interactions between modules and between the UI and its APIs, and propose end-to-end and integration tests across them.",
      ["request", "crawl", "modules"],
    ),
    "security-analysis": analysis(
      "security-analysis",
      "Security analysis",
      "Review the evidence for security-relevant surfaces (authentication, forms, input handling, exposed endpoints, transport) and propose non-destructive security tests. Never propose attacks against systems outside the project.",
      ["request", "crawl"],
    ),
    "test-design": {
      type: "test-design",
      title: "Test design",
      responsibilities:
        "Turn the requested categories, the application map and the analysts' test ideas into concrete, de-duplicated test cases with steps and expected results. Do not duplicate existing test cases.",
      output: "TestDesignOutput",
      tier: "DEEP",
      context: ["request", "testCases", "modules"],
      upstream: [
        "discovery",
        "ui-rendering",
        "ui-functionality",
        "api-analysis",
        "integration",
        "security-analysis",
        "optimization",
      ],
      optionalUpstream: [
        "discovery",
        "ui-rendering",
        "ui-functionality",
        "api-analysis",
        "integration",
        "security-analysis",
        "optimization",
      ],
      tools: [],
      limits: {
        maxOutputTokens: 16_000,
        maxInputChars: 100_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    "script-generation": {
      type: "script-generation",
      title: "Script generation",
      responsibilities:
        "Write one Playwright TypeScript test per designed test case using resilient role/label locators. Scripts are text for human review: never include credentials (use environment placeholders) and never target hosts other than the request URL's.",
      output: "ScriptOutput",
      tier: "DEEP",
      context: ["request"],
      upstream: ["test-design", "discovery"],
      optionalUpstream: ["discovery"],
      tools: [],
      limits: {
        maxOutputTokens: 32_000,
        maxInputChars: 100_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    validation: {
      type: "validation",
      title: "Validation",
      responsibilities:
        "Check each designed test case (and its script, if any) for completeness, determinism, correct expectations and consistency with the evidence; report every problem found.",
      output: "ValidationOutput",
      tier: "BALANCED",
      context: ["request"],
      upstream: ["test-design", "script-generation"],
      optionalUpstream: ["script-generation"],
      tools: [],
      limits: {
        maxOutputTokens: 8_000,
        maxInputChars: 120_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    "change-detection": {
      type: "change-detection",
      title: "Change detection",
      responsibilities:
        "Compare the current crawl evidence with the known pages, modules and test cases and report added, removed and modified areas with the test cases they impact.",
      output: "ChangeDetectionOutput",
      tier: "BALANCED",
      context: [
        "request",
        "crawl",
        "pages",
        "modules",
        "testCases",
        "changeSets",
      ],
      upstream: ["discovery"],
      optionalUpstream: ["discovery"],
      tools: [],
      limits: {
        maxOutputTokens: 8_000,
        maxInputChars: 100_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    "failure-analysis": {
      type: "failure-analysis",
      title: "Failure analysis",
      responsibilities:
        "Classify the supplied test failures (product bug, test bug, environment, flaky, unknown), explain the most likely root cause and suggest a fix.",
      output: "FailureAnalysisOutput",
      tier: "BALANCED",
      context: ["request", "inputs", "testCases"],
      upstream: [],
      optionalUpstream: [],
      tools: [],
      limits: {
        maxOutputTokens: 8_000,
        maxInputChars: 100_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
    optimization: analysis(
      "optimization",
      "Optimization",
      "Look for performance and efficiency risks visible in the evidence (heavy pages, many requests, slow or failing endpoints) and propose performance tests and test-suite optimizations.",
      ["request", "crawl", "testCases"],
    ),
    maintenance: {
      type: "maintenance",
      title: "Maintenance",
      responsibilities:
        "Given detected changes and existing test cases, decide for each impacted test case whether to update, retire or keep it, with a reason.",
      output: "MaintenanceOutput",
      tier: "BALANCED",
      context: ["request", "testCases", "changeSets", "inputs"],
      upstream: ["change-detection"],
      optionalUpstream: [],
      tools: [],
      limits: {
        maxOutputTokens: 8_000,
        maxInputChars: 100_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
  });

export const AGENT_TYPES = Object.keys(AGENTS) as AgentType[];

export function isAgentType(v: unknown): v is AgentType {
  return (
    typeof v === "string" && Object.prototype.hasOwnProperty.call(AGENTS, v)
  );
}
