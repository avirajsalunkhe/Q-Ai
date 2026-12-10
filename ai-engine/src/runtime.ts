import type { BackendClient } from "@qai/worker-runtime";
import { BackendError } from "@qai/worker-runtime";
import { AiError } from "./gateway/errors.js";
import type { GatewayPort } from "./gateway/gateway.js";
import type { ProviderConfig, Usage } from "./gateway/types.js";

export interface EngineConfig {
  projectId: string;
  jobId: string;
  providers: ProviderConfig[];
  fallbackEnabled: boolean;
  jobTokenBudget?: number | null;
  jobCostBudgetMicros?: number | null;
  maxParallelAgents: number;
  agentOverrides: Record<
    string,
    {
      enabled?: boolean | null;
      tier?: string | null;
      maxOutputTokens?: number | null;
    }
  >;
}

export interface PersistedTask {
  taskKey: string;
  agentType: string;
  kind: string;
  state: string;
  dependsOn: string[];
  inputHash?: string | null;
  output?: Record<string, unknown> | null;
  attempt: number;
  maxAttempts: number;
}

export interface TaskUpdate {
  agentType: string;
  kind: string;
  state:
    | "QUEUED"
    | "RUNNING"
    | "SUCCEEDED"
    | "PARTIALLY_SUCCEEDED"
    | "FAILED"
    | "CANCELLED";
  dependsOn: string[];
  inputHash?: string;
  input?: Record<string, unknown>;
  output?: Record<string, unknown>;
  error?: Record<string, unknown>;
  attempt: number;
  maxAttempts: number;
  provider?: string;
  model?: string;
  inputTokens: number;
  outputTokens: number;
  costMicros: number;
  startedAt?: string;
  finishedAt?: string;
}

/**
 * Lease-bound access to the backend for one job: every call carries this worker's id and is rejected by the
 * backend unless this worker holds the job's lease. Responses are shape-checked before use.
 */
export class JobRuntime implements GatewayPort {
  private readonly base: string;

  constructor(
    private readonly backend: BackendClient,
    readonly jobId: string,
    readonly projectId: string,
    private readonly workerId: string,
    private readonly correlationId: string,
  ) {
    this.base = `/internal/v1/ai/jobs/${encodeURIComponent(jobId)}`;
  }

  private call(
    method: "GET" | "POST" | "PUT",
    path: string,
    body?: unknown,
    accept: number[] = [],
  ): Promise<{ status: number; body: unknown }> {
    return this.backend.workerRequest(
      method,
      path,
      this.workerId,
      this.correlationId,
      body,
      accept,
    );
  }

  async config(): Promise<EngineConfig> {
    const res = await this.call("GET", `${this.base}/config`);
    const body = res.body as EngineConfig;
    if (!body || !Array.isArray(body.providers))
      throw new Error("invalid engine config");
    return body;
  }

  async tasks(): Promise<PersistedTask[]> {
    const res = await this.call("GET", `${this.base}/tasks`);
    return Array.isArray(res.body) ? (res.body as PersistedTask[]) : [];
  }

  async saveTask(taskKey: string, update: TaskUpdate): Promise<void> {
    await this.call(
      "PUT",
      `${this.base}/tasks/${encodeURIComponent(taskKey)}`,
      update,
    );
  }

  async startAttempt(
    taskKey: string,
    attemptNumber: number,
    provider?: string,
    model?: string,
  ): Promise<string> {
    const res = await this.call(
      "POST",
      `${this.base}/tasks/${encodeURIComponent(taskKey)}/attempts`,
      {
        attemptNumber,
        ...(provider ? { provider } : {}),
        ...(model ? { model } : {}),
      },
    );
    const id = (res.body as { attemptId?: unknown } | undefined)?.attemptId;
    if (typeof id !== "string") throw new Error("invalid attempt response");
    return id;
  }

  async finishAttempt(
    attemptId: string,
    outcome: string,
    error?: Record<string, unknown>,
  ): Promise<void> {
    await this.call(
      "POST",
      `${this.base}/attempts/${encodeURIComponent(attemptId)}/finish`,
      {
        outcome,
        ...(error ? { error } : {}),
      },
    );
  }

