import type { AuthProfileContext } from "@qai/contracts";
import { PermanentJobError } from "@qai/worker-runtime";
import type { BrowserContext, Page } from "playwright";
import type { BrowserPool, DeviceName, EngineName } from "../browser/pool.js";
import type { DiscoveryClient } from "./client.js";
import { installGuard, type GuardOptions } from "./guard.js";

export type StorageState = {
  cookies: Array<{
    name: string;
    value: string;
    domain: string;
    path: string;
    expires: number;
    httpOnly: boolean;
    secure: boolean;
    sameSite: "Strict" | "Lax" | "None";
  }>;
  origins: Array<{
    origin: string;
    localStorage: Array<{ name: string; value: string }>;
  }>;
};

export type AuthStatus =
  "ANONYMOUS" | "SESSION_VALID" | "SIGNED_IN" | "MANUAL_SIGN_IN" | "FAILED";

export interface AuthOutcome {
  status: AuthStatus;
  storageState?: StorageState;
  header?: { name: string; value: string };
}

/** What signing in needs from the backend (discovery and execution clients both provide it). */
export type AuthClient = Pick<
  DiscoveryClient,
  "reveal" | "requestInteraction" | "interaction" | "storeSession"
>;

export interface AuthDeps {
  pool: BrowserPool;
  client: AuthClient;
  engine: EngineName;
  device: DeviceName;
  startUrl: string;
  guard: Omit<GuardOptions, "allowMutations" | "header" | "mutationException">;
  signal: AbortSignal;
  emit(
    eventType: string,
    severity: "INFO" | "WARN" | "ERROR",
    message: string,
    metadata?: Record<string, unknown>,
  ): Promise<void>;
  /** Poll interval while a person signs in (tests shorten it). */
  pollMs?: number;
}

/** A sign-in page, MFA step or CAPTCHA is on screen. */
export async function authWall(
  page: Page,
): Promise<{ login: boolean; otp: boolean; captcha: boolean }> {
  return page
    .evaluate(() => {
      const visible = (el: Element): boolean => {
        const r = (el as HTMLElement).getBoundingClientRect();
        return r.width > 0 && r.height > 0;
      };
      return {
        login: Array.from(
          document.querySelectorAll("input[type=password]"),
        ).some(visible),
        otp: Array.from(
          document.querySelectorAll(
            'input[autocomplete="one-time-code"], input[name*="otp" i], input[name*="totp" i], input[name="code"][inputmode="numeric"]',
          ),
        ).some(visible),
        captcha: !!document.querySelector(
          'iframe[src*="recaptcha"], iframe[src*="hcaptcha"], iframe[src*="turnstile"], .g-recaptcha, .h-captcha, .cf-turnstile, [data-sitekey]',
        ),
      };
    })
    .catch(() => ({ login: false, otp: false, captcha: false }));
}

/**
 * Establishes the auth profile's session. Secrets are revealed only to this worker (audited by the backend), held in
 * memory and never logged. MFA and CAPTCHA are never bypassed: an automated sign-in that meets one stops, and a
 * MANUAL_BROWSER profile asks an authorized person to sign in in a visible browser.
 */
