/**
 * Intelligent maintenance (Phase 9): views of the backend's maintenance APIs
 * (packages/contracts/schemas/v1/maintenance.schema.json), plus pure UI helpers.
 */

export type Confidence = "HIGH" | "MEDIUM" | "LOW";
export type ChangeClassification =
  | "NEW"
  | "MODIFIED"
  | "REMOVED"
  | "LOCATOR"
  | "API_CONTRACT"
  | "BUSINESS_RULE"
  | "PERMISSION"
  | "VISUAL"
  | "INTEGRATION"
  | "UNCERTAIN";
export type ReportState = "BASELINE" | "NO_CHANGES" | "CHANGES";
export type Regeneration =
  "NONE" | "SKIPPED" | "QUEUED" | "PENDING_REVIEW" | "FAILED";
export type RepairState =
  "PROPOSED" | "APPLIED" | "PUBLISHED" | "REJECTED" | "FAILED" | "SUPERSEDED";
export type FailureCategory =
  | "APPLICATION_DEFECT"
  | "AUTOMATION_DEFECT"
  | "LOCATOR"
  | "ENVIRONMENT"
  | "AUTH"
  | "TEST_DATA"
  | "INFRASTRUCTURE"
  | "FLAKY"
  | "UNKNOWN";
export type FlakyState =
  | "STABLE"
  | "SUSPECTED"
  | "FLAKY"
  | "QUARANTINED"
  | "INVESTIGATING"
  | "RESTORED";

export interface ChangeReportSummary {
  id: string;
  environmentId: string;
  appRole: string;
  explorationId: string;
  baselineExplorationId?: string | null;
  explorationState: string;
  state: ReportState;
  counts: Record<string, number>;
  regeneration: Regeneration;
  regenerationNote?: string | null;
  scriptRunId?: string | null;
  affectedModules: string[];
  createdAt: string;
  processedAt?: string | null;
}

export interface ChangeItem {
  id: string;
  classification: ChangeClassification;
  targetKind: string;
  refId?: string | null;
  previousRefId?: string | null;
  moduleId?: string | null;
  summary: string;
  confidence: Confidence;
  verified: boolean;
  affectsScripts: boolean;
  impactedCases: string[];
}

export interface ChangeReport {
  report: ChangeReportSummary;
  items: ChangeItem[];
}

export interface MaintenancePolicy {
  autoRegenerate: boolean;
  autoPublishRepairs: boolean;
  flakyWindow: number;
  flakyThreshold: number;
  restoreAfterPasses: number;
}

export interface LocatorRepair {
  id: string;
  testCaseId: string;
  testCaseKey: string;
  source: "CHANGE_DETECTION" | "FAILURE";
  originalLocator: string;
  candidateLocator: string;
  confidence: Confidence;
  rationale: string;
  checks: string[];
  state: RepairState;
  caseVersionBefore: number;
  caseVersionAfter?: number | null;
  scriptRunId?: string | null;
  error?: string | null;
  createdAt: string;
}

export interface FailureAnalysis {
  id: string;
  runId: string;
  executionTestId: string;
  testCaseId?: string | null;
  testKey: string;
  title: string;
  source: "RULES" | "AI";
  category: FailureCategory;
  confidence: Confidence;
  basis: "SIGNAL" | "INFERENCE";
  summary: string;
  suggestedAction?: string | null;
  review: "UNREVIEWED" | "CONFIRMED" | "REJECTED";
  createdAt: string;
}

export interface FlakyTest {
  testKey: string;
  testCaseId?: string | null;
  path: string;
  title: string;
  projectName: string;
  state: FlakyState;
  runsObserved: number;
  flakyRuns: number;
  failedRuns: number;
  consecutivePasses: number;
  recent: string[];
  restorable: boolean;
  reason?: string | null;
  updatedAt: string;
}

export interface ReconciliationFinding {
  kind: string;
  path?: string | null;
  detail: string;
  action: string;
}

export interface Reconciliation {
  id: string;
  publicationNumber: number;
  mode: "CHECK" | "REPAIR";
  state: "CONSISTENT" | "REPAIRED" | "CONFLICTS" | "INCONSISTENT";
  counts: Record<string, number>;
  findings: ReconciliationFinding[];
  createdAt: string;
}

export interface GitSettings {
  enabled: boolean;
  branch: string;
  protectedBranches: string[];
  authorName: string;
  authorEmail: string;
  lastPublication: number;
  lastCommit?: string | null;
  lastError?: string | null;
  gitAvailable: boolean;
}

export interface GitExport {
  id: string;
  publicationNumber: number;
  branch: string;
  commit?: string | null;
  state: "COMMITTED" | "NO_CHANGES" | "REFUSED" | "FAILED";
  message: string;
  createdAt: string;
}

type Tone = "success" | "warning" | "danger" | "neutral" | "info";

export const CLASSIFICATION_TONE: Record<ChangeClassification, Tone> = {
  NEW: "info",
  MODIFIED: "info",
  REMOVED: "danger",
  LOCATOR: "warning",
  API_CONTRACT: "warning",
  BUSINESS_RULE: "warning",
  PERMISSION: "warning",
  VISUAL: "neutral",
  INTEGRATION: "warning",
  UNCERTAIN: "neutral",
};

/** Classification counts of a report, largest first ("3 locator, 1 business rule"). */
export function summarizeCounts(counts: Record<string, number>): string {
  const entries = Object.entries(counts).filter(([, n]) => n > 0);
  if (entries.length === 0) return "no changes";
  return entries
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
    .map(([k, n]) => `${n} ${k.toLowerCase().replace(/_/g, " ")}`)
    .join(", ");
}

/** How an analysis is labelled: only platform observations are facts; everything else awaits review. */
export function analysisLabel(
  a: Pick<FailureAnalysis, "basis" | "review">,
): string {
  if (a.review === "CONFIRMED") return "Confirmed by a reviewer";
  if (a.review === "REJECTED") return "Rejected by a reviewer";
  return a.basis === "SIGNAL" ? "Observed" : "Inference (unconfirmed)";
}

/** Share of observed runs that were flaky, as a whole percentage (0 when nothing was observed). */
export function flakyRate(
  t: Pick<FlakyTest, "runsObserved" | "flakyRuns">,
): number {
  if (t.runsObserved <= 0) return 0;
  return Math.round((t.flakyRuns / t.runsObserved) * 100);
}

/** Decisions a person may take for a test in a given state (nothing is ever disabled automatically). */
export function flakyDecisions(
  state: FlakyState,
): Array<"QUARANTINED" | "INVESTIGATING" | "RESTORED"> {
  switch (state) {
    case "QUARANTINED":
      return ["INVESTIGATING", "RESTORED"];
    case "INVESTIGATING":
      return ["QUARANTINED", "RESTORED"];
    case "RESTORED":
    case "STABLE":
      return ["QUARANTINED"];
    default:
      return ["QUARANTINED", "INVESTIGATING"];
  }
}

/** The branch rule the server enforces: Q-AI never writes to a protected branch. */
export function isProtectedBranch(
  branch: string,
  protectedBranches: readonly string[],
): boolean {
  const b = branch.trim();
  return protectedBranches.some((p) =>
    p.endsWith("*") ? b.startsWith(p.slice(0, -1)) : b === p,
  );
}