  async reusable(
    agentType: string,
    inputHash: string,
  ): Promise<Record<string, unknown> | null> {
    const q = `agentType=${encodeURIComponent(agentType)}&inputHash=${encodeURIComponent(inputHash)}`;
    const res = await this.call(
      "GET",
      `${this.base}/reuse?${q}`,
      undefined,
      [404],
    );
    return res.status === 404 ? null : (res.body as Record<string, unknown>);
  }

  async context(): Promise<Record<string, unknown>> {
    const res = await this.call("GET", `${this.base}/context`);
    return (res.body as Record<string, unknown>) ?? {};
  }

  async recordEvidence(
    pages: Array<{ url: string; title: string }>,
    notes: Array<{ kind: string; summary: string }>,
  ): Promise<void> {
    await this.call(
      "POST",
      `${this.base}/evidence`,
      { pages: pages.slice(0, 100), notes: notes.slice(0, 200) },
      [409],
    );
  }

  // --- GatewayPort ----------------------------------------------------------------------------------------

  async revealKey(credentialId: string): Promise<string> {
    const res = await this.call(
      "POST",
      `/internal/v1/credentials/${encodeURIComponent(credentialId)}/reveal`,
      {
        projectId: this.projectId,
        jobId: this.jobId,
        workerId: this.workerId,
        purpose: "ai-provider",
      },
    );
    const secret = (res.body as { secret?: unknown } | undefined)?.secret;
    if (typeof secret !== "string" || !secret)
      throw new AiError("AUTHENTICATION", "API key unavailable");
    return secret;
  }

  async reserve(
    provider: string,
    model: string,
    promptTokens: number,
    maxOutputTokens: number,
  ): Promise<{ id: string }> {
    try {
      const res = await this.call("POST", `${this.base}/budget/reserve`, {
        provider,
        model,
        promptTokens,
        maxOutputTokens,
      });
      const id = (res.body as { id?: unknown } | undefined)?.id;
      if (typeof id !== "string") throw new Error("invalid reservation");
      return { id };
    } catch (err) {
      if (err instanceof BackendError && err.code === "AI_BUDGET_EXHAUSTED")
        throw new AiError("BUDGET_EXHAUSTED", "AI budget exhausted");
      throw new AiError("BACKEND_ERROR", "budget reservation failed");
    }
  }

  async settle(
    reservationId: string,
    provider: string,
    model: string,
    usage: Usage,
    latencyMs: number,
    attemptId?: string,
  ): Promise<{ costMicros: number }> {
    const res = await this.call(
      "POST",
      `${this.base}/budget/${encodeURIComponent(reservationId)}/settle`,
      {
        provider,
        model,
        inputTokens: usage.inputTokens,
        outputTokens: usage.outputTokens,
        cacheReadTokens: usage.cacheReadTokens,
        cacheWriteTokens: usage.cacheWriteTokens,
        latencyMs: Math.max(0, Math.round(latencyMs)),
        ...(attemptId ? { agentAttemptId: attemptId } : {}),
      },
    );
    const cost = (res.body as { costMicros?: unknown } | undefined)?.costMicros;
    return { costMicros: typeof cost === "number" ? cost : 0 };
  }

  async release(reservationId: string): Promise<void> {
    await this.call(
      "POST",
      `${this.base}/budget/${encodeURIComponent(reservationId)}/release`,
      {},
    );
  }

  async cacheGet(
    key: string,
  ): Promise<{ provider: string; model: string; value: unknown } | null> {
    const res = await this.call(
      "GET",
      `${this.base}/cache/${key}`,
      undefined,
      [404],
    );
    if (res.status === 404) return null;
    const body = res.body as
      { provider?: string; model?: string; response?: string } | undefined;
    if (!body?.provider || !body.model || typeof body.response !== "string")
      return null;
    try {
      return {
        provider: body.provider,
        model: body.model,
        value: JSON.parse(body.response) as unknown,
      };
    } catch {
      return null;
    }
  }

  async cachePut(
    key: string,
    provider: string,
    model: string,
    value: unknown,
    usage: Usage,
  ): Promise<void> {
    await this.call("PUT", `${this.base}/cache/${key}`, {
      provider,
      model,
      response: value,
      inputTokens: usage.inputTokens + usage.cacheReadTokens,
      outputTokens: usage.outputTokens,
      ttlSeconds: 86_400,
    });
  }
}
