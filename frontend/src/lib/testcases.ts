/**
 * Test case and generation types (contracts: test-case.schema.json, test-generation.schema.json) and the pure
 * helpers the test case pages use: lifecycle transitions, and conversion between a case's content and the
 * line-based editing form.
 */
import type { TestCategory } from "./types";

export const TEST_CASE_STATUSES = [
  "DRAFT",
  "VALIDATED",
  "READY_FOR_AUTOMATION",
  "AUTOMATED",
  "BLOCKED",
  "DEPRECATED",
  "ARCHIVED",
] as const;
export type TestCaseStatus = (typeof TEST_CASE_STATUSES)[number];

export const SCENARIO_TYPES = [
  "POSITIVE",
  "NEGATIVE",
  "BOUNDARY_VALUE",
  "VALIDATION",
  "EMPTY_STATE",
  "ERROR_HANDLING",
  "PERMISSION",
  "SESSION",
  "DATA_CONSISTENCY",
  "CROSS_BROWSER",
  "BUSINESS_WORKFLOW",
] as const;
export type ScenarioType = (typeof SCENARIO_TYPES)[number];

export const SEVERITIES = ["CRITICAL", "MAJOR", "MINOR", "TRIVIAL"] as const;
export type Severity = (typeof SEVERITIES)[number];
export const BASES = ["OBSERVED", "DOCUMENTED", "INFERRED", "UNKNOWN"] as const;
export type EvidenceBasis = (typeof BASES)[number];
export const MUTATION_RISKS = ["NONE", "LOW", "HIGH", "DESTRUCTIVE"] as const;
export type MutationRisk = (typeof MUTATION_RISKS)[number];
export const FEASIBILITIES = ["AUTOMATABLE", "PARTIAL", "MANUAL_ONLY"] as const;
export type AutomationFeasibility = (typeof FEASIBILITIES)[number];
export const CONFIDENCES = ["HIGH", "MEDIUM", "LOW"] as const;
export type Confidence = (typeof CONFIDENCES)[number];
export const PRIORITIES = ["P0", "P1", "P2", "P3"] as const;
export type Priority = (typeof PRIORITIES)[number];

export const GENERATION_AGENTS = [
  "ui-rendering-design",
  "ui-functionality-design",
  "api-test-design",
  "integration-test-design",
  "security-test-design",
  "accessibility-test-design",
  "visual-regression-design",
  "performance-test-design",
  "e2e-workflow-design",
] as const;

export interface EvidenceRef {
  kind: string;
  id: string;
  label?: string;
}

export interface TestStep {
  order?: number;
  action: string;
  expected?: string;
  basis?: EvidenceBasis;
}

export interface ExpectedResult {
  text: string;
  basis: EvidenceBasis;
  executable?: boolean;
}

export interface TestCaseContent {
  title: string;
  description?: string;
  intent?: string;
  category: TestCategory;
  subcategory: ScenarioType;
  priority: Priority;
  severity: Severity;
  tags: string[];
  preconditions: string[];
  testData: { name: string; description: string; sensitive?: boolean }[];
  steps: TestStep[];
  expectedResults: ExpectedResult[];
  evidenceRefs: EvidenceRef[];
  requiredRole?: string;
  environmentRestrictions: string[];
  mutationRisk: MutationRisk;
  automationFeasibility: AutomationFeasibility;
  confidence: Confidence;
  dependencies: string[];
  assumptions: string[];
}

export interface SimilarCase {
  id: string;
  key: string;
  title: string;
  score: number;
}

export interface TestCaseDetail {
  id: string;
  projectId: string;
  key: string;
  moduleId?: string;
  modulePath?: string;
  status: TestCaseStatus;
  blockedReason?: string;
  source: string;
  currentVersion: number;
  fingerprint?: string;
  basis?: EvidenceBasis;
  content: TestCaseContent;
  scriptCount: number;
  similar: SimilarCase[];
  createdAt: string;
  updatedAt: string;
}

