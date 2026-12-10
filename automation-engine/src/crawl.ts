import {
  ContractValidator,
  type CrawlRequest,
  type CrawlResult,
} from "@qai/contracts";
import {
  PermanentJobError,
  RetryableJobError,
  type JobHandler,
} from "@qai/worker-runtime";
import { chromium, type Browser, type Page, type Route } from "playwright";

const validator = new ContractValidator();
const SAFE_METHODS = new Set(["GET", "HEAD", "OPTIONS"]);
/** Not needed to map an application; skipped to keep crawls fast. */
const SKIPPED_RESOURCES = new Set(["image", "media", "font"]);
const MAX_ENDPOINTS = 200;
const MAX_BLOCKED = 100;

interface Extracted {
  title: string;
  headings: string[];
  links: string[];
  forms: Array<{ method: string; action: string; fields: Array<{ name: string; type: string; required: boolean }> }>;
  buttons: string[];
}

function withoutQuery(raw: string): string {
  try {
    const u = new URL(raw);
    return `${u.origin}${u.pathname}`;
  } catch {
    return raw.slice(0, 2048);
  }
}

function normalize(raw: string, base?: string): string | undefined {
  try {
    const u = new URL(raw, base);
    if (u.protocol !== "http:" && u.protocol !== "https:") return undefined;
    u.hash = "";
    u.username = "";
    u.password = "";
    return u.toString();
  } catch {
    return undefined;
  }
}

/**
 * exploration.crawl: maps an application read-only. Every navigation and every new origin a page contacts is
 * checked with the backend's network policy (SSRF guard + project allowlist); requests with side-effecting methods
 * are aborted, as are downloads and dialogs. Only same-origin links are followed, within page, depth and time
 * limits. It records structure (headings, form field names/types, button labels) and endpoint method/URL/status —
 * never field values, request or response bodies, cookies or headers.
 */
export const crawlHandler: JobHandler = async ({
  job,
  signal,
  backend,
  correlationId,
  emitEvent,
  reportProgress,
}) => {
  const projectId = job.projectId;
  if (!projectId)
    throw new PermanentJobError(
      "PROJECT_REQUIRED",
      "Crawl jobs must belong to a project",
    );
  const checked = validator.validate<CrawlRequest>(
    "crawl.schema.json",
    job.payload,
    "CrawlRequest",
  );
  if (!checked.ok)
    throw new PermanentJobError(
      "INVALID_PAYLOAD",
      "Crawl request does not match its contract",
    );
  const req = checked.value;
  const start = normalize(req.url);
  if (!start)
    throw new PermanentJobError(
      "INVALID_URL",
      "Only http(s) URLs can be crawled",
    );

  const originDecisions = new Map<string, Promise<boolean>>();
  const allowedOrigin = (url: string): Promise<boolean> => {
    const origin = new URL(url).origin;
    let decision = originDecisions.get(origin);
    if (!decision) {
      decision = backend
        .checkUrl(projectId, url, correlationId)
        .then((r) => r.allowed);
      originDecisions.set(origin, decision);
    }
    return decision;
  };
  const first = await backend.checkUrl(projectId, start, correlationId);
  if (!first.allowed)
    throw new PermanentJobError(
      "URL_NOT_ALLOWED",
      `The network policy blocks this URL (${first.reason ?? "denied"})`,
    );
  const startOrigin = new URL(start).origin;
  originDecisions.set(startOrigin, Promise.resolve(true));

  const began = Date.now();
  const deadline = began + req.maxRunSeconds * 1000;
  // Shaped like CrawlPage; the whole result is validated against the contract before it is returned.
  const pages: Array<Omit<Extracted, "links"> & { url: string; depth: number; status: number | null; linkCount: number }> = [];
  const endpoints = new Map<string, CrawlResult["endpoints"][number]>();
  const blocked: CrawlResult["blocked"] = [];
  let requestsBlocked = 0;
  let consoleErrors = 0;
  const block = (url: string, reason: string): void => {
    requestsBlocked += 1;
    if (blocked.length < MAX_BLOCKED)
      blocked.push({ url: withoutQuery(url), reason });
  };

  let browser: Browser;
  try {
    browser = await chromium.launch({ headless: true });
  } catch (err) {
    if (String(err).includes("Executable doesn't exist"))
      throw new PermanentJobError(
        "BROWSER_UNAVAILABLE",
        "Chromium is not installed",
      );
    throw new RetryableJobError(
      "BROWSER_LAUNCH_FAILED",
      "Chromium could not be started",
    );
  }
  const onAbort = (): void => void browser.close();
  signal.addEventListener("abort", onAbort, { once: true });
  try {
    const context = await browser.newContext({
      viewport: req.viewport ?? { width: 1366, height: 768 },
      acceptDownloads: false,
      serviceWorkers: "block",
    });
    await context.route("**/*", async (route: Route) => {
      const request = route.request();
      const url = request.url();
      if (!url.startsWith("http:") && !url.startsWith("https:"))
        return route.continue();
      if (SKIPPED_RESOURCES.has(request.resourceType()))
        return route.abort("blockedbyclient");
      if (!SAFE_METHODS.has(request.method())) {
        block(url, `method ${request.method()} not allowed in read-only crawl`);
        return route.abort("blockedbyclient");
      }
      if (!(await allowedOrigin(url))) {
        block(url, "origin not allowed by network policy");
        return route.abort("blockedbyclient");
      }
      return route.continue();
    });
    const page = await context.newPage();
    page.on("dialog", (d) => void d.dismiss());
    page.on("console", (m) => {
      if (m.type() === "error") consoleErrors += 1;
    });
    page.on("response", (res) => {
      const r = res.request();
      const type = r.resourceType();
      if (type !== "fetch" && type !== "xhr" && type !== "document") return;
      const key = `${r.method()} ${withoutQuery(res.url())} ${res.status()}`;
      if (!endpoints.has(key) && endpoints.size < MAX_ENDPOINTS)
        endpoints.set(key, {
          method: r.method(),
          url: withoutQuery(res.url()),
          status: res.status(),
          resourceType: type,
        });
    });

    const queue: Array<{ url: string; depth: number }> = [
      { url: start, depth: 0 },
    ];
    const seen = new Set<string>([start]);
    let truncated = false;
    while (queue.length) {
      if (signal.aborted) break;
      if (pages.length >= req.maxPages || Date.now() > deadline) {
        truncated = true;
        break;
      }
      const next = queue.shift();
      if (!next) break;
      const visited = await visit(
        page,
        next.url,
        Math.min(30_000, Math.max(1_000, deadline - Date.now())),
      );
      if (!visited) continue;
      const finalUrl = normalize(page.url()) ?? next.url;
      if (new URL(finalUrl).origin !== startOrigin) {
        const ok = (
          await backend.checkUrl(projectId, finalUrl, correlationId, next.url)
        ).allowed;
        if (!ok) {
          block(finalUrl, "redirect target not allowed by network policy");
          continue;
        }
      }
      // A page that navigates away or crashes while being read is skipped, not fatal.
      const data = await extract(page).catch(() => undefined);
      if (!data) continue;
      pages.push({
        url: finalUrl.slice(0, 2048),
        title: data.title.slice(0, 500),
        depth: next.depth,
        status: visited.status,
        headings: data.headings,
        linkCount: data.links.length,
        forms: data.forms,
        buttons: data.buttons,
      });
      reportProgress({ pagesVisited: pages.length, maxPages: req.maxPages });
      await emitEvent({
        eventType: "exploration.page_visited",
        stage: "EXPLORATION",
        severity: "INFO",
        message: `Visited ${withoutQuery(finalUrl).slice(0, 300)}`,
        metadata: {
          depth: next.depth,
          status: visited.status,
          forms: data.forms.length,
        },
        progressPercent: Math.round((pages.length / req.maxPages) * 100),
      });
      if (next.depth >= req.maxDepth) continue;
      for (const link of data.links) {
        const url = normalize(link, finalUrl);
        if (!url || seen.has(url) || new URL(url).origin !== startOrigin)
          continue;
        seen.add(url);
        queue.push({ url, depth: next.depth + 1 });
      }
    }
    if (signal.aborted)
      throw new RetryableJobError("CANCELLED", "crawl stopped");

    const result = {
      startUrl: start,
      pages,
      endpoints: [...endpoints.values()],
      blocked,
      stats: {
        pagesVisited: pages.length,
        requestsBlocked,
        consoleErrors,
        durationMs: Date.now() - began,
        truncated: truncated || queue.length > 0,
      },
    };
    return { result: { ...validator.assert<CrawlResult>("crawl.schema.json", result, "CrawlResult") } };
  } finally {
    signal.removeEventListener("abort", onAbort);
    await browser.close().catch(() => undefined); // already closed on abort
  }
};