export async function establishSession(
  profile: AuthProfileContext | undefined,
  deps: AuthDeps,
): Promise<AuthOutcome> {
  if (!profile) return { status: "ANONYMOUS" };
  const secret = profile.credentialId
    ? await deps.client.reveal(profile.credentialId)
    : undefined;
  const origin = new URL(deps.startUrl).origin;

  switch (profile.kind) {
    case "STORAGE_STATE":
    case "MANUAL_BROWSER": {
      if (secret) {
        const state = parseStorageState(secret.secret);
        if (
          state &&
          !allCookiesExpired(state) &&
          (await validate(deps, { storageState: state }))
        ) {
          await deps.emit(
            "auth.session_valid",
            "INFO",
            `Stored session of "${profile.name}" is valid`,
          );
          return { status: "SESSION_VALID", storageState: state };
        }
        await deps.emit(
          "auth.session_expired",
          "WARN",
          `Stored session of "${profile.name}" has expired or is invalid`,
        );
      }
      if (profile.kind === "STORAGE_STATE") {
        throw new PermanentJobError(
          "AUTH_SESSION_EXPIRED",
          "The stored session is missing or expired; capture a new one (manual sign-in profile) and retry",
        );
      }
      return manualSignIn(profile, deps);
    }
    case "COOKIE_SESSION": {
      if (!secret)
        throw new PermanentJobError(
          "CREDENTIAL_MISSING",
          "The cookie profile has no credential",
        );
      const state = cookieState(secret.secret, origin);
      if (!(await validate(deps, { storageState: state }))) {
        await deps.emit(
          "auth.session_expired",
          "WARN",
          `Session cookies of "${profile.name}" are not accepted`,
        );
        throw new PermanentJobError(
          "AUTH_SESSION_EXPIRED",
          "The session cookies are expired or invalid",
        );
      }
      await deps.emit(
        "auth.session_valid",
        "INFO",
        `Session cookies of "${profile.name}" are valid`,
      );
      return { status: "SESSION_VALID", storageState: state };
    }
    case "TOKEN": {
      if (!secret)
        throw new PermanentJobError(
          "CREDENTIAL_MISSING",
          "The token profile has no credential",
        );
      const name = stringSetting(profile, "headerName") ?? "Authorization";
      if (!/^[A-Za-z0-9-]{1,64}$/.test(name))
        throw new PermanentJobError(
          "INVALID_AUTH_PROFILE",
          "Invalid token header name",
        );
      const scheme =
        stringSetting(profile, "scheme") ??
        (name.toLowerCase() === "authorization" ? "Bearer" : "");
      const header = {
        name,
        value: scheme ? `${scheme} ${secret.secret}` : secret.secret,
      };
      if (!(await validate(deps, { header }))) {
        await deps.emit(
          "auth.session_expired",
          "WARN",
          `Token of "${profile.name}" is not accepted`,
        );
        throw new PermanentJobError(
          "AUTH_SESSION_EXPIRED",
          "The token is expired or invalid",
        );
      }
      await deps.emit(
        "auth.session_valid",
        "INFO",
        `Token of "${profile.name}" is accepted`,
      );
      return { status: "SESSION_VALID", header };
    }
    case "USERNAME_PASSWORD": {
      if (!secret || !secret.username) {
        throw new PermanentJobError(
          "CREDENTIAL_MISSING",
          "The sign-in profile needs a username/password credential",
        );
      }
      return formSignIn(
        profile,
        { username: secret.username, password: secret.secret },
        deps,
      );
    }
    default:
      throw new PermanentJobError(
        "INVALID_AUTH_PROFILE",
        "Unsupported auth profile kind",
      );
  }
}

async function formSignIn(
  profile: AuthProfileContext,
  account: { username: string; password: string },
  deps: AuthDeps,
): Promise<AuthOutcome> {
  const lease = await deps.pool.open({
    engine: deps.engine,
    device: deps.device,
    headless: true,
    signal: deps.signal,
  });
  try {
    // Sign-in may POST, but only to sign-in endpoints: background writes of the landing page stay blocked.
    await installGuard(lease.context, {
      ...deps.guard,
      allowMutations: false,
      mutationException: signInRequest(profile),
    });
    const page = await lease.context.newPage();
    await page.goto(profile.loginUrl ?? deps.startUrl, {
      waitUntil: "domcontentloaded",
    });
    const user = page.locator(
      stringSetting(profile, "usernameSelector") ??
        'input[autocomplete="username"], input[name="username"], input[name="email"], input[type="email"], input[name="login"]',
    );
    const pass = page.locator(
      stringSetting(profile, "passwordSelector") ?? 'input[type="password"]',
    );
    const wall = await authWall(page);
    if (wall.captcha) return await challenge(profile, deps, "CAPTCHA");
    await user.first().fill(account.username);
    await pass.first().fill(account.password);
    const submit = stringSetting(profile, "submitSelector");
    await Promise.all([
      page.waitForLoadState("domcontentloaded"),
      submit
        ? page.locator(submit).first().click()
        : pass.first().press("Enter"),
    ]);
    await page
      .waitForLoadState("networkidle", { timeout: 5_000 })
      .catch(() => undefined); // busy apps still proceed
    const after = await authWall(page);
    if (after.captcha) return await challenge(profile, deps, "CAPTCHA");
    if (after.otp) return await challenge(profile, deps, "MFA");
    if (after.login) {
      await deps.emit(
        "auth.sign_in_failed",
        "ERROR",
        `Sign-in with "${profile.name}" was rejected`,
      );
      throw new PermanentJobError(
        "AUTH_FAILED",
        "The application rejected the sign-in",
      );
    }
    const state = (await lease.context.storageState()) as StorageState;
    await deps.emit(
      "auth.signed_in",
      "INFO",
      `Signed in with "${profile.name}"`,
    );
    return { status: "SIGNED_IN", storageState: state };
  } finally {
    await lease.close();
  }
}

