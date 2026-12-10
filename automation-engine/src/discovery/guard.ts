import type { BrowserContext, Route } from "playwright";
import { classifyLink, isSafeMethod } from "./safety.js";
import { withoutQuery } from "./routes.js";

export type BlockKind =
  "CLICK" | "NAVIGATION" | "REQUEST" | "FORM_SUBMIT" | "DOWNLOAD" | "DIALOG";

export interface GuardOptions {
  startOrigin: string;
  /** Network policy decision for an origin (SSRF guard + project allowlist), cached by the caller. */
  allowOrigin(url: string): Promise<boolean>;
  /** Side-effecting methods pass only when the environment approved mutation (or during an authorized sign-in). */
  allowMutations: boolean;
  /** When mutations are not allowed: the only side-effecting requests let through (automated sign-in endpoints). */
  mutationException?: ((url: string) => boolean) | undefined;
  denyPatterns: string[];
  /** Same-origin only: a token header from a TOKEN auth profile. Never sent to other origins. */
  header?: { name: string; value: string } | undefined;
  onBlocked(
    kind: BlockKind,
    target: string,
    reason: string,
    resourceType: string,
    method: string,
  ): void;
  onThirdParty?(host: string, resourceType: string): void;
}

const CHECKED_TYPES = new Set([
  "document",
  "fetch",
  "xhr",
  "eventsource",
  "websocket",
  "other",
]);

/**
 * Every request of the context passes this guard: network policy for each origin, side-effecting methods blocked in
 * read-only mode, and same-origin document/API GETs whose URL names a state-changing action blocked too (a GET is not
 * trusted to be harmless). Blocked requests are aborted before they leave the browser.
 */
export async function installGuard(
  context: BrowserContext,
  opts: GuardOptions,
): Promise<void> {
  await context.route("**/*", async (route: Route) => {
    const request = route.request();
    const url = request.url();
    if (!url.startsWith("http:") && !url.startsWith("https:"))
      return route.continue();
    const method = request.method();
    const type = request.resourceType();
    let origin: string;
    try {
      origin = new URL(url).origin;
    } catch {
      return route.abort("blockedbyclient");
    }
    const sameOrigin = origin === opts.startOrigin;
    if (!sameOrigin) opts.onThirdParty?.(new URL(url).host, type);
    if (!isSafeMethod(method) && !opts.allowMutations && !opts.mutationException?.(url)) {
      const kind: BlockKind = type === "document" ? "FORM_SUBMIT" : "REQUEST";
      opts.onBlocked(
        kind,
        `${method} ${withoutQuery(url)}`,
        `${method} is not allowed in read-only discovery`,
        type,
        method,
      );
      return route.abort("blockedbyclient");
    }
    if (sameOrigin && CHECKED_TYPES.has(type) && isSafeMethod(method)) {
      const decision = classifyLink(
        url,
        "",
        opts.startOrigin,
        opts.denyPatterns,
      );
      if (!decision.follow && decision.kind === "BLOCKED") {
        opts.onBlocked(
          type === "document" ? "NAVIGATION" : "REQUEST",
          `${method} ${withoutQuery(url)}`,
          decision.reason ?? "blocked",
          type,
          method,
        );
        return route.abort("blockedbyclient");
      }
    }
    if (!(await opts.allowOrigin(url))) {
      opts.onBlocked(
        "REQUEST",
        `${method} ${origin}`,
        "origin not allowed by the network policy",
        type,
        method,
      );
      return route.abort("blockedbyclient");
    }
    if (sameOrigin && opts.header) {
      return route.continue({
        headers: {
          ...request.headers(),
          [opts.header.name.toLowerCase()]: opts.header.value,
        },
      });
    }
    return route.continue();
  });
}

/** Caches network-policy decisions per origin for one job. */
export function originPolicy(
  check: (url: string) => Promise<boolean>,
): (url: string) => Promise<boolean> {
  const decisions = new Map<string, Promise<boolean>>();
  return (url: string) => {
    const origin = new URL(url).origin;
    let decision = decisions.get(origin);
    if (!decision) {
      decision = check(url).catch(() => false);
      decisions.set(origin, decision);
    }
    return decision;
  };
}
