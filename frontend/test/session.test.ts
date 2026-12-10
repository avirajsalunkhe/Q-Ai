import { describe, expect, it } from "vitest";
import { ApiError, readCookie, Session, toApiError } from "../src/lib/session";
import type { AuthToken } from "../src/lib/types";

const user = {
  id: "01936b1e-7a3c-7cc2-9b1e-0123456789ab",
  email: "qa@example.com",
  displayName: "QA",
  status: "ACTIVE" as const,
  mfaEnabled: false,
  createdAt: "2026-12-10T10:00:00Z",
  updatedAt: "2026-12-10T10:00:00Z",
};

function token(accessToken: string, expiresIn = 900): AuthToken {
  return {
    accessToken,
    tokenType: "Bearer",
    expiresIn,
    accessTokenExpiresAt: "2026-12-10T10:15:00Z",
    sessionExpiresAt: "2026-12-10T12:00:00Z",
    sessionId: "01936b1e-7a3c-7cc2-9b1e-0123456789ac",
    user,
    globalRoles: [],
  };
}

interface Call {
  method: string;
  path: string;
  headers: Record<string, string>;
}

/** Scripted responses per "METHOD path"; records every call. Deterministic, no network. */
function scripted(
  routes: Record<string, Array<{ status: number; body?: unknown }>>,
) {
  const calls: Call[] = [];
  const impl = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    const path = String(input);
    calls.push({
      method,
      path,
      headers: (init?.headers ?? {}) as Record<string, string>,
    });
    const queue = routes[`${method} ${path}`];
    const next = queue?.shift();
    if (!next) throw new Error(`unexpected call ${method} ${path}`);
    return new Response(
      next.body === undefined ? null : JSON.stringify(next.body),
      { status: next.status },
    );
  }) as typeof fetch;
  return { impl, calls };
}

describe("readCookie", () => {
  it("finds a cookie among others and decodes it", () => {
    expect(readCookie("a=1; qai_csrf=abc%2Ddef; b=2", "qai_csrf")).toBe(
      "abc-def",
    );
    expect(readCookie("qai_csrf_x=1", "qai_csrf")).toBeUndefined();
    expect(readCookie("", "qai_csrf")).toBeUndefined();
  });
});

describe("toApiError", () => {
  it("prefers detail, keeps code and field errors", () => {
    const e = toApiError(400, {
      title: "Bad Request",
      detail: "URL rejected",
      code: "URL_REJECTED",
      fieldErrors: [{ field: "baseUrl", message: "blocked" }],
    });
    expect(e).toBeInstanceOf(ApiError);
    expect(e.message).toBe("URL rejected");
    expect(e.code).toBe("URL_REJECTED");
    expect(e.fieldErrors).toHaveLength(1);
  });

  it("handles bodies that are not ApiErrors", () => {
    expect(toApiError(502, "<html>").message).toBe(
      "Request failed with HTTP 502",
    );
  });
});

describe("Session", () => {
  it("sends the bearer token and keeps it out of logout, which uses the CSRF header", async () => {
    const { impl, calls } = scripted({
      "POST /api/v1/auth/login": [{ status: 200, body: token("access-1") }],
      "GET /api/v1/me": [{ status: 200, body: user }],
      "POST /api/v1/auth/logout": [{ status: 204 }],
    });
    const s = new Session(
      impl,
      () => "qai_csrf=csrf-1",
      () => 0,
    );
    await s.login("qa@example.com", "password-123456");
    await s.request("GET", "/api/v1/me");
    await s.logout();

    expect(calls[1]!.headers.Authorization).toBe("Bearer access-1");
    expect(calls[2]!.headers.Authorization).toBeUndefined();
    expect(calls[2]!.headers["X-CSRF-Token"]).toBe("csrf-1");
    expect(s.current()).toBeNull();
  });

  it("refreshes once after a 401 and retries the request with the new token", async () => {
    const { impl, calls } = scripted({
      "POST /api/v1/auth/login": [{ status: 200, body: token("old") }],
      "GET /api/v1/projects": [
        { status: 401 },
        { status: 200, body: { items: [] } },
      ],
      "POST /api/v1/auth/refresh": [{ status: 200, body: token("new") }],
    });
    const s = new Session(
      impl,
      () => "qai_csrf=c",
      () => 0,
    );
    await s.login("qa@example.com", "password-123456");
    await expect(s.request("GET", "/api/v1/projects")).resolves.toEqual({
      items: [],
    });
    expect(calls.map((c) => c.headers.Authorization).filter(Boolean)).toEqual([
      "Bearer old",
      "Bearer new",
    ]);
    expect(
      calls.find((c) => c.path.endsWith("/refresh"))!.headers["X-CSRF-Token"],
    ).toBe("c");
  });

  it("shares one refresh between concurrent callers (the cookie is single-use)", async () => {
    const { impl, calls } = scripted({
      "POST /api/v1/auth/refresh": [{ status: 200, body: token("t") }],
    });
    const s = new Session(
      impl,
      () => "",
      () => 0,
    );
    const [a, b] = await Promise.all([s.refresh(), s.refresh()]);
    expect(a).toBe(b);
    expect(calls).toHaveLength(1);
  });

  it("refreshes proactively when the access token is about to expire", async () => {
    let now = 0;
    const { impl, calls } = scripted({
      "POST /api/v1/auth/login": [{ status: 200, body: token("short", 60) }],
      "POST /api/v1/auth/refresh": [{ status: 200, body: token("fresh") }],
      "GET /api/v1/me": [{ status: 200, body: user }],
    });
    const s = new Session(
      impl,
      () => "",
      () => now,
    );
    await s.login("qa@example.com", "password-123456");
    now = 45_000; // 15 s left, inside the 30 s skew
    await s.request("GET", "/api/v1/me");
    expect(calls.map((c) => c.path)).toEqual([
      "/api/v1/auth/login",
      "/api/v1/auth/refresh",
      "/api/v1/me",
    ]);
    expect(calls[2]!.headers.Authorization).toBe("Bearer fresh");
  });

  it("signs out when refresh is rejected and surfaces the original 401", async () => {
    const { impl } = scripted({
      "POST /api/v1/auth/login": [{ status: 200, body: token("old") }],
      "GET /api/v1/me": [
        {
          status: 401,
          body: { code: "UNAUTHORIZED", detail: "Session ended" },
        },
      ],
      "POST /api/v1/auth/refresh": [{ status: 401 }],
    });
    const seen: Array<AuthToken | null> = [];
    const s = new Session(
      impl,
      () => "",
      () => 0,
    );
    s.subscribe((t) => seen.push(t));
    await s.login("qa@example.com", "password-123456");
    await expect(s.request("GET", "/api/v1/me")).rejects.toMatchObject({
      status: 401,
    });
    expect(s.current()).toBeNull();
    expect(seen.at(-1)).toBeNull();
  });

  it("propagates login failures as ApiError without storing a token", async () => {
    const { impl } = scripted({
      "POST /api/v1/auth/login": [
        {
          status: 401,
          body: {
            code: "INVALID_CREDENTIALS",
            detail: "Invalid e-mail or password",
          },
        },
      ],
    });
    const s = new Session(
      impl,
      () => "",
      () => 0,
    );
    await expect(
      s.login("qa@example.com", "wrong-password-1"),
    ).rejects.toMatchObject({
      code: "INVALID_CREDENTIALS",
    });
    expect(s.current()).toBeNull();
  });
});