async function challenge(
  profile: AuthProfileContext,
  deps: AuthDeps,
  kind: "MFA" | "CAPTCHA",
): Promise<never> {
  await deps.emit(
    "auth.challenge_detected",
    "WARN",
    `${kind} required by the application; Q-AI never bypasses it. Use a manual sign-in profile so an authorized person signs in.`,
    { challenge: kind, profile: profile.name },
  );
  throw new PermanentJobError(
    kind === "MFA" ? "AUTH_MFA_REQUIRED" : "AUTH_CAPTCHA_REQUIRED",
    `${kind} is required; an authorized person must sign in (manual sign-in profile)`,
  );
}

/**
 * Manual sign-in: the job asks for an authorized person, opens a visible browser on this worker at the sign-in page
 * and waits. When the person confirms in Q-AI that they are done, the session is captured, encrypted into the vault
 * and the visible browser closes; exploration continues headless with that session.
 */
async function manualSignIn(
  profile: AuthProfileContext,
  deps: AuthDeps,
): Promise<AuthOutcome> {
  if (!deps.pool.options.allowHeaded) {
    throw new PermanentJobError(
      "MANUAL_SIGN_IN_UNAVAILABLE",
      "Manual sign-in needs a worker with a visible browser (QAI_BROWSER_ALLOW_HEADED=true)",
    );
  }
  const lease = await deps.pool.open({
    engine: deps.engine,
    device: deps.device,
    headless: false,
    signal: deps.signal,
  });
  try {
    await installGuard(lease.context, { ...deps.guard, allowMutations: true });
    const page = await lease.context.newPage();
    await page.goto(profile.loginUrl ?? deps.startUrl, {
      waitUntil: "domcontentloaded",
    });
    let interaction = await deps.client.requestInteraction(
      `Sign in as "${profile.name}" in the browser window opened by the worker, then select Done`,
    );
    await deps.emit(
      "auth.waiting_for_user",
      "INFO",
      `Waiting for an authorized person to sign in as "${profile.name}"`,
      {
        interactionId: interaction.id,
        expiresAt: interaction.expiresAt,
      },
    );
    const pollMs = deps.pollMs ?? 2_000;
    while (interaction.status === "PENDING") {
      if (deps.signal.aborted)
        throw new PermanentJobError(
          "CANCELLED",
          "Discovery stopped while waiting for sign-in",
        );
      await sleep(pollMs, deps.signal);
      interaction = await deps.client.interaction(interaction.id);
    }
    if (interaction.status !== "COMPLETED") {
      throw new PermanentJobError(
        interaction.status === "EXPIRED"
          ? "MANUAL_SIGN_IN_EXPIRED"
          : "MANUAL_SIGN_IN_CANCELLED",
        `Manual sign-in was ${interaction.status.toLowerCase()}`,
      );
    }
    const wall = await authWall(page);
    if (wall.login || wall.otp || wall.captcha) {
      await deps.emit(
        "auth.sign_in_failed",
        "ERROR",
        "The browser still shows a sign-in step; no session was captured",
      );
      throw new PermanentJobError(
        "AUTH_FAILED",
        "Sign-in was not finished in the browser",
      );
    }
    const state = (await lease.context.storageState()) as StorageState;
    await deps.client.storeSession(JSON.stringify(state));
    await deps.emit(
      "auth.signed_in",
      "INFO",
      `Signed in manually as "${profile.name}"; session stored encrypted`,
    );
    return { status: "MANUAL_SIGN_IN", storageState: state };
  } finally {
    await lease.close();
  }
}