export interface TestCaseVersion {
  version: number;
  content: TestCaseContent;
  fingerprint?: string;
  source?: string;
  changeNote?: string;
  createdBy?: string;
  generationJobId?: string;
  createdAt: string;
}

export interface FieldChange {
  field: string;
  before?: unknown;
  after?: unknown;
}

export interface VersionComparison {
  testCaseId: string;
  from: number;
  to: number;
  changes: FieldChange[];
}

export interface EvidenceItem {
  kind: string;
  id: string;
  label?: string;
  detail?: string;
  artifactId?: string;
  missing: boolean;
}

export interface BulkResult {
  succeeded: number;
  failed: number;
  results: { id: string; ok: boolean; code?: string; message?: string }[];
}

export interface ImportRow {
  row: number;
  action: "CREATE" | "UPDATE" | "UNCHANGED" | "DUPLICATE" | "ERROR";
  key?: string;
  title?: string;
  errors: string[];
  changes: FieldChange[];
}

export interface ImportPreview {
  format: "CSV" | "JSON" | "XLSX";
  dryRun: boolean;
  applied: boolean;
  rows: ImportRow[];
  summary: Record<string, number>;
}

export interface GenerationTotals {
  created: number;
  updated: number;
  unchanged: number;
  duplicate: number;
  proposed: number;
  invalid: number;
}

export interface GenerationRun {
  id: string;
  state: string;
  input: Record<string, unknown>;
  totals?: GenerationTotals;
  createdAt: string;
  finishedAt?: string;
  /** What the AI design agents actually did (from the finished job), not what was requested. */
  ai?:
    | "USED"
    | "NOT_REQUESTED"
    | "NO_AGENTS"
    | "NO_PROVIDER"
    | "BUDGET_EXHAUSTED"
    | "FAILED";
}

/**
 * How a run's cases were produced, from what actually ran. A run that asked for AI but had no usable provider shows
 * "Evidence rules only": rule output is never labelled as AI output.
 */
export function generationSourceLabel(run: Pick<GenerationRun, "ai" | "input">): string {
  switch (run.ai) {
    case "USED":
      return "Evidence rules + AI agents";
    case "BUDGET_EXHAUSTED":
      return "Evidence rules + AI agents (stopped: AI budget exhausted)";
    case "NO_PROVIDER":
      return "Evidence rules only (no usable AI provider)";
    case "NO_AGENTS":
      return "Evidence rules only (no AI agents selected)";
    case "FAILED":
      return "Evidence rules only (AI agents failed)";
    case "NOT_REQUESTED":
      return "Evidence rules only";
    default:
      return run.input["useAi"] === false ? "Evidence rules only" : "Not reported yet";
  }
}

export interface GenerationResult {
  id: string;
  generationJobId: string;
  status:
    | "PROPOSED"
    | "ACCEPTED"
    | "REJECTED"
    | "DUPLICATE"
    | "UNCHANGED"
    | "INVALID";
  reasonCode?: string;
  agent?: string;
  moduleId?: string;
  testCaseId?: string;
  testCaseKey?: string;
  similarCaseId?: string;
  content: TestCaseContent;
  rejectionReason?: string;
  createdAt: string;
  decidedAt?: string;
}

export interface GenerationPolicy {
  autoAccept: boolean;
  approveHighRisk: boolean;
  approveLowConfidence: boolean;
  approveUnverified: boolean;
  maxCasesPerRun: number;
  updatedAt?: string;
}

export const REQUIREMENT_SOURCE_KINDS = [
  "USER_STORIES",
  "ACCEPTANCE_CRITERIA",
  "REQUIREMENTS",
  "BUSINESS_RULES",
  "OPENAPI",
  "CSV",
] as const;

export interface RequirementSource {
  id: string;
  kind: string;
  name: string;
  mediaType: string;
  sizeBytes: number;
  itemCount: number;
  createdAt: string;
}

