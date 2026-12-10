/**
 * Test execution (Phase 8): views of the backend's execution, schedule, CI token and limits APIs
 * (packages/contracts/schemas/v1/execution.schema.json), plus pure UI helpers.
 */
import type { DiscoveryInput } from "./types";

export type Engine = "CHROMIUM" | "FIREFOX" | "WEBKIT" | "CHROME" | "EDGE";
export type Device = "DESKTOP" | "MOBILE" | "TABLET";
export type ExecutionMode =
  | "CASES"
  | "SCRIPTS"
  | "MODULES"
  | "CATEGORY"
  | "PROJECT"
  | "SMOKE"
  | "REGRESSION"
  | "TAGS"
  | "RERUN_FAILED";
export type ExecutionRunState =
  | "QUEUED"
  | "PREPARING"
  | "RUNNING"
  | "CANCELLING"
  | "CANCELLED"
  | "COMPLETED"
  | "PARTIALLY_COMPLETED"
  | "FAILED";
export type ShardState =
  | "QUEUED"
  | "PREPARING"
  | "RUNNING"
  | "CANCELLING"
  | "CANCELLED"
  | "COMPLETED"
  | "FAILED";
export type TestOutcome =
  | "PASSED"
  | "FAILED"
  | "SKIPPED"
  | "TIMED_OUT"
  | "INTERRUPTED"
  | "FLAKY"
  | "NOT_RUN";
export type ArtifactMode = "OFF" | "ON" | "ON_FAILURE";

export const ENGINES: readonly Engine[] = [
  "CHROMIUM",
  "FIREFOX",
  "WEBKIT",
  "CHROME",
  "EDGE",
];
export const DEVICES: readonly Device[] = ["DESKTOP", "MOBILE", "TABLET"];
export const RUN_STATES: readonly ExecutionRunState[] = [
  "QUEUED",
  "PREPARING",
  "RUNNING",
  "CANCELLING",
  "CANCELLED",
  "COMPLETED",
  "PARTIALLY_COMPLETED",
  "FAILED",
];
export const ACTIVE_RUN_STATES: readonly ExecutionRunState[] = [
  "QUEUED",
  "PREPARING",
  "RUNNING",
  "CANCELLING",
];
export const OUTCOMES: readonly TestOutcome[] = [
  "PASSED",
  "FAILED",
  "FLAKY",
  "TIMED_OUT",
  "INTERRUPTED",
  "SKIPPED",
  "NOT_RUN",
];
/** Modes a user starts directly (re-runs start from a finished run). */
export const START_MODES: readonly ExecutionMode[] = [
  "PROJECT",
  "SMOKE",
  "REGRESSION",
  "CASES",
  "SCRIPTS",
  "MODULES",
  "CATEGORY",
  "TAGS",
];

/** Engine names as shown: WebKit is Playwright's WebKit build, not Safari. */
export const ENGINE_LABEL: Record<Engine, string> = {
  CHROMIUM: "Chromium",
  FIREFOX: "Firefox",
  WEBKIT: "WebKit (not Safari)",
  CHROME: "Google Chrome",
  EDGE: "Microsoft Edge",
};

export interface BrowserTarget {
  engine: Engine;
  device: Device;
}

export interface ExecutionSelection {
  mode: ExecutionMode;
  caseIds?: string[];
  scriptIds?: string[];
  moduleIds?: string[];
  categories?: string[];
  tags?: string[];
  rerunOf?: string;
}

export interface ExecutionConfig {
  browsers?: BrowserTarget[];
  workers?: number;
  shards?: number;
  retries?: number;
  testTimeoutMs?: number;
  runTimeoutMinutes?: number;
  headless?: boolean;
  screenshots?: ArtifactMode;
  video?: ArtifactMode;
  trace?: ArtifactMode;
  failureBehavior?: "CONTINUE" | "STOP_AFTER_FAILURES";
  maxFailures?: number;
  role?: string;
  testDataProfile?: string;
  includeMutations?: boolean;
}

export interface ExecutionRequest {
  environmentId: string;
  selection: ExecutionSelection;
  config?: ExecutionConfig;
  publicationNumber?: number;
}

export interface RunCounts {
  selected: number;
  executed: number;
  passed: number;
  failed: number;
  skipped: number;
  timedOut: number;
  interrupted: number;
  flaky: number;
  notRun: number;
  retries: number;
}

export interface BrowserCheck {
  project: string;
  engine: Engine;
  device: Device;
  available: boolean;
  version?: string;
  reason?: string;
}