async function visit(
  page: Page,
  url: string,
  timeout: number,
): Promise<{ status: number | null } | undefined> {
  try {
    const res = await page.goto(url, {
      waitUntil: "domcontentloaded",
      timeout,
    });
    // Give client-side apps a moment to render and call their APIs; a page that never goes idle is still mapped.
    await page
      .waitForLoadState("networkidle", { timeout: Math.min(5_000, timeout) })
      .then(
        () => true,
        () => false,
      );
    return { status: res?.status() ?? null };
  } catch {
    // Navigation failures (blocked, timeouts, TLS errors) skip the page; they are not job failures.
    return undefined;
  }
}

function extract(page: Page): Promise<Extracted> {
  return page.evaluate(() => {
    const text = (el: Element | null, max: number): string =>
      (el?.textContent ?? "").replace(/\s+/g, " ").trim().slice(0, max);
    const headings = Array.from(document.querySelectorAll("h1, h2, h3"))
      .map((h) => text(h, 200))
      .filter(Boolean)
      .slice(0, 30);
    const links = Array.from(document.querySelectorAll("a[href]"))
      .map((a) => (a as HTMLAnchorElement).href)
      .slice(0, 500);
    const forms = Array.from(document.querySelectorAll("form"))
      .slice(0, 20)
      .map((f) => ({
        method: (f.getAttribute("method") ?? "GET").toUpperCase().slice(0, 16),
        action: (f.getAttribute("action") ?? "").slice(0, 2048),
        fields: Array.from(f.querySelectorAll("input, select, textarea"))
          .filter((el) => (el as HTMLInputElement).type !== "hidden")
          .slice(0, 50)
          .map((el) => {
            const input = el as HTMLInputElement;
            return {
              name: (
                input.name ||
                input.id ||
                input.getAttribute("aria-label") ||
                ""
              ).slice(0, 200),
              type: (el.tagName === "INPUT"
                ? input.type
                : el.tagName.toLowerCase()
              ).slice(0, 32),
              required: input.required,
            };
          }),
      }));
    const buttons = Array.from(
      document.querySelectorAll("button, [role=button], input[type=submit]"),
    )
      .map(
        (b) =>
          text(b, 200) || ((b as HTMLInputElement).value ?? "").slice(0, 200),
      )
      .filter(Boolean)
      .slice(0, 50);
    return { title: document.title, headings, links, forms, buttons };
  });
}
