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
  | "inputs"
  | "elements"
  | "endpoints"
  | "requirements";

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

const DESIGN_RULES =
  " Propose test cases only for behaviour the evidence or an approved requirement shows; never invent pages, " +
  "elements, endpoints, rules or outcomes. Cite evidence by the exact ids given (kind PAGE, UI_ELEMENT, " +
  "API_ENDPOINT, EVIDENCE, REQUIREMENT, MODULE) and the moduleId of the page they belong to. Mark each expectation " +
  "OBSERVED (seen in the evidence), DOCUMENTED (stated by an approved requirement), INFERRED (a reasonable " +
  "assumption) or UNKNOWN; list assumptions. Never repeat a scenario already listed in the existing test cases. " +
  "Report what you could not cover as gaps.";

/**
 * Rules of the script-authoring agent (script.author job). Its bodies are untrusted: the automation engine
 * wraps them in the test declaration and validates them (compiler, linter, AST policy, sandboxed discovery).
 */
const SCRIPT_RULES =
  "Write the body of one Playwright Test (TypeScript) test for each given test case, using only its steps, " +
  "expected results and evidence (pages with routes, elements with recorded locators, endpoints). A body is the " +
  "statements inside `async ({ page, request, context }) => { ... }`: no imports, no test() declaration, no " +
  "function or class declarations at the top. Available names: page, request, context (Playwright fixtures) and " +
  "expect. Navigate with relative routes only (page.goto('/route')); the base URL comes from the environment. " +
  "Prefer getByRole with the exact accessible name, then getByLabel, getByTestId; never XPath or positional CSS " +
  "(nth-child, nth). Use web-first assertions (await expect(locator).toBeVisible(), toHaveText, toHaveURL); " +
  "never waitForTimeout, setTimeout, networkidle or polling loops, never try/catch, and assert at least one " +
  "observable outcome. Never write credentials, tokens, absolute URLs or personal data; roles are signed in by the " +
  "framework. Do not create, change or delete data unless the case explicitly requires it and says how it is " +
  "cleaned up; security checks must be non-destructive. For API cases use request (await request.get('/path')) " +
  "and only the observed endpoints. When diagnostics of an earlier attempt are given, fix exactly those problems. " +
  "When the evidence does not support a reliable automated check, leave the case out and report it as a gap.";

/** Test-design agent of the generation.test-cases job (runs alone; the backend validates and de-duplicates). */
const design = (
  type: AgentType,
  title: string,
  responsibilities: string,
  context: ContextKey[],
): AgentDefinition => ({
  type,
  title,
  responsibilities: responsibilities + DESIGN_RULES,
  output: "TestCaseDraftsOutput",
  tier: "BALANCED",
  context: ["request", "modules", ...context, "requirements", "testCases"],
  upstream: [],
  optionalUpstream: [],
  tools: [],
  limits: {
    maxOutputTokens: 16_000,
    maxInputChars: 90_000,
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
    "ui-rendering-design": design(
      "ui-rendering-design",
      "UI rendering test design",
      "Design UI rendering test cases: pages, headings, landmarks, labels, empty states and content that must be shown.",
      ["pages", "elements"],
    ),
    "ui-functionality-design": design(
      "ui-functionality-design",
      "UI functionality test design",
      "Design functional UI test cases: positive, negative, validation, boundary, empty-state and error-handling scenarios of the observed forms, controls, tabs, filters and tables.",
      ["pages", "elements"],
    ),
    "api-test-design": design(
      "api-test-design",
      "API test design",
      "Design API test cases for the observed or documented endpoints: status codes, response shape, validation, error handling and permissions.",
      ["endpoints"],
    ),
    "integration-test-design": design(
      "integration-test-design",
      "Integration test design",
      "Design integration test cases where a page depends on endpoints: data consistency between what the API returns and what the page shows, and failures of the backing service.",
      ["pages", "endpoints"],
    ),
    "security-test-design": design(
      "security-test-design",
      "Security test design",
      "Design security test cases from the observed role access, session redirects and sensitive inputs: permission, session and input-handling scenarios. Never include attack payloads that could harm a production system; restrict them to non-production environments.",
      ["pages", "elements", "endpoints"],
    ),
    "accessibility-test-design": design(
      "accessibility-test-design",
      "Accessibility test design",
      "Design accessibility test cases: names and roles of controls, labels, headings structure, keyboard operation and focus order of the observed pages.",
      ["pages", "elements"],
    ),
    "visual-regression-design": design(
      "visual-regression-design",
      "Visual regression test design",
      "Design visual regression test cases: stable layouts and states of observed pages worth a screenshot comparison, across browsers and viewports.",
      ["pages"],
    ),
    "performance-test-design": design(
      "performance-test-design",
      "Performance test design",
      "Design performance test cases for observed pages and endpoints: response time budgets, page weight and behaviour under repeated requests. Budgets you cannot see in the evidence are assumptions.",
      ["pages", "endpoints"],
    ),
    "e2e-workflow-design": design(
      "e2e-workflow-design",
      "End-to-end workflow test design",
      "Design end-to-end business workflow test cases that cross pages and modules, following observed navigation and documented user stories and acceptance criteria.",
      ["pages", "endpoints"],
    ),
    "script-authoring": {
      type: "script-authoring",
      title: "Playwright script authoring",
      responsibilities: SCRIPT_RULES,
      output: "ScriptBodiesOutput",
      tier: "BALANCED",
      context: ["inputs"],
      upstream: [],
      optionalUpstream: [],
      tools: [],
      limits: {
        maxOutputTokens: 16_000,
        maxInputChars: 90_000,
        maxAttempts: 2,
        maxToolCalls: 0,
      },
      onFailure: "continue",
    },
  });

export const AGENT_TYPES = Object.keys(AGENTS) as AgentType[];

/** Design agents of generation.test-cases; never planned by exploration or generic orchestration jobs. */
export const GENERATION_AGENTS: readonly AgentType[] = [
  "ui-rendering-design",
  "ui-functionality-design",
  "api-test-design",
  "integration-test-design",
  "security-test-design",
  "accessibility-test-design",
  "visual-regression-design",
  "performance-test-design",
  "e2e-workflow-design",
];

export function isAgentType(v: unknown): v is AgentType {
  return (
    typeof v === "string" && Object.prototype.hasOwnProperty.call(AGENTS, v)
  );
}
