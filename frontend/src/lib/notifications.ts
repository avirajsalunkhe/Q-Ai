/**
 * Notifications and insights (Phase 10): views of the backend's notification and analytics APIs
 * (packages/contracts/schemas/v1/notification.schema.json, analytics.schema.json), plus pure UI helpers.
 */

export type NotificationTopic =
  | "GENERATION_COMPLETED"
  | "EXECUTION_COMPLETED"
  | "TESTS_FAILED"
  | "JOB_FAILED"
  | "BUDGET_EXHAUSTED"
  | "APP_CHANGED"
  | "REPOSITORY_INCONSISTENT"
  | "SCHEDULED_RESULT";

export const TOPICS: NotificationTopic[] = [
  "EXECUTION_COMPLETED",
  "TESTS_FAILED",
  "SCHEDULED_RESULT",
  "GENERATION_COMPLETED",
  "JOB_FAILED",
  "BUDGET_EXHAUSTED",
  "APP_CHANGED",
  "REPOSITORY_INCONSISTENT",
];

export const TOPIC_LABEL: Record<NotificationTopic, string> = {
  GENERATION_COMPLETED: "Generation completed",
  EXECUTION_COMPLETED: "Test run completed",
  TESTS_FAILED: "Tests failed",
  JOB_FAILED: "Job failed",
  BUDGET_EXHAUSTED: "AI budget exhausted",
  APP_CHANGED: "Application changed",
  REPOSITORY_INCONSISTENT: "Repository inconsistent",
  SCHEDULED_RESULT: "Scheduled run result",
};

export type DeliveryState = "PENDING" | "RETRYING" | "DELIVERED" | "DEAD";

export type NotificationChannelKind = "WEBHOOK" | "EMAIL";

export interface NotificationChannel {
  id: string;
  name: string;
  kind: NotificationChannelKind;
  url: string;
  recipients?: string[];
  topics: NotificationTopic[];
  enabled: boolean;
  lastDeliveryAt?: string;
  lastError?: string;
  createdBy?: string;
  createdAt: string;
}

export interface NotificationChannelInput {
  name?: string;
  kind?: NotificationChannelKind;
  url?: string;
  recipients?: string[];
  topics?: NotificationTopic[];
  enabled?: boolean;
}

export interface NotificationChannelCreated {
  channel: NotificationChannel;
  /** Webhooks only: shown once. */
  signingSecret?: string;
}

/** Splits a recipients field (commas, semicolons, spaces or new lines) into distinct trimmed addresses. */
export function parseRecipients(text: string): string[] {
  return [
    ...new Set(
      text
        .split(/[\s,;]+/)
        .map((r) => r.trim())
        .filter((r) => r.length > 0),
    ),
  ];
}

/** What a channel delivers to: the webhook URL or the e-mail recipients. */
export function channelTarget(c: NotificationChannel): string {
  return c.kind === "EMAIL" ? (c.recipients ?? []).join(", ") : c.url;
}

export interface NotificationDelivery {
  id: string;
  channelId?: string;
  callbackRunId?: string;
  eventId: string;
  topic: string;
  state: DeliveryState;
  attempts: number;
  maxAttempts: number;
  nextAttemptAt?: string;
  lastStatus?: number;
  lastError?: string;
  createdAt: string;
  deliveredAt?: string;
}

export interface InAppNotification {
  id: string;
  eventId: string;
  sequenceNumber: number;
  topic: NotificationTopic;
  severity: string;
  title: string;
  body: string;
  link?: string;
  read: boolean;
  createdAt: string;
}

export interface NotificationInbox {
  items: InAppNotification[];
  unread: number;
}

export function topicLabel(topic: string): string {
  return TOPIC_LABEL[topic as NotificationTopic] ?? topic;
}

export function deliveryTone(
  state: DeliveryState,
): "success" | "warning" | "danger" | "neutral" {
  switch (state) {
    case "DELIVERED":
      return "success";
    case "RETRYING":
      return "warning";
    case "DEAD":
      return "danger";
    default:
      return "neutral";
  }
}

/** Highest sequence number in the inbox (what "mark all read" sends), or null when empty. */
export function newestSequence(inbox: NotificationInbox): number | null {
  return inbox.items.reduce<number | null>(
    (max, n) =>
      max === null || n.sequenceNumber > max ? n.sequenceNumber : max,
    null,
  );
}

// --- insights (analytics.schema.json#/$defs/Insights) -------------------------------------------------------------

export type Basis = "MEASURED" | "ESTIMATED";

export interface Percentiles {
  p50?: number;
  p95?: number;
  max?: number;
  samples: number;
  sampled: boolean;
}

export interface Insights {
  generatedAt: string;
  windowDays: number;
  runs: {
    basis: Basis;
    days: {
      day: string;
      runs: number;
      executed: number;
      passed: number;
      failed: number;
      flaky: number;
      passRate?: number;
    }[];
    runDurationMs: Percentiles;
    testDurationMs: Percentiles;
  };
  flaky: {
    basis: Basis;
    days: { day: string; flakyResults: number; executedResults: number }[];
    currentStates: Record<string, number>;
  };
  browsers: {
    basis: Basis;
    engines: {
      engine: string;
      executed: number;
      passed: number;
      failed: number;
      flaky: number;
      passRate?: number;
    }[];
  };
  slowest: {
    basis: Basis;
    tests: {
      path: string;
      title: string;
      engine: string;
      results: number;
      avgMs: number;
      maxMs: number;
    }[];
  };
  agents: {
    basis: Basis;
    agents: {
      agentType: string;
      attempts: number;
      failed: number;
      durationMs: Percentiles;
      inputTokens: number;
      outputTokens: number;
    }[];
  };
  ai?: {
    basis: Basis;
    costBasis: Basis;
    days: {
      day: string;
      inputTokens: number;
      outputTokens: number;
      calls: number;
      estimatedCostUsd?: number;
    }[];
    inputTokens: number;
    outputTokens: number;
    estimatedCostUsd?: number;
  };
  queues: {
    basis: Basis;
    queues: {
      queue: string;
      jobs: number;
      succeeded: number;
      failed: number;
      deadLettered: number;
      waitMs: Percentiles;
      runMs: Percentiles;
    }[];
  };
  workers: {
    basis: Basis;
    observedAt: string;
    services: {
      service: string;
      active: number;
      stale: number;
      concurrency: number;
      activeJobs: number;
      utilization?: number;
    }[];
  };
  restricted: string[];
}

/** "p50 1.2s · p95 4s" or "no data"; a sampled series says so. */
export function percentileText(
  p: Percentiles,
  format: (ms: number) => string,
): string {
  if (p.samples === 0 || p.p50 === undefined || p.p95 === undefined)
    return "no data";
  const text = `p50 ${format(p.p50)} · p95 ${format(p.p95)}`;
  return p.sampled ? `${text} (newest ${p.samples})` : text;
}
