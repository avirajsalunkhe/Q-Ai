/**
 * Platform session: the access token lives only in memory (never localStorage). The refresh token is an
 * HttpOnly cookie the browser sends to /api/v1/auth only; refresh and logout echo the readable qai_csrf
 * cookie in X-CSRF-Token (double-submit). Concurrent refreshes share one request because each refresh
 * rotates the cookie and a second use of the old one would be treated as token reuse.
 */
import type { AuthToken } from "@/lib/types";

export const CSRF_COOKIE = "qai_csrf";
export const CSRF_HEADER = "X-CSRF-Token";
const TIMEOUT_MS = 15_000;
/** Refresh proactively when the access token expires within this window. */
const EXPIRY_SKEW_MS = 30_000;

export interface FieldError {
  field: string;
  message: string;
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string | undefined,
    message: string,
    readonly fieldErrors: FieldError[] = [],
  ) {
    super(message);
    this.name = "ApiError";
  }
}

export function readCookie(
  cookieHeader: string,
  name: string,
): string | undefined {
  for (const part of cookieHeader.split(";")) {
    const [key, ...rest] = part.trim().split("=");
    if (key === name) return decodeURIComponent(rest.join("="));
  }
  return undefined;
}

/** Builds an ApiError from an RFC 7807 / Q-AI ApiError body (or anything else the server sent). */
export function toApiError(status: number, body: unknown): ApiError {
  if (body && typeof body === "object") {
    const b = body as Record<string, unknown>;
    const fieldErrors = Array.isArray(b.fieldErrors)
      ? (b.fieldErrors as FieldError[])
      : [];
    const message =
      (typeof b.detail === "string" && b.detail) ||
      (typeof b.title === "string" && b.title) ||
      `Request failed with HTTP ${status}`;
    return new ApiError(
      status,
      typeof b.code === "string" ? b.code : undefined,
      message,
      fieldErrors,
    );
  }
  return new ApiError(status, undefined, `Request failed with HTTP ${status}`);
}

type Listener = (token: AuthToken | null) => void;

export class Session {
  private token: AuthToken | null = null;
  private expiresAtMs = 0;
  private refreshing: Promise<AuthToken | null> | null = null;
  private readonly listeners = new Set<Listener>();

  constructor(
    private readonly fetchImpl: typeof fetch = (input, init) =>
      fetch(input, init),
    private readonly cookies: () => string = () => document.cookie,
    private readonly now: () => number = () => Date.now(),
  ) {}

  current(): AuthToken | null {
    return this.token;
  }

