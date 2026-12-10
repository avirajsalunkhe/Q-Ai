/**
 * API shapes used by the UI. They mirror packages/contracts/schemas/v1 (the source of truth; the backend
 * is checked against those schemas by SecurityContractConformanceTest).
 */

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
