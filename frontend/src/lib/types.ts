/**
 * API shapes used by the UI. They mirror packages/contracts/schemas/v1 (the source of truth; the backend
 * is checked against those schemas by SecurityContractConformanceTest).
 */

import type {
  AutomationFeasibility,
  Confidence,
  EvidenceBasis,
  MutationRisk,
  ScenarioType,
  Severity,
  TestCaseStatus,
} from "./testcases";

export type UserStatus = "PENDING" | "ACTIVE" | "DISABLED" | "LOCKED";

export interface User {
  id: string;
  email: string;
  displayName: string;
  status: UserStatus;
  mfaEnabled: boolean;
  lastLoginAt?: string | null;
  activatedAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface AuthToken {
  accessToken: string;
  tokenType: "Bearer";
  expiresIn: number;
  accessTokenExpiresAt: string;
  sessionExpiresAt: string;
  sessionId: string;
  user: User;
  globalRoles: string[];
}

export interface UserSession {
  id: string;
  createdAt: string;
  lastRefreshedAt: string;
  expiresAt: string;
  clientIp?: string | null;
  userAgent?: string | null;
  current: boolean;
}

export interface Page<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface OneTimeLink {
  url: string;
  expiresAt: string;
}

export interface CreatedUser {
  user: User;
  activationLink: OneTimeLink;
}

export interface Permission {
  code: string;
  scope: "GLOBAL" | "PROJECT";
  description: string;
}

export interface Role {
  id: string;
  code: string;
  name: string;
  description?: string | null;
  scope: "GLOBAL" | "PROJECT";
  system: boolean;
  permissions: string[];
}

export interface ExecutionPolicy {
  maxParallelRuns?: number;
  maxRunMinutes?: number;
  allowMutationTesting?: boolean;
  allowScheduledRuns?: boolean;
}

export interface GenerationPolicy {
  requireHumanReview?: boolean;
  maxTestsPerRequest?: number;
  allowSelfHealing?: boolean;
}

export interface Project {
  id: string;
  key: string;
  name: string;
  description?: string | null;
  status: "ACTIVE" | "ARCHIVED";
  applicationName?: string | null;
  applicationDescription?: string | null;
  allowedDomains?: string[];
  executionPolicy?: ExecutionPolicy;
  generationPolicy?: GenerationPolicy;
  artifactRetentionDays?: number;
  aiMonthlyTokenLimit?: number | null;
  aiMonthlyCostLimitUsd?: number | null;
  archivedAt?: string | null;
  createdAt: string;
  updatedAt: string;
  version: number;
}

export interface ProjectMember {
  userId: string;
  email?: string | null;
  displayName?: string | null;
  status?: UserStatus | null;
  role: string;
  addedAt: string;
}

export type EnvironmentKind = "DEV" | "QA" | "STAGING" | "PROD" | "OTHER";

export interface ExecutionRestrictions {
  readOnly?: boolean | null;
  maxParallelRuns?: number | null;
  blockedPaths?: string[] | null;
  requireApproval?: boolean | null;
}

export interface Environment {
  id: string;
  projectId: string;
  key: string;
  name: string;
  kind: EnvironmentKind;
  baseUrl: string;
  apiBaseUrl?: string | null;
  allowedOrigins?: string[];
  variables?: Record<string, string>;
  executionRestrictions?: ExecutionRestrictions | null;
  allowMutation?: boolean;
  isDefault: boolean;
  createdAt: string;
  updatedAt: string;
  version?: number;
}

export const CREDENTIAL_KINDS = [
  "USERNAME_PASSWORD",
  "API_KEY",
  "API_TOKEN",
  "OAUTH_CLIENT",
  "STORAGE_STATE",
  "SERVICE_CREDENTIAL",
  "TOTP_SEED",
] as const;
export type CredentialKind = (typeof CREDENTIAL_KINDS)[number];

/** Public credential view: metadata and masked display only; the secret is write-only. */
export interface Credential {
  id: string;
  projectId: string;
  environmentId?: string | null;
  name: string;
  kind: CredentialKind;
  provider?: string | null;
  username?: string | null;
  maskedSecret: string;
  secretVersion: number;
  status: "ACTIVE" | "REVOKED";
  encryptionKeyId: string;
  createdAt: string;
  updatedAt: string;
  rotatedAt?: string | null;
  revokedAt?: string | null;
}

export const AUTH_PROFILE_KINDS = [
  "MANUAL_BROWSER",
  "USERNAME_PASSWORD",
  "COOKIE_SESSION",
  "TOKEN",
  "STORAGE_STATE",
] as const;
export type AuthProfileKind = (typeof AUTH_PROFILE_KINDS)[number];

export interface AuthProfile {
  id: string;
  projectId: string;
  environmentId: string;
  name: string;
  kind: AuthProfileKind;
  appRole?: string | null;
  credentialId?: string | null;
  loginUrl?: string | null;
  settings?: Record<string, unknown> | null;
  requiresInteraction: boolean;
  createdAt: string;
  updatedAt: string;
  version: number;
}

export interface NetworkAllowlistEntry {
  id: string;
  kind: "CIDR" | "HOST";
  value: string;
  description?: string | null;
  approvedBy?: string | null;
  createdAt: string;
}

export interface AuditEvent {
  id: string;
  occurredAt: string;
  actor: { type: string; id?: string | null };
  action: string;
  resourceType?: string | null;
  resourceId?: string | null;
  projectId?: string | null;
  outcome: string;
  correlationId?: string | null;
  clientIp?: string | null;
  details?: Record<string, unknown> | null;
}

// --- Phase 3: observability and dashboard (contracts: platform-event, dashboard, studio, listing) ---

export type EventSeverity = "DEBUG" | "INFO" | "WARN" | "ERROR";
export const EVENT_SEVERITIES: EventSeverity[] = [
  "DEBUG",
  "INFO",
  "WARN",
  "ERROR",
];
export type EventStage =
  | "SYSTEM"
  | "EXPLORATION"
  | "AGENT_TASK"
  | "AI_REQUEST"
  | "TEST_DESIGN"
  | "SCRIPT_GENERATION"
  | "VALIDATION"
  | "PUBLICATION"
  | "EXECUTION";
export const EVENT_STAGES: EventStage[] = [
  "SYSTEM",
  "EXPLORATION",
  "AGENT_TASK",
  "AI_REQUEST",
  "TEST_DESIGN",
  "SCRIPT_GENERATION",
  "VALIDATION",
  "PUBLICATION",
  "EXECUTION",
];

export interface PlatformEvent {
  eventId: string;
  eventType: string;
  timestamp: string;
  projectId: string;
  jobId?: string;
  runId?: string;
  correlationId?: string;
  agentId?: string;
  moduleName?: string;
  stage: EventStage;
  severity: EventSeverity;
  message: string;
  metadata?: Record<string, unknown>;
  progressPercent?: number;
  sequenceNumber: number;
}

export interface EventPage {
  items: PlatformEvent[];
  latestSequence: number;
  hasMore: boolean;
}

export const TEST_CATEGORIES = [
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
] as const;
export type TestCategory = (typeof TEST_CATEGORIES)[number];
export const BROWSERS = ["CHROMIUM", "FIREFOX", "WEBKIT"] as const;
export type Browser = (typeof BROWSERS)[number];

export interface ResultCounts {
  total: number;
  passed: number;
  failed: number;
  skipped: number;
  flaky: number;
  error: number;
  timedOut: number;
}

export interface DashboardOverview {
  generatedAt: string;
  windowDays: number;
  projectIds: string[];
  projects: { total: number; active: number; archived: number };
  modules: { total: number };
  testCases?: {
    total: number;
    byCategory: { category: string; count: number }[];
  };
  scripts?: { total: number; published: number };
  activeJobs: { exploration: number; generation: number; execution: number };
  results?: ResultCounts;
  browsers: { browser: string; counts: ResultCounts }[];
  coverage: {
    modulesWithTests: number;
    modulesTotal: number;
    casesWithScripts: number;
    casesTotal: number;
    pagesMapped: number;
    pagesTotal: number;
  };
  aiUsage?: {
    month: string;
    inputTokens: number;
    outputTokens: number;
    totalTokens: number;
    estimatedCostUsd: number;
    tokenLimit?: number;
    costLimitUsd?: number;
    byModel: {
      provider: string;
      model: string;
      totalTokens: number;
      estimatedCostUsd: number;
      requests: number;
    }[];
  };
  recentActivity: PlatformEvent[];
  restricted: { section: string; reason: string }[];
}

export interface TrendDay {
  date: string;
  passed: number;
  failed: number;
  skipped: number;
  flaky: number;
  otherResults: number;
  jobsCreated: number;
  jobsFailed: number;
  totalTokens: number;
  estimatedCostUsd: number;
}

export interface Trends {
  windowDays: number;
  days: TrendDay[];
}

export interface ModuleNode {
  id: string;
  parentModuleId?: string;
  key: string;
  name: string;
  description?: string;
  source: "DISCOVERED" | "MANUAL";
  status: "ACTIVE" | "DEPRECATED" | "REMOVED";
  changeStatus: "UNKNOWN" | "UNCHANGED" | "CHANGED" | "NEW" | "REMOVED";
  pageCount: number;
  testCaseCount: number;
  scriptCount: number;
  categories: TestCategory[];
  lastExploredAt?: string;
  lastGeneratedAt?: string;
  lastExecutedAt?: string;
  lastExecutionStatus?: string;
  children: ModuleNode[];
}

export interface ModuleTree {
  modules: ModuleNode[];
  unassignedPageCount: number;
}

export interface PageSummary {
  id: string;
  environmentId: string;
  moduleId?: string;
  url: string;
  title?: string;
  firstSeenAt: string;
  lastSeenAt: string;
}

export type JobState =
  | "QUEUED"
  | "RUNNING"
  | "PAUSED"
  | "CANCELLING"
  | "CANCELLED"
  | "SUCCEEDED"
  | "PARTIALLY_SUCCEEDED"
  | "FAILED";

export interface Job {
  id: string;
  projectId?: string;
  type: string;
  queue: string;
  state: JobState;
  priority: number;
  attempt: number;
  maxAttempts: number;
  correlationId: string;
  payload: Record<string, unknown>;
  progress?: Record<string, unknown>;
  error?: { code: string; message: string; retryable: boolean };
  cancelRequested: boolean;
  pauseRequested: boolean;
  createdAt: string;
  updatedAt: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface ProjectJob {
  job: Job;
  workerAvailable: boolean;
}

export type CheckStatus = "PASS" | "WARN" | "FAIL";

export interface PreflightResult {
  ok: boolean;
  checks: { id: string; status: CheckStatus; message: string }[];
}

export interface StudioOptions {
  providers: string[];
  environments: {
    id: string;
    name: string;
    kind: string;
    baseUrl: string;
    mutationAllowed: boolean;
    isDefault: boolean;
  }[];
  authProfiles: {
    id: string;
    environmentId?: string;
    name: string;
    kind: string;
    requiresInteraction: boolean;
  }[];
  executionPolicy: { maxRunMinutes: number; allowMutationTesting: boolean };
  aiTokensUsedThisMonth: number;
  aiMonthlyTokenLimit?: number;
  explorationWorkerAvailable: boolean;
}

export interface StudioRequest {
  environmentId: string;
  url: string;
  moduleName?: string;
  prompt?: string;
  authProfileId?: string;
  categories: TestCategory[];
  explorationDepth: number;
  provider: string;
  model: string;
  maxTokens: number;
  browsers: Browser[];
  viewport?: { width: number; height: number };
  headless?: boolean;
  maxRunMinutes?: number;
  mode: "READ_ONLY" | "MUTATION";
}

export interface StudioSubmission {
  job: ProjectJob;
  preflight: PreflightResult;
}

export interface AgentMonitor {
  generatedAt: string;
  workers: {
    workerId: string;
    service: string;
    queues: string[];
    jobTypes?: string[];
    status: "ACTIVE" | "STALE";
    concurrency: number;
    activeJobs: number;
    version?: string;
    lastHeartbeatAt: string;
  }[];
  queues: {
    queue: string;
    queued: number;
    running: number;
    paused: number;
    oldestQueuedAt?: string;
  }[];
  agents: {
    taskId: string;
    jobId: string;
    agentType: string;
    kind: string;
    state: JobState;
    attempt: number;
    maxAttempts: number;
    retryCount: number;
    createdAt: string;
    lastActivityAt: string;
    durationMs: number;
    totalTokens?: number;
    estimatedCostUsd?: number;
    provider?: string;
    model?: string;
  }[];
  unavailable: { metric: string; reason: string }[];
}

// --- AI configuration (Phase 4) ---------------------------------------------------------------------------

export type AiAdapter = "ANTHROPIC" | "OPENAI" | "GEMINI";
export type AiTier = "FAST" | "BALANCED" | "DEEP";

export interface AiModel {
  id: string;
  providerKey: string;
  modelId: string;
  tier: AiTier;
  inputUsdPerMtok: number;
  outputUsdPerMtok: number;
  cacheReadUsdPerMtok?: number | null;
  cacheWriteUsdPerMtok?: number | null;
  maxOutputTokens: number;
  contextWindowTokens: number;
  enabled: boolean;
}

export interface AiProvider {
  providerKey: string;
  displayName: string;
  adapter: AiAdapter;
  enabled: boolean;
  dataSharingApproved: boolean;
  approvedBy?: string | null;
  approvedAt?: string | null;
  maxConcurrency: number;
  requestsPerMinute: number;
  requestTimeoutMs: number;
  models: AiModel[];
}

export interface AiAgentOverride {
  enabled?: boolean | null;
  tier?: AiTier | null;
  maxOutputTokens?: number | null;
}

export interface AiPolicy {
  projectId: string;
  configured: boolean;
  allowedProviders: string[];
  fallbackEnabled: boolean;
  jobTokenBudget?: number | null;
  jobCostBudgetMicros?: number | null;
  maxParallelAgents: number;
  agentOverrides: Record<string, AiAgentOverride>;
  monthlyTokenLimit?: number | null;
  monthlyCostLimitUsd?: number | null;
}

export interface TestCaseSummary {
  id: string;
  moduleId?: string;
  key: string;
  title: string;
  priority: "P0" | "P1" | "P2" | "P3";
  category?: TestCategory;
  status: TestCaseStatus;
  source: string;
  currentVersion: number;
  scriptCount: number;
  updatedAt: string;
  modulePath?: string;
  subcategory?: ScenarioType;
  severity?: Severity;
  basis?: EvidenceBasis;
  mutationRisk?: MutationRisk;
  automationFeasibility?: AutomationFeasibility;
  confidence?: Confidence;
  requiredRole?: string;
  tags?: string[];
}

export interface TestScriptSummary {
  id: string;
  testCaseId?: string;
  language: string;
  framework: string;
  path: string;
  status: "DRAFT" | "ACTIVE" | "QUARANTINED" | "DEPRECATED";
  currentVersion: number;
  updatedAt: string;
}

export interface ManifestSummary {
  id: string;
  manifestVersion: number;
  scriptCount: number;
  createdAt: string;
}

export interface ExecutionRunSummary {
  id: string;
  environmentId: string;
  scheduleId?: string;
  state: JobState;
  trigger: string;
  total: number;
  passed: number;
  failed: number;
  skipped: number;
  flaky: number;
  createdAt: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface ExecutionResultSummary {
  id: string;
  testScriptId: string;
  testCaseId?: string;
  status: string;
  browser?: Browser;
  attempt: number;
  durationMs?: number;
  error?: Record<string, unknown>;
  startedAt: string;
  finishedAt?: string;
}

export interface ScheduleSummary {
  id: string;
  environmentId: string;
  name: string;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  nextRunAt?: string;
  lastRunAt?: string;
}

/** POST /api/v1/projects/{p}/discovery/requests (mirrors DiscoveryRequest in discovery.schema.json). */
export interface DiscoveryInput {
  environmentId: string;
  url: string;
  moduleName?: string;
  authProfileId?: string;
  browser: "CHROMIUM" | "FIREFOX" | "WEBKIT" | "CHROME" | "EDGE";
  device: "DESKTOP" | "MOBILE" | "TABLET";
  headless: boolean;
  maxPages: number;
  maxDepth: number;
  mode: "READ_ONLY" | "MUTATION";
}

/** A manual sign-in a discovery job waits for (AuthInteraction in discovery.schema.json). */
export interface AuthInteraction {
  id: string;
  jobId: string;
  authProfileId: string;
  authProfileName?: string;
  status: "PENDING" | "COMPLETED" | "CANCELLED" | "EXPIRED";
  reason?: string;
  requestedAt: string;
  expiresAt: string;
  completedAt?: string | null;
}
