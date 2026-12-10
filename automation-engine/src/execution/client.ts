import {
  ContractValidator,
  type AuthInteraction,
  type ExecutionArtifactReceipt,
  type ExecutionContext,
  type ExecutionInventoryReport,
  type ExecutionReportContext,
  type ExecutionShardFinish,
  type ExecutionSnapshot,
  type ExecutionTestReport,
} from "@qai/contracts";
import { PermanentJobError, type BackendClient } from "@qai/worker-runtime";
import type { RevealedSecret } from "../discovery/client.js";

const validator = new ContractValidator();
const SCHEMA = "execution.schema.json";
const UPLOAD_TIMEOUT_MS = 300_000;

export interface ArtifactUpload {
  kind: string;
  name: string;
  contentType: string;
  bytes: Uint8Array;
  testKey?: string;
  retry?: number;
}

/** Job-scoped calls to the backend's internal execution endpoints (lease-checked there). */
export class ExecutionClient {
  private readonly base: string;

  constructor(
    private readonly backend: BackendClient,
    private readonly jobId: string,
    private readonly projectId: string,
    private readonly workerId: string,
    private readonly correlationId: string,
  ) {
    this.base = `/internal/v1/executions/jobs/${encodeURIComponent(jobId)}`;
  }

  async context(): Promise<ExecutionContext> {
    return validator.assert<ExecutionContext>(
      SCHEMA,
      await this.call("GET", "/context"),
      "ExecutionContext",
    );
  }

  async snapshot(): Promise<ExecutionSnapshot> {
    return validator.assert<ExecutionSnapshot>(
      SCHEMA,
      await this.call("GET", "/snapshot"),
      "ExecutionSnapshot",
    );
  }

  async heartbeat(): Promise<void> {
    await this.call("POST", "/heartbeat", {});
  }

  async inventory(report: ExecutionInventoryReport): Promise<void> {
    await this.call(
      "POST",
      "/inventory",
      validator.assert<ExecutionInventoryReport>(
        SCHEMA,
        report,
        "InventoryReport",
      ),
    );
  }

  async results(tests: ExecutionTestReport[]): Promise<void> {
    for (let i = 0; i < tests.length; i += 200) {
      const batch = { tests: tests.slice(i, i + 200) };
      await this.call(
        "POST",
        "/results",
        validator.assert(SCHEMA, batch, "ResultBatch"),
      );
    }
  }

  async upload(a: ArtifactUpload): Promise<ExecutionArtifactReceipt> {
    const q = new URLSearchParams({ kind: a.kind, name: a.name });
    if (a.testKey) q.set("testKey", a.testKey);
    if (a.retry !== undefined) q.set("retry", String(a.retry));
    const res = await this.backend.workerRaw(
      "POST",
      `${this.base}/artifacts?${q.toString()}`,
      this.workerId,
      this.correlationId,
      { bytes: a.bytes, contentType: a.contentType },
      UPLOAD_TIMEOUT_MS,
    );
    return validator.assert<ExecutionArtifactReceipt>(
      SCHEMA,
      JSON.parse(res.bytes.toString("utf8")) as unknown,
      "ArtifactReceipt",
    );
  }

  async finish(finish: ExecutionShardFinish): Promise<void> {
    await this.call(
      "POST",
      "/finish",
      validator.assert(SCHEMA, finish, "ShardFinish"),
    );
  }

  async reportContext(): Promise<ExecutionReportContext> {
    return validator.assert<ExecutionReportContext>(
      SCHEMA,
      await this.call("GET", "/report-context"),
      "ReportContext",
    );
  }

  async blob(artifactId: string): Promise<Buffer> {
    const res = await this.backend.workerRaw(
      "GET",
      `${this.base}/blobs/${encodeURIComponent(artifactId)}`,
      this.workerId,
      this.correlationId,
      undefined,
      UPLOAD_TIMEOUT_MS,
    );
    return res.bytes;
  }

  async reportFinished(ok: boolean, error?: string): Promise<void> {
    await this.call("POST", "/report-finish", {
      ok,
      ...(error ? { error: error.slice(0, 1000) } : {}),
    });
  }

  /** Network policy decision for a URL of this project (SSRF guard + allowlist). */
  async allowed(url: string): Promise<{ allowed: boolean; reason?: string }> {
    const r = await this.backend.checkUrl(
      this.projectId,
      url,
      this.correlationId,
    );
    return r.reason
      ? { allowed: r.allowed, reason: r.reason }
      : { allowed: r.allowed };
  }

  /** Decrypts a credential of a role's auth profile (audited by the backend; never logged here). */
  async reveal(credentialId: string): Promise<RevealedSecret> {
    const res = await this.backend.workerRequest(
      "POST",
      `/internal/v1/credentials/${encodeURIComponent(credentialId)}/reveal`,
      this.workerId,
      this.correlationId,
      {
        projectId: this.projectId,
        jobId: this.jobId,
        workerId: this.workerId,
        purpose: "execution-sign-in",
      },
    );
    const body = res.body as Partial<RevealedSecret> | undefined;
    if (
      !body ||
      typeof body.secret !== "string" ||
      typeof body.kind !== "string"
    )
      throw new PermanentJobError(
        "CREDENTIAL_UNREADABLE",
        "The credential could not be read",
      );
    return body.username
      ? { kind: body.kind, username: body.username, secret: body.secret }
      : { kind: body.kind, secret: body.secret };
  }

  /** A person cannot sign in during a test run: manual sign-in profiles need a stored session. */
  requestInteraction(): Promise<AuthInteraction> {
    return Promise.reject(
      new PermanentJobError(
        "AUTH_INTERACTION_UNAVAILABLE",
        "This role needs a person to sign in; capture its session from Discovery first",
      ),
    );
  }

  interaction(): Promise<AuthInteraction> {
    return this.requestInteraction();
  }

  storeSession(): Promise<string> {
    return this.requestInteraction().then(() => "");
  }

  private async call(
    method: "GET" | "POST",
    path: string,
    body?: unknown,
  ): Promise<unknown> {
    const res = await this.backend.workerRequest(
      method,
      this.base + path,
      this.workerId,
      this.correlationId,
      body,
    );
    return res.body;
  }
}