export interface ShardView {
  index: number;
  total: number;
  state: ShardState;
  attempt: number;
  jobId?: string;
  workerId?: string;
  heartbeatAt?: string;
  tests?: number;
  error?: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface RunView {
  id: string;
  projectId: string;
  environmentId: string;
  environmentName?: string;
  scheduleId?: string;
  rerunOf?: string;
  trigger: string;
  mode: ExecutionMode;
  state: ExecutionRunState;
  selection: ExecutionSelection;
  config: ExecutionConfig;
  isolation?: string;
  publicationNumber: number;
  manifestSha256?: string;
  counts: RunCounts;
  browsers?: BrowserCheck[];
  shards?: ShardView[];
  reportState?: "PENDING" | "READY" | "FAILED" | "NONE";
  blocked?: string[];
  durationMs?: number;
  error?: string;
  requestedBy?: string;
  createdAt: string;
  updatedAt: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface TestError {
  message: string;
  stack?: string;
  location?: string;
}

export interface TestView {
  id: string;
  testKey: string;
  testCaseId?: string;
  testCaseKey?: string;
  testScriptId?: string;
  path: string;
  title: string;
  project: string;
  engine?: Engine;
  device?: Device;
  module?: string;
  category?: string;
  outcome: TestOutcome;
  attempts: number;
  durationMs?: number;
  error?: TestError;
  shard?: number;
}

export interface ArtifactView {
  id: string;
  kind: string;
  name: string;
  contentType: string;
  sizeBytes: number;
  sha256?: string;
  testId?: string;
  attemptId?: string;
  createdAt: string;
  expiresAt?: string;
}

export interface AttemptView {
  id: string;
  retry: number;
  status: string;
  durationMs?: number;
  error?: TestError;
  startedAt?: string;
  artifacts?: ArtifactView[];
}

export interface TestDetail {
  test: TestView;
  attempts: AttemptView[];
}

export interface GroupSummary {
  key: string;
  label?: string;
  counts: RunCounts;
  durationMs?: number;
}

export interface ExecutionSummary {
  counts: RunCounts;
  browsers: GroupSummary[];
  modules: GroupSummary[];
  categories: GroupSummary[];
}

export interface TrendPoint {
  runId: string;
  createdAt: string;
  state: ExecutionRunState;
  counts: RunCounts;
  durationMs?: number;
}

export interface ExecutionPreview {
  publicationNumber: number;
  files: string[];
  cases: number;
  serialTags: string[];
  blockedTests: number;
  blocked: string[];
  roles: string[];
  rolesWithoutProfile: string[];
}

export type ScheduleKind = "EXECUTION" | "EXPLORATION";
export type MissedPolicy = "RUN_ONCE" | "SKIP";

/** Exactly one of cronExpression (recurring) and runAt (one-time); EXECUTION needs selection, EXPLORATION exploration. */
export interface ScheduleInput {
  name: string;
  environmentId: string;
  kind?: ScheduleKind;
  cronExpression?: string;
  runAt?: string;
  timezone?: string;
  missedPolicy?: MissedPolicy;
  enabled?: boolean;
  selection?: ExecutionSelection;
  config?: ExecutionConfig;
  exploration?: Partial<DiscoveryInput> & {
    environmentId: string;
    url: string;
  };
}

export interface ScheduleView {
  id: string;
  name: string;
  environmentId: string;
  kind: ScheduleKind;
  cronExpression?: string;
  runAt?: string;
  timezone: string;
  missedPolicy: MissedPolicy;
  missedCount: number;
  lastMissedAt?: string;
  selection?: ExecutionSelection;
  config?: ExecutionConfig;
  exploration?: Partial<DiscoveryInput> & {
    environmentId: string;
    url: string;
  };
  enabled: boolean;
  nextRunAt?: string;
  lastRunAt?: string;
  lastRunId?: string;
  lastError?: string;
  createdBy?: string;
  createdAt: string;
}

export interface CiTokenView {
  id: string;
  name: string;
  prefix: string;
  createdBy?: string;
  createdAt: string;
  lastUsedAt?: string;
  expiresAt?: string;
  revokedAt?: string;
}

export interface CiTokenCreated {
  view: CiTokenView;
  token: string;
}

export interface ExecutionLimits {
  maxWorkers: number;
  maxShards: number;
  maxRetries: number;
  maxTestTimeoutMs: number;
  maxRunMinutes: number;
  maxConcurrentRuns: number;
  allowedEngines: Engine[];
  allowHeaded: boolean;
  allowVideo: boolean;
  isolation: "PROCESS" | "CONTAINER";
  containerCpus: number;
  containerMemoryMb: number;
  artifactRetentionDays: number;
  updatedAt?: string;
}

// --- helpers -----------------------------------------------------------------------------------------------------

export function isActive(state: ExecutionRunState): boolean {
  return ACTIVE_RUN_STATES.includes(state);
}

/** Pass rate over executed tests (flaky counts as passed: it passed on retry), null before anything ran. */
export function passRate(c: RunCounts): number | null {
  const executed = c.passed + c.failed + c.flaky + c.timedOut + c.interrupted;
  if (executed === 0) return null;
  return Math.round(((c.passed + c.flaky) / executed) * 1000) / 10;
}

/** RunCounts in the shape of the shared result charts (timed-out and interrupted are shown together). */
export function chartCounts(c: RunCounts) {
  return {
    total: c.selected,
    passed: c.passed,
    failed: c.failed,
    skipped: c.skipped + c.notRun,
    flaky: c.flaky,
    error: c.interrupted,
    timedOut: c.timedOut,
  };
}

/** Splits a comma/whitespace separated list into trimmed, de-duplicated values. */
export function splitList(raw: string): string[] {
  return [
    ...new Set(
      raw
        .split(/[\s,]+/)
        .map((s) => s.trim())
        .filter(Boolean),
    ),
  ];
}

/** Builds the selection for a mode from the dialog's free-text list. */
export function selectionFor(
  mode: ExecutionMode,
  list: string,
): ExecutionSelection {
  const values = splitList(list);
  switch (mode) {
    case "CASES":
      return { mode, caseIds: values };
    case "SCRIPTS":
      return { mode, scriptIds: values };
    case "MODULES":
      return { mode, moduleIds: values };
    case "CATEGORY":
      return { mode, categories: values };
    case "TAGS":
      return { mode, tags: values };
    default:
      return { mode };
  }
}

/** Which free-text list a mode needs, or null. */
export function listLabel(mode: ExecutionMode): string | null {
  switch (mode) {
    case "CASES":
      return "Test case IDs";
    case "SCRIPTS":
      return "Script IDs";
    case "MODULES":
      return "Module IDs";
    case "CATEGORY":
      return "Categories (e.g. ui, api)";
    case "TAGS":
      return "Tags (e.g. smoke, checkout)";
    default:
      return null;
  }
}

export function formatBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(1)} MB`;
}