export interface RequirementUploadResult {
  source: RequirementSource;
  created: number;
  existing: number;
  warnings: string[];
}

export interface Requirement {
  id: string;
  key: string;
  kind: string;
  title: string;
  body?: string;
  status: "PROPOSED" | "APPROVED" | "REJECTED" | "RETIRED";
  sourceId: string;
  parentId?: string;
  moduleId?: string;
  externalRef?: string;
  testCaseCount: number;
  createdAt: string;
}

export interface TraceTarget {
  kind: string;
  id: string;
  label: string;
  detail?: string;
}

export interface TraceabilityRow {
  target: TraceTarget;
  testCases: { id: string; key: string; status: TestCaseStatus }[];
  scripts: number;
}

export interface CoverageCount {
  total: number;
  covered: number;
}

export interface CoverageReport {
  discovered: {
    modules: CoverageCount;
    pages: CoverageCount;
    elements: CoverageCount;
    endpoints: CoverageCount;
  };
  requirements: { total: number; covered: number; proposed: number };
  automation: {
    cases: number;
    byStatus: Record<string, number>;
    withScripts: number;
  };
  gaps: {
    pagesWithoutCases: TraceTarget[];
    endpointsWithoutCases: TraceTarget[];
    requirementsWithoutCases: TraceTarget[];
    unverifiedCases: number;
    blockedCases: number;
  };
  statement: string;
  generatedAt: string;
}

// --- lifecycle -------------------------------------------------------------------------------------------------

/** Allowed transitions (mirrors the backend; the backend also checks completeness, scripts and reasons). */
export const TRANSITIONS: Record<TestCaseStatus, readonly TestCaseStatus[]> = {
  DRAFT: ["VALIDATED", "BLOCKED", "DEPRECATED", "ARCHIVED"],
  VALIDATED: ["DRAFT", "READY_FOR_AUTOMATION", "BLOCKED", "DEPRECATED"],
  READY_FOR_AUTOMATION: ["VALIDATED", "AUTOMATED", "BLOCKED", "DEPRECATED"],
  AUTOMATED: ["READY_FOR_AUTOMATION", "BLOCKED", "DEPRECATED"],
  BLOCKED: ["DRAFT", "DEPRECATED"],
  DEPRECATED: ["DRAFT", "ARCHIVED"],
  ARCHIVED: [],
};

/** Reasons a case cannot be marked automated, shown before the request (the backend decides). */
export function automationBlockers(c: TestCaseDetail): string[] {
  const out: string[] = [];
  if (c.content.automationFeasibility === "MANUAL_ONLY")
    out.push("The case is manual only");
  if (c.content.confidence === "LOW") out.push("Confidence is low");
  const verified =
    c.content.expectedResults.some(
      (e) => e.basis === "OBSERVED" || e.basis === "DOCUMENTED",
    ) ||
    c.content.steps.some(
      (s) => s.expected && (s.basis === "OBSERVED" || s.basis === "DOCUMENTED"),
    );
  if (!verified)
    out.push("No expectation is backed by evidence or an approved requirement");
  if (c.scriptCount === 0) out.push("No test script is linked");
  return out;
}

// --- editing form ----------------------------------------------------------------------------------------------

export interface CaseForm {
  title: string;
  description: string;
  category: TestCategory;
  subcategory: ScenarioType;
  priority: Priority;
  severity: Severity;
  mutationRisk: MutationRisk;
  automationFeasibility: AutomationFeasibility;
  confidence: Confidence;
  requiredRole: string;
  tags: string;
  preconditions: string;
  /** One step per line: `action => [BASIS] expected` (the expected part is optional). */
  steps: string;
  /** One per line: `[BASIS] text` (DOCUMENTED when no basis is given). */
  expectedResults: string;
  environmentRestrictions: string;
  assumptions: string;
}

