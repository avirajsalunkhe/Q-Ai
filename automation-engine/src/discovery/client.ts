import {
  ContractValidator,
  type AuthInteraction,
  type DiscoveryContext,
  type EvidenceReceipt,
  type PageObservation,
  type ResolvedPage,
} from "@qai/contracts";
import {
  BackendError,
  PermanentJobError,
  type BackendClient,
} from "@qai/worker-runtime";

const validator = new ContractValidator();
const SCHEMA = "discovery.schema.json";

export interface RevealedSecret {
  kind: string;
  username?: string;
  secret: string;
}

/** Job-scoped calls to the backend's internal discovery endpoints (lease-checked there). */
export class DiscoveryClient {
  private readonly base: string;

  constructor(
    private readonly backend: BackendClient,
    private readonly jobId: string,
    private readonly projectId: string,
    private readonly workerId: string,
    private readonly correlationId: string,
  ) {
    this.base = `/internal/v1/discovery/jobs/${encodeURIComponent(jobId)}`;
  }

  async context(): Promise<DiscoveryContext> {
    const res = await this.call("GET", "/context");
    return validator.assert<DiscoveryContext>(SCHEMA, res, "DiscoveryContext");
  }

  async uploadEvidence(upload: {
    kind: string;
    contentType: string;
    content: Buffer;
    sha256: string;
    pageUrl?: string;
    summary: string;
  }): Promise<EvidenceReceipt> {
    const body: Record<string, unknown> = {
      kind: upload.kind,
      contentType: upload.contentType,
      contentBase64: upload.content.toString("base64"),
      sha256: upload.sha256,
      summary: upload.summary.slice(0, 2000),
    };
    if (upload.pageUrl) body["pageUrl"] = upload.pageUrl.slice(0, 2048);
    const res = await this.call("POST", "/evidence", body);
    return validator.assert<EvidenceReceipt>(SCHEMA, res, "EvidenceReceipt");
  }

  async recordPages(pages: PageObservation[]): Promise<ResolvedPage[]> {
    const batch = validator.assert<{ pages: PageObservation[] }>(
      SCHEMA,
      { pages },
      "PageBatch",
    );
    const res = await this.call("POST", "/pages", batch);
    return validator.assert<{ pages: ResolvedPage[] }>(
      SCHEMA,
      res,
      "ResolvedPages",
    ).pages;
  }

  async requestInteraction(reason: string): Promise<AuthInteraction> {
    const res = await this.call("POST", "/auth/interaction", {
      reason: reason.slice(0, 500),
    });
    return validator.assert<AuthInteraction>(SCHEMA, res, "AuthInteraction");
  }

  async interaction(id: string): Promise<AuthInteraction> {
    const res = await this.call(
      "GET",
      `/auth/interaction/${encodeURIComponent(id)}`,
    );
    return validator.assert<AuthInteraction>(SCHEMA, res, "AuthInteraction");
  }

  /** Stores a captured Playwright storage state in the credential vault (encrypted); returns the credential id. */
  async storeSession(storageState: string): Promise<string> {
    const res = await this.call("POST", "/auth/session", { storageState });
    const id = (res as { credentialId?: unknown } | undefined)?.credentialId;
    if (typeof id !== "string")
      throw new PermanentJobError(
        "SESSION_NOT_STORED",
        "The session could not be stored",
      );
    return id;
  }

  async complete(stats: Record<string, unknown>): Promise<void> {
    await this.call("POST", "/complete", { stats });
  }

  /** Decrypts a credential of the job's auth profile (audited by the backend; never logged here). */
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
        purpose: "discovery-sign-in",
      },
    );
    const body = res.body as Partial<RevealedSecret> | undefined;
    if (
      !body ||
      typeof body.secret !== "string" ||
      typeof body.kind !== "string"
    ) {
      throw new PermanentJobError(
        "CREDENTIAL_UNAVAILABLE",
        "The auth profile's credential could not be read",
      );
    }
    return {
      kind: body.kind,
      secret: body.secret,
      ...(typeof body.username === "string" ? { username: body.username } : {}),
    };
  }

  private async call(
    method: "GET" | "POST",
    path: string,
    body?: unknown,
  ): Promise<unknown> {
    try {
      const res = await this.backend.workerRequest(
        method,
        `${this.base}${path}`,
        this.workerId,
        this.correlationId,
        body,
      );
      return res.body;
    } catch (err) {
      if (
        err instanceof BackendError &&
        err.status >= 400 &&
        err.status < 500 &&
        err.status !== 429
      ) {
        throw new PermanentJobError(
          `DISCOVERY_${err.status}`,
          `Backend rejected ${method} ${path}: ${err.message}`.slice(0, 500),
        );
      }
      throw err;
    }
  }
}