/** Opens the start page with the session (read-only guard) and checks that no sign-in step is shown. */
async function validate(
  deps: AuthDeps,
  session: {
    storageState?: StorageState;
    header?: { name: string; value: string };
  },
): Promise<boolean> {
  const lease = await deps.pool.open({
    engine: deps.engine,
    device: deps.device,
    headless: true,
    signal: deps.signal,
    ...(session.storageState ? { storageState: session.storageState } : {}),
  });
  try {
    await installGuard(lease.context, {
      ...deps.guard,
      allowMutations: false,
      header: session.header,
    });
    return await signedIn(lease.context, deps.startUrl);
  } finally {
    await lease.close();
  }
}

async function signedIn(
  context: BrowserContext,
  url: string,
): Promise<boolean> {
  const page = await context.newPage();
  const res = await page
    .goto(url, { waitUntil: "domcontentloaded" })
    .catch(() => null);
  if (!res || res.status() === 401) return false;
  await page
    .waitForLoadState("networkidle", { timeout: 3_000 })
    .catch(() => undefined);
  const wall = await authWall(page);
  return !wall.login && !wall.otp && !wall.captcha;
}

export function parseStorageState(raw: string): StorageState | undefined {
  try {
    const parsed = JSON.parse(raw) as Partial<StorageState>;
    if (!Array.isArray(parsed.cookies)) return undefined;
    return {
      cookies: parsed.cookies,
      origins: Array.isArray(parsed.origins) ? parsed.origins : [],
    };
  } catch {
    return undefined;
  }
}

/** True when the state has cookies and every persistent one is past its expiry (session cookies count as live). */
export function allCookiesExpired(
  state: StorageState,
  now = Date.now(),
): boolean {
  if (!state.cookies.length) return false;
  return state.cookies.every((c) => c.expires > 0 && c.expires * 1000 < now);
}

/** "a=1; b=2" (a Cookie header) as a storage state bound to the start origin's host. */
export function cookieState(header: string, origin: string): StorageState {
  const u = new URL(origin);
  const cookies = header
    .split(";")
    .map((p) => p.trim())
    .filter((p) => p.includes("="))
    .slice(0, 50)
    .map((p) => {
      const i = p.indexOf("=");
      return {
        name: p.slice(0, i).trim(),
        value: p.slice(i + 1).trim(),
        domain: u.hostname,
        path: "/",
        expires: -1,
        httpOnly: true,
        secure: u.protocol === "https:",
        sameSite: "Lax" as const,
      };
    });
  return { cookies, origins: [] };
}

const SIGN_IN_PATH = /(^|[/_.-])(log-?in|sign-?in|auth\w*|session|sessions|token|verify|mfa|otp|sso|oauth2?|saml|openid|connect)([/_.?-]|$)/i;

/**
 * Requests that may write during an automated sign-in: same-origin or allowlisted URLs whose path names a sign-in step,
 * or the profile's own pattern (settings.signInRequestPattern, a regular expression on the path).
 */
export function signInRequest(profile: AuthProfileContext): (url: string) => boolean {
  const custom = stringSetting(profile, "signInRequestPattern");
  let pattern: RegExp = SIGN_IN_PATH;
  if (custom) {
    try {
      pattern = new RegExp(custom, "i");
    } catch {
      throw new PermanentJobError("INVALID_AUTH_PROFILE", "signInRequestPattern is not a valid regular expression");
    }
  }
  return (url: string) => {
    try {
      return pattern.test(new URL(url).pathname);
    } catch {
      return false;
    }
  };
}

function stringSetting(
  profile: AuthProfileContext,
  key: string,
): string | undefined {
  const v = (profile.settings as Record<string, unknown> | undefined)?.[key];
  return typeof v === "string" && v.trim() ? v.trim().slice(0, 500) : undefined;
}

function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const t = setTimeout(done, ms);
    function done(): void {
      clearTimeout(t);
      signal.removeEventListener("abort", done);
      resolve();
    }
    signal.addEventListener("abort", done, { once: true });
  });
}