export const EMPTY_FORM: CaseForm = {
  title: "",
  description: "",
  category: "FUNCTIONAL",
  subcategory: "POSITIVE",
  priority: "P2",
  severity: "MAJOR",
  mutationRisk: "NONE",
  automationFeasibility: "AUTOMATABLE",
  confidence: "MEDIUM",
  requiredRole: "",
  tags: "",
  preconditions: "",
  steps: "",
  expectedResults: "",
  environmentRestrictions: "",
  assumptions: "",
};

const BASIS = /^\s*\[(OBSERVED|DOCUMENTED|INFERRED|UNKNOWN)\]\s*(.*)$/i;

const lines = (s: string): string[] =>
  s
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);

const list = (s: string): string[] =>
  s
    .split(/[;,]/)
    .map((l) => l.trim())
    .filter(Boolean);

function withBasis(
  text: string,
  dflt: EvidenceBasis,
): { text: string; basis: EvidenceBasis } {
  const m = BASIS.exec(text);
  return m
    ? { text: m[2]!.trim(), basis: m[1]!.toUpperCase() as EvidenceBasis }
    : { text: text.trim(), basis: dflt };
}

export function toForm(c: TestCaseContent): CaseForm {
  return {
    title: c.title,
    description: c.description ?? "",
    category: c.category,
    subcategory: c.subcategory,
    priority: c.priority,
    severity: c.severity,
    mutationRisk: c.mutationRisk,
    automationFeasibility: c.automationFeasibility,
    confidence: c.confidence,
    requiredRole: c.requiredRole ?? "",
    tags: c.tags.join("; "),
    preconditions: c.preconditions.join("\n"),
    steps: c.steps
      .map((s) =>
        s.expected
          ? `${s.action} => [${s.basis ?? "UNKNOWN"}] ${s.expected}`
          : s.action,
      )
      .join("\n"),
    expectedResults: c.expectedResults
      .map((e) => `[${e.basis}] ${e.text}`)
      .join("\n"),
    environmentRestrictions: c.environmentRestrictions.join("; "),
    assumptions: c.assumptions.join("\n"),
  };
}

/** Content from the form; parts the form does not edit (test data, evidence, dependencies) come from `base`. */
export function fromForm(f: CaseForm, base?: TestCaseContent): TestCaseContent {
  const steps: TestStep[] = lines(f.steps).map((line) => {
    const [action, expected] = line.split(/\s*=>\s*/, 2);
    if (!expected) return { action: action!.trim() };
    const e = withBasis(expected, "DOCUMENTED");
    return { action: action!.trim(), expected: e.text, basis: e.basis };
  });
  return {
    title: f.title.trim(),
    ...(f.description.trim() ? { description: f.description.trim() } : {}),
    ...(base?.intent ? { intent: base.intent } : {}),
    category: f.category,
    subcategory: f.subcategory,
    priority: f.priority,
    severity: f.severity,
    tags: list(f.tags),
    preconditions: lines(f.preconditions),
    testData: base?.testData ?? [],
    steps,
    expectedResults: lines(f.expectedResults).map((l) =>
      withBasis(l, "DOCUMENTED"),
    ),
    evidenceRefs: (base?.evidenceRefs ?? []).map(({ kind, id }) => ({
      kind,
      id,
    })),
    ...(f.requiredRole.trim() ? { requiredRole: f.requiredRole.trim() } : {}),
    environmentRestrictions: list(f.environmentRestrictions),
    mutationRisk: f.mutationRisk,
    automationFeasibility: f.automationFeasibility,
    confidence: f.confidence,
    dependencies: base?.dependencies ?? [],
    assumptions: lines(f.assumptions),
  };
}

/** Short human text for a field change value. */
export function changeText(v: unknown): string {
  if (v === undefined || v === null || v === "") return "—";
  if (typeof v === "string") return v;
  return JSON.stringify(v);
}