  subscribe(listener: Listener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private set(token: AuthToken | null) {
    this.token = token;
    this.expiresAtMs = token ? this.now() + token.expiresIn * 1000 : 0;
    this.listeners.forEach((l) => l(token));
  }

  private async send(
    method: string,
    path: string,
    body?: unknown,
    headers: Record<string, string> = {},
  ) {
    const response = await this.fetchImpl(path, {
      method,
      credentials: "same-origin",
      headers: {
        Accept: "application/json",
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        ...headers,
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    const text = await response.text();
    let json: unknown = null;
    if (text) {
      try {
        json = JSON.parse(text);
      } catch {
        json = text;
      }
    }
    return { status: response.status, json };
  }

  private csrfHeaders(): Record<string, string> {
    const csrf = readCookie(this.cookies(), CSRF_COOKIE);
    return csrf ? { [CSRF_HEADER]: csrf } : {};
  }

  async login(email: string, password: string): Promise<AuthToken> {
    const r = await this.send("POST", "/api/v1/auth/login", {
      email,
      password,
    });
    if (r.status !== 200) throw toApiError(r.status, r.json);
    const token = r.json as AuthToken;
    this.set(token);
    return token;
  }

  /** Silent refresh from the cookie. Resolves null (signed out) when there is no valid session. */
  refresh(): Promise<AuthToken | null> {
    if (!this.refreshing) {
      this.refreshing = (async () => {
        try {
          const r = await this.send(
            "POST",
            "/api/v1/auth/refresh",
            undefined,
            this.csrfHeaders(),
          );
          if (r.status === 200) {
            const token = r.json as AuthToken;
            this.set(token);
            return token;
          }
          if (r.status === 401 || r.status === 403) {
            this.set(null);
            return null;
          }
          throw toApiError(r.status, r.json);
        } finally {
          this.refreshing = null;
        }
      })();
    }
    return this.refreshing;
  }

  /** Revokes the session server-side. Uses the refresh cookie + CSRF header, not the bearer token. */
  async logout(): Promise<void> {
    try {
      const r = await this.send(
        "POST",
        "/api/v1/auth/logout",
        undefined,
        this.csrfHeaders(),
      );
      if (r.status !== 204 && r.status !== 401 && r.status !== 403)
        throw toApiError(r.status, r.json);
    } finally {
      this.set(null);
    }
  }

  /** Authenticated API call: refreshes an expiring token first and retries once after a 401. */
  async request<T>(
    method: string,
    path: string,
    body?: unknown,
    headers: Record<string, string> = {},
  ): Promise<T> {
    if (this.token && this.expiresAtMs - this.now() < EXPIRY_SKEW_MS)
      await this.refresh();
    let r = await this.send(method, path, body, {
      ...headers,
      ...this.bearer(),
    });
    if (r.status === 401 && (await this.refresh())) {
      r = await this.send(method, path, body, { ...headers, ...this.bearer() });
    }
    if (r.status >= 400) throw toApiError(r.status, r.json);
    return r.json as T;
  }

  /**
   * Opens a long-lived streaming response (SSE) with the bearer token; refreshes and retries once after a
   * 401. The caller reads the body and owns cancellation through `signal`. No timeout is applied.
   */
  async stream(
    path: string,
    headers: Record<string, string>,
    signal: AbortSignal,
  ): Promise<Response> {
    if (this.token && this.expiresAtMs - this.now() < EXPIRY_SKEW_MS)
      await this.refresh();
    const open = () =>
      this.fetchImpl(path, {
        method: "GET",
        credentials: "same-origin",
        cache: "no-store",
        headers: { Accept: "text/event-stream", ...headers, ...this.bearer() },
        signal,
      });
    let response = await open();
    if (response.status === 401 && (await this.refresh())) {
      await response.body?.cancel();
      response = await open();
    }
    return response;
  }

  /** Authenticated download (e.g. NDJSON export) as a Blob. */
  async download(path: string): Promise<Blob> {
    if (this.token && this.expiresAtMs - this.now() < EXPIRY_SKEW_MS)
      await this.refresh();
    const get = () =>
      this.fetchImpl(path, {
        credentials: "same-origin",
        headers: this.bearer(),
      });
    let response = await get();
    if (response.status === 401 && (await this.refresh()))
      response = await get();
    if (!response.ok) {
      const text = await response.text();
      let body: unknown = text;
      try {
        body = text ? JSON.parse(text) : null;
      } catch (parseError) {
        body = { detail: text || String(parseError) };
      }
      throw toApiError(response.status, body);
    }
    return response.blob();
  }

  /** Authenticated upload of a file as the raw request body (e.g. a test case import); returns the JSON answer. */
  async upload<T>(path: string, file: Blob): Promise<T> {
    if (this.token && this.expiresAtMs - this.now() < EXPIRY_SKEW_MS)
      await this.refresh();
    const post = () =>
      this.fetchImpl(path, {
        method: "POST",
        credentials: "same-origin",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/octet-stream",
          ...this.bearer(),
        },
        body: file,
        signal: AbortSignal.timeout(60_000),
      });
    let response = await post();
    if (response.status === 401 && (await this.refresh()))
      response = await post();
    const text = await response.text();
    let body: unknown = null;
    if (text) {
      try {
        body = JSON.parse(text);
      } catch (parseError) {
        body = { detail: text || String(parseError) };
      }
    }
    if (!response.ok) throw toApiError(response.status, body);
    return body as T;
  }

  private bearer(): Record<string, string> {
    return this.token
      ? { Authorization: `Bearer ${this.token.accessToken}` }
      : {};
  }
}

export const session = new Session();

export const api = {
  get: <T>(path: string) => session.request<T>("GET", path),
  post: <T>(path: string, body?: unknown, headers?: Record<string, string>) =>
    session.request<T>("POST", path, body, headers),
  put: <T>(path: string, body?: unknown) =>
    session.request<T>("PUT", path, body),
  patch: <T>(path: string, body?: unknown) =>
    session.request<T>("PATCH", path, body),
  del: <T = null>(path: string) => session.request<T>("DELETE", path),
};

/** Unauthenticated JSON POST (activation, password reset). */
export async function publicPost(path: string, body: unknown): Promise<void> {
  const response = await fetch(path, {
    method: "POST",
    headers: { Accept: "application/json", "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  if (response.status >= 400) {
    const text = await response.text();
    let json: unknown = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = text;
    }
    throw toApiError(response.status, json);
  }
}

export function errorMessage(e: unknown): string {
  if (e instanceof ApiError) {
    const fields = e.fieldErrors
      .map((f) => `${f.field}: ${f.message}`)
      .join("; ");
    return fields ? `${e.message} (${fields})` : e.message;
  }
  return e instanceof Error ? e.message : String(e);
}
