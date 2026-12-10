import { createHash } from "node:crypto";
import {
  ContractValidator,
  type ApiObservation,
  type BlockedAction,
  type DiscoveryContext,
  type DiscoveryRequest,
  type ElementObservation,
  type ExplorationReport,
  type LabelledLink,
  type PageObservation,
  type ResolvedPage,
} from "@qai/contracts";
import {
  PermanentJobError,
  RetryableJobError,
  type JobContext,
  type JobHandler,
} from "@qai/worker-runtime";
import type { Page, Response } from "playwright";
import {
  BrowserUnavailableError,
  type BrowserPool,
  type ContextLease,
} from "../browser/pool.js";
import { authWall, establishSession, type AuthOutcome } from "./auth.js";
import { DiscoveryClient } from "./client.js";
import {
  clearMarkers,
  extractPage,
  markSensitive,
  snapshotDom,
  type PageExtract,
  type RawElement,
} from "./extract.js";
import { installGuard, originPolicy, type BlockKind } from "./guard.js";
import { jsonShape, redact } from "./redact.js";
import { canonicalUrl, routeKey, withoutQuery } from "./routes.js";
import { classifyControl, classifyLink } from "./safety.js";

const validator = new ContractValidator();
const SCHEMA = "discovery.schema.json";
const MAX_REVEAL_CLICKS_PER_PAGE = 15;
const MAX_BLOCKED_ACTIONS = 200;
const MAX_SHAPE_BYTES = 256 * 1024;
const PAGE_BATCH = 5;
/** Bodies the page never reads can stay pending in Chromium; the shape is optional, so give up after this. */
const SHAPE_TIMEOUT_MS = 2_000;

type Limit = "MAX_PAGES" | "MAX_DEPTH" | "MAX_DURATION" | "CANCELLED";

interface QueueItem {
  url: string;
  depth: number;
}

interface VisitedPage {
  observation: PageObservation;
  components: Record<string, number>;
  resolved?: ResolvedPage;
}

/** Mutable state of one exploration (one job). */
class Run {
  readonly began = Date.now();
  readonly queue: QueueItem[] = [];
  readonly seenUrls = new Set<string>();
  readonly seenRoutes = new Set<string>();
  readonly states = new Set<string>();
  readonly pages: VisitedPage[] = [];
  readonly pending: VisitedPage[] = [];
  readonly blocked: BlockedAction[] = [];
  readonly blockedKeys = new Set<string>();
  readonly apis = new Map<
    string,
    { method: string; route: string; statuses: Set<number>; blocked: boolean }
  >();
  readonly relationships = new Map<
    string,
    { from: string; to: string; kind: "NAVIGATES_TO" | "CALLS" | "REVEALS" }
  >();
  readonly dependencies = new Map<string, Set<string>>();
  readonly incomplete: Array<{ url: string; reason: string }> = [];
  readonly limits = new Set<Limit>();
  readonly evidence = new Set<string>();
  actionsBlocked = 0;
  requestsBlocked = 0;
  revealClicks = 0;
  elements = 0;
  loginRedirects = 0;
  sessionLost = false;
  inFlight = 0;

  constructor(
    readonly req: Required<
      Pick<DiscoveryRequest, "maxPages" | "maxDepth" | "maxRunSeconds">
    > &
      DiscoveryRequest,
    readonly startUrl: string,
    readonly startOrigin: string,
    readonly ctx: DiscoveryContext,
  ) {}

  get deadline(): number {
    return this.began + this.req.maxRunSeconds * 1000;
  }

  block(
    kind: BlockKind,
    target: string,
    reason: string,
    pageUrl?: string,
  ): void {
    if (kind === "REQUEST" || kind === "FORM_SUBMIT") this.requestsBlocked += 1;
    else this.actionsBlocked += 1;
    const key = `${kind}|${target}`;
    if (this.blockedKeys.has(key) || this.blocked.length >= MAX_BLOCKED_ACTIONS)
      return;
    this.blockedKeys.add(key);
    const entry: BlockedAction = {
      kind,
      target: redact(target).slice(0, 500),
      reason: reason.slice(0, 300),
    };
    if (pageUrl) entry.pageUrl = withoutQuery(pageUrl).slice(0, 2048);
    this.blocked.push(entry);
  }

  api(
    method: string,
    url: string,
    status: number | null,
    blocked: boolean,
  ): void {
    const route =
      `${this.originOf(url)}${routeKey(url) ?? withoutQuery(url)}`.slice(
        0,
        2048,
      );
    const key = `${method} ${route}`;
    let entry = this.apis.get(key);
    if (!entry) {
      if (this.apis.size >= 300) return;
      entry = { method, route, statuses: new Set(), blocked };
      this.apis.set(key, entry);
    }
    if (status !== null && entry.statuses.size < 30) entry.statuses.add(status);
    entry.blocked = entry.blocked && blocked;
  }

  relate(
    from: string,
    to: string,
    kind: "NAVIGATES_TO" | "CALLS" | "REVEALS",
  ): void {
    if (this.relationships.size >= 1000) return;
    const key = `${kind}|${from}|${to}`;
    if (!this.relationships.has(key)) {
      this.relationships.set(key, {
        from: from.slice(0, 2048),
        to: to.slice(0, 2048),
        kind,
      });
    }
  }

  private originOf(url: string): string {
    try {
      const u = new URL(url);
      return u.origin === this.startOrigin ? "" : u.origin;
    } catch {
      return "";
    }
  }
}

export interface DiscoveryDeps {
  pool: BrowserPool;
  /** Poll interval while waiting for a manual sign-in (tests shorten it). */
  interactionPollMs?: number;
}

/**
 * exploration.discover: autonomous, read-only application discovery. Navigates same-origin links (breadth first,
 * bounded by pages, depth, time and concurrency) in an isolated browser context, clicks only controls that reveal
 * content, blocks side-effecting requests and anything that names a state-changing action, captures redacted
 * evidence, and sends page observations to the backend, which resolves them into the knowledge graph.
 */
export function discoveryHandler(deps: DiscoveryDeps): JobHandler {
  return async (jobCtx) => {
    const { job, signal, backend, correlationId, workerId } = jobCtx;
    const projectId = job.projectId;
    if (!projectId)
      throw new PermanentJobError(
        "PROJECT_REQUIRED",
        "Discovery jobs must belong to a project",
      );
    const checked = validator.validate<DiscoveryRequest>(
      SCHEMA,
      job.payload,
      "DiscoveryRequest",
    );
    if (!checked.ok)
      throw new PermanentJobError(
        "INVALID_PAYLOAD",
        "Discovery request does not match its contract",
      );
    const req = checked.value;
    const startUrl = canonicalUrl(req.url);
    if (!startUrl)
      throw new PermanentJobError(
        "INVALID_URL",
        "Only http(s) URLs can be explored",
      );
    const startOrigin = new URL(startUrl).origin;

    const client = new DiscoveryClient(
      backend,
      job.id,
      projectId,
      workerId,
      correlationId,
    );
    const context = await client.context();
    const engine = req.browser ?? "CHROMIUM";
    const device = req.device ?? "DESKTOP";
    const mutation = req.mode === "MUTATION" && context.mutationAllowed;
    const run = new Run(req, startUrl, startOrigin, context);

    const emit = (
      eventType: string,
      severity: "INFO" | "WARN" | "ERROR",
      message: string,
      metadata?: Record<string, unknown>,
      extra: { moduleName?: string; progressPercent?: number } = {},
    ): Promise<void> =>
      jobCtx.emitEvent({
        eventType,
        stage: "EXPLORATION",
        severity,
        message: redact(message).slice(0, 1000),
        agentId: "explorer",
        ...(metadata ? { metadata } : {}),
        ...extra,
      });

    const first = await backend.checkUrl(projectId, startUrl, correlationId);
    if (!first.allowed) {
      throw new PermanentJobError(
        "URL_NOT_ALLOWED",
        `The network policy blocks this URL (${first.reason ?? "denied"})`,
      );
    }
    const allowOrigin = originPolicy((url) =>
      backend.checkUrl(projectId, url, correlationId).then((r) => r.allowed),
    );
    const guard = {
      startOrigin,
      allowOrigin,
      denyPatterns: context.denyPatterns,
      onBlocked: (
        kind: BlockKind,
        target: string,
        reason: string,
        type: string,
        method: string,
      ) => {
        run.block(kind, target, reason);
        if (type === "fetch" || type === "xhr") {
          const url = target.slice(target.indexOf(" ") + 1);
          run.api(method, url, null, true);
        }
      },
      onThirdParty: (host: string, type: string) => {
        let set = run.dependencies.get(host);
        if (!set) {
          if (run.dependencies.size >= 100) return;
          set = new Set();
          run.dependencies.set(host, set);
        }
        if (set.size < 25) set.add(type);
      },
    };

    await emit(
      "exploration.started",
      "INFO",
      `Discovery started at ${withoutQuery(startUrl)}`,
      {
        browser: engine,
        device,
        headless: req.headless !== false,
        mode: mutation ? "MUTATION_APPROVED" : "READ_ONLY",
        maxPages: req.maxPages,
        maxDepth: req.maxDepth,
        concurrency: req.concurrency ?? 2,
      },
    );

    let auth: AuthOutcome;
    try {
      auth = await establishSession(context.authProfile, {
        pool: deps.pool,
        client,
        engine,
        device,
        startUrl,
        guard,
        signal,
        emit,
        ...(deps.interactionPollMs ? { pollMs: deps.interactionPollMs } : {}),
      });
    } catch (err) {
      throw browserError(err);
    }

    let lease: ContextLease;
    try {
      lease = await deps.pool.open({
        engine,
        device,
        headless: req.headless !== false,
        signal,
        ...(req.viewport ? { viewport: req.viewport } : {}),
        ...(auth.storageState ? { storageState: auth.storageState } : {}),
      });
    } catch (err) {
      throw browserError(err);
    }
    const onAbort = (): void => void lease.close();
    signal.addEventListener("abort", onAbort, { once: true });
    try {
      await installGuard(lease.context, {
        ...guard,
        allowMutations: mutation,
        header: auth.header,
      });
      run.queue.push({ url: startUrl, depth: 0 });
      run.seenUrls.add(startUrl);
      const workers = Math.max(1, Math.min(4, req.concurrency ?? 2));
      const pages = await Promise.all(
        Array.from({ length: workers }, () => lease.context.newPage()),
      );
      await Promise.all(
        pages.map((page, i) =>
          explore(page, i, run, client, jobCtx, emit, auth),
        ),
      );
      if (signal.aborted)
        throw new RetryableJobError("CANCELLED", "discovery stopped");
      await flush(run, client, emit);

      const report = buildReport(run, engine, device, mutation, auth, context);
      await client.complete({
        ...report.stats,
        coverage: report.coverage.status,
        auth: report.auth.status,
      });
      await emit(
        "exploration.completed",
        "INFO",
        `Discovery finished: ${report.stats.pagesVisited} pages, ${report.modules.length} modules, ${report.stats.apiEndpoints} API endpoints, ${report.stats.actionsBlocked + report.stats.requestsBlocked} actions blocked`,
        {
          coverage: report.coverage.status,
          limitsReached: report.stats.limitsReached,
        },
        { progressPercent: 100 },
      );
      return {
        outcome:
          report.coverage.status === "BOUNDED"
            ? "SUCCEEDED"
            : "PARTIALLY_SUCCEEDED",
        result: {
          ...validator.assert<ExplorationReport>(
            SCHEMA,
            report,
            "ExplorationReport",
          ),
        },
      };
    } catch (err) {
      if (signal.aborted)
        throw new RetryableJobError("CANCELLED", "discovery stopped");
      throw err;
    } finally {
      signal.removeEventListener("abort", onAbort);
      await lease.close();
    }
  };
}

function browserError(err: unknown): unknown {
  if (err instanceof BrowserUnavailableError)
    return new PermanentJobError("BROWSER_UNAVAILABLE", err.message);
  return err;
}

/** One exploration lane: pulls URLs from the shared queue until it is empty (and no lane can add more) or limits hit. */
async function explore(
  page: Page,
  lane: number,
  run: Run,
  client: DiscoveryClient,
  jobCtx: JobContext,
  emit: (
    t: string,
    s: "INFO" | "WARN" | "ERROR",
    m: string,
    md?: Record<string, unknown>,
    x?: { moduleName?: string; progressPercent?: number },
  ) => Promise<void>,
  auth: AuthOutcome,
): Promise<void> {
  page.on("dialog", (d) => {
    run.block(
      "DIALOG",
      d.type(),
      "browser dialogs are dismissed, never confirmed",
      page.url(),
    );
    void d.dismiss().catch(() => undefined); // the page may already be gone
  });
  let apiCalls: ApiObservation[] = [];
  const shapes: Array<Promise<void>> = [];
  page.on("response", (res: Response) => {
    const r = res.request();
    const type = r.resourceType();
    if (type !== "fetch" && type !== "xhr") return;
    const obs: ApiObservation = {
      method: r.method(),
      url: withoutQuery(res.url()).slice(0, 2048),
      status: res.status(),
    };
    const contentType = (res.headers()["content-type"] ?? "")
      .split(";")[0]
      ?.trim();
    if (contentType) obs.contentType = contentType.slice(0, 127);
    run.api(obs.method, res.url(), res.status(), false);
    if (
      contentType === "application/json" &&
      Number(res.headers()["content-length"] ?? "0") <= MAX_SHAPE_BYTES
    ) {
      shapes.push(
        withTimeout(res.body(), SHAPE_TIMEOUT_MS)
          .then((b) => {
            if (b.length <= MAX_SHAPE_BYTES)
              obs.responseShape = jsonShape(
                JSON.parse(b.toString("utf8")),
              ) as ApiObservation["responseShape"];
          })
          .catch(() => undefined), // bodies of redirected or aborted responses are unavailable; the shape is optional
      );
    }
    if (apiCalls.length < 100) apiCalls.push(obs);
  });

  while (!jobCtx.signal.aborted) {
    if (Date.now() > run.deadline) {
      run.limits.add("MAX_DURATION");
      return;
    }
    if (run.sessionLost) return;
    const next = run.queue.shift();
    if (!next) {
      if (run.inFlight === 0) return;
      await new Promise((r) => setTimeout(r, 100)); // another lane may still enqueue links
      continue;
    }
    if (run.pages.length + run.inFlight >= run.req.maxPages) {
      run.limits.add("MAX_PAGES");
      run.queue.unshift(next);
      return;
    }
    run.inFlight += 1;
    apiCalls = [];
    shapes.length = 0;
    try {
      const visited = await visit(page, lane, next, run, emit, auth);
      if (visited) {
        await Promise.all(shapes);
        visited.observation.apiCalls = apiCalls.slice(0, 100);
        for (const c of visited.observation.apiCalls)
          run.relate(
            routeKey(visited.observation.url) ?? "/",
            `${c.method} ${routeKey(c.url) ?? c.url}`,
            "CALLS",
          );
        run.elements += visited.observation.elements.length;
        await captureEvidence(page, visited, run, client);
        run.pages.push(visited);
        run.pending.push(visited);
        if (run.pending.length >= PAGE_BATCH) await flush(run, client, emit);
        const percent = Math.min(
          99,
          Math.round((run.pages.length / run.req.maxPages) * 100),
        );
        jobCtx.reportProgress({
          pagesVisited: run.pages.length,
          maxPages: run.req.maxPages,
          queued: run.queue.length,
        });
        await emit(
          "exploration.page_discovered",
          visited.observation.access === "VISIBLE" ? "INFO" : "WARN",
          `${visited.observation.access === "VISIBLE" ? "Discovered" : `Recorded (${visited.observation.access})`} ${routeKey(visited.observation.url) ?? visited.observation.url}: ${visited.observation.title}`,
          {
            depth: visited.observation.depth,
            status: visited.observation.status,
            access: visited.observation.access,
            elements: visited.observation.elements.length,
            apiCalls: visited.observation.apiCalls.length,
            evidence: visited.observation.evidenceIds.length,
          },
          { progressPercent: percent },
        );
      }
    } catch (err) {
      if (jobCtx.signal.aborted) return;
      if (err instanceof PermanentJobError) throw err;
      run.incomplete.push({
        url: withoutQuery(next.url).slice(0, 2048),
        reason: `exploration error: ${String(err).slice(0, 200)}`,
      });
      await emit(
        "exploration.error",
        "WARN",
        `Could not explore ${withoutQuery(next.url)}`,
        { error: String(err).slice(0, 300) },
      );
    } finally {
      run.inFlight -= 1;
    }
  }
  run.limits.add("CANCELLED");
}

async function visit(
  page: Page,
  lane: number,
  item: QueueItem,
  run: Run,
  emit: (
    t: string,
    s: "INFO" | "WARN" | "ERROR",
    m: string,
    md?: Record<string, unknown>,
  ) => Promise<void>,
  auth: AuthOutcome,
): Promise<VisitedPage | undefined> {
  const timeout = Math.min(30_000, Math.max(1_000, run.deadline - Date.now()));
  let status: number | null = null;
  try {
    const res = await page.goto(item.url, {
      waitUntil: "domcontentloaded",
      timeout,
    });
    status = res?.status() ?? null;
  } catch (err) {
    run.incomplete.push({
      url: withoutQuery(item.url).slice(0, 2048),
      reason: `navigation failed: ${String(err).split("\n")[0]?.slice(0, 200)}`,
    });
    return undefined;
  }
  await page
    .waitForLoadState("networkidle", { timeout: Math.min(5_000, timeout) })
    .catch(() => undefined); // never-idle apps are still mapped
  const finalUrl = canonicalUrl(page.url()) ?? item.url;
  if (new URL(finalUrl).origin !== run.startOrigin) {
    run.incomplete.push({
      url: withoutQuery(item.url).slice(0, 2048),
      reason: "redirected to another origin",
    });
    return undefined;
  }
  const finalRoute = routeKey(finalUrl) ?? "/";
  if (finalUrl !== item.url) {
    // Several URLs for one page: the redirect target is the page; only its first visit is recorded.
    if (run.seenRoutes.has(finalRoute) && routeKey(item.url) !== finalRoute)
      return undefined;
  }
  run.seenRoutes.add(finalRoute);
  run.seenUrls.add(finalUrl);

  const prefix = `q${lane}-${run.pages.length}`;
  const data = await extractPage(page, prefix);
  const wall = await authWall(page);
  let access: PageObservation["access"] = "VISIBLE";
  if (
    status === 401 ||
    status === 403 ||
    (data.deniedText &&
      (status === null || status >= 400 || data.elements.length < 40))
  ) {
    access = "DENIED";
  } else if (auth.status !== "ANONYMOUS" && (wall.login || wall.otp)) {
    access = "LOGIN_REDIRECT";
    run.loginRedirects += 1;
    if (run.loginRedirects >= 2) {
      run.sessionLost = true;
      await emit(
        "auth.session_lost",
        "ERROR",
        "The application signed the session out during discovery; stopping",
      );
    }
  } else if (status === null || status >= 500 || status === 404) {
    access = "ERROR";
  }

  const elements = toElements(data.elements);
  const signature = sha(data.skeleton);
  run.states.add(`${finalRoute}|${signature}`);
  const components = { ...data.components };
  if (access === "VISIBLE")
    await reveal(page, data, elements, run, finalUrl, finalRoute, components);
  await clearMarkers(page).catch(() => undefined); // navigation during a reveal click removes them anyway

  // Links: follow safe same-origin ones, record the rest as blocked.
  const links: LabelledLink[] = [];
  for (const l of data.links) {
    const url = canonicalUrl(l.url, finalUrl);
    if (!url) continue;
    const label = redact(l.label).slice(0, 200) || "(unlabelled)";
    if (links.length < 200) links.push({ label, url: url.slice(0, 2048) });
    const decision = classifyLink(
      url,
      l.label,
      run.startOrigin,
      run.ctx.denyPatterns,
      l.download,
    );
    if (!decision.follow) {
      if (decision.kind === "BLOCKED")
        run.block(
          "NAVIGATION",
          `${label} → ${withoutQuery(url)}`,
          decision.reason ?? "blocked",
          finalUrl,
        );
      else if (decision.kind === "DOWNLOAD")
        run.block(
          "DOWNLOAD",
          `${label} → ${withoutQuery(url)}`,
          decision.reason ?? "download",
          finalUrl,
        );
      continue;
    }
    const target = routeKey(url) ?? "/";
    if (target !== finalRoute) run.relate(finalRoute, target, "NAVIGATES_TO");
    if (
      access !== "VISIBLE" ||
      run.seenUrls.has(url) ||
      run.seenRoutes.has(target)
    )
      continue;
    if (item.depth >= run.req.maxDepth) {
      run.limits.add("MAX_DEPTH");
      continue;
    }
    if (run.queue.some((q) => routeKey(q.url) === target)) continue;
    run.seenUrls.add(url);
    run.queue.push({ url, depth: item.depth + 1 });
  }

  const observation: PageObservation = {
    key: sha(`${finalUrl}|${item.depth}`).slice(0, 64),
    url: finalUrl.slice(0, 2048),
    title: redact(data.title).slice(0, 500),
    headings: data.headings.map((h) => redact(h).slice(0, 200)).slice(0, 30),
    depth: item.depth,
    status,
    access,
    domSignature: signature,
    breadcrumbs: labelled(data.breadcrumbs, 25),
    navPath: labelled(data.navPath, 25),
    subNav: labelled(data.subNav, 50),
    elements: elements.slice(0, 300),
    links,
    apiCalls: [],
    evidenceIds: [],
  };
  if (finalUrl !== item.url) observation.requestedUrl = item.url.slice(0, 2048);
  return { observation, components };
}

/** Clicks controls whose semantics reveal content; records every other control as blocked or unclassified. */
async function reveal(
  page: Page,
  data: PageExtract,
  elements: ElementObservation[],
  run: Run,
  pageUrl: string,
  route: string,
  components: Record<string, number>,
): Promise<void> {
  const known = new Map(elements.map((e) => [`${e.kind}|${e.locator}`, e]));
  let clicks = 0;
  for (const control of data.controls) {
    const decision = classifyControl(control.facts);
    const label = redact(control.facts.label).slice(0, 200);
    if (decision.safety !== "REVEAL") {
      const el: ElementObservation = {
        kind: "BUTTON",
        name: label || "(unlabelled)",
        locator: control.locator.slice(0, 500),
        safety: decision.safety,
      };
      if (!known.has(`BUTTON|${el.locator}`) && elements.length < 300) {
        known.set(`BUTTON|${el.locator}`, el);
        elements.push(el);
      }
      if (!control.facts.hasHref) {
        run.block(
          decision.reason === "form submission" ? "FORM_SUBMIT" : "CLICK",
          label || control.locator,
          decision.safety === "UNCLASSIFIED"
            ? `not clicked: ${decision.reason ?? "unclassified"}`
            : (decision.reason ?? "blocked"),
          pageUrl,
        );
      }
      continue;
    }
    if (clicks >= MAX_REVEAL_CLICKS_PER_PAGE || Date.now() > run.deadline) {
      run.incomplete.push({
        url: withoutQuery(pageUrl).slice(0, 2048),
        reason: `reveal limit reached before "${label}"`,
      });
      break;
    }
    const target = page.locator(`[data-qai-ref="${control.ref}"]`);
    if (!(await target.isVisible().catch(() => false))) continue;
    const before = page.url();
    try {
      await target.click({ timeout: 2_000 });
    } catch {
      continue; // covered or detached by an earlier reveal; it stays recorded as a REVEAL control
    }
    clicks += 1;
    run.revealClicks += 1;
    await page.waitForTimeout(250);
    if (canonicalUrl(page.url()) !== canonicalUrl(before)) {
      // A "reveal" that navigated: treat it as a link instead, go back.
      run.block(
        "CLICK",
        label,
        "control navigated; not used for reveal",
        pageUrl,
      );
      await page
        .goBack({ waitUntil: "domcontentloaded" })
        .catch(() => undefined);
      break;
    }
    const after = await extractPage(page, "").catch(
      () => undefined,
    );
    if (!after) continue;
    const signature = sha(after.skeleton);
    run.states.add(`${route}|${signature}`);
    const revealedBy = control.locator.slice(0, 500);
    for (const e of toElements(after.elements)) {
      const k = `${e.kind}|${e.locator}`;
      const existing = known.get(k);
      if (existing) {
        // Was on the page but hidden; this control showed it.
        if (existing.attributes?.["hidden"] === true && e.attributes?.["hidden"] !== true) {
          delete existing.attributes["hidden"];
          existing.revealedBy ??= revealedBy;
        }
        continue;
      }
      if (elements.length >= 300) continue;
      const added = { ...e, revealedBy };
      known.set(k, added);
      elements.push(added);
    }
    for (const [k, v] of Object.entries(after.components))
      components[k] = Math.max(components[k] ?? 0, v);
    run.relate(
      route,
      `${route} ⟶ ${label || decision.component || "control"}`,
      "REVEALS",
    );
    if (decision.component === "DIALOG" || decision.component === "MENU") {
      await page.keyboard.press("Escape").catch(() => undefined); // close what was opened, without confirming anything
    }
    elements.push({
      kind:
        decision.component === "TAB"
          ? "TAB"
          : decision.component === "DIALOG"
            ? "BUTTON"
            : (decision.component ?? "BUTTON"),
      name: label || "(unlabelled)",
      locator: revealedBy,
      safety: "REVEAL",
    });
  }
}

async function captureEvidence(
  page: Page,
  visited: VisitedPage,
  run: Run,
  client: DiscoveryClient,
): Promise<void> {
  const obs = visited.observation;
  const summary =
    `${obs.access} ${routeKey(obs.url) ?? obs.url} — ${obs.title}`.slice(
      0,
      2000,
    );
  const upload = async (
    kind: string,
    contentType: string,
    content: Buffer,
    what: string,
  ): Promise<void> => {
    if (!content.length) return;
    const receipt = await client.uploadEvidence({
      kind,
      contentType,
      content,
      sha256: createHash("sha256").update(content).digest("hex"),
      pageUrl: withoutQuery(obs.url),
      summary: `${what}: ${summary}`,
    });
    run.evidence.add(receipt.evidenceId);
    if (
      obs.evidenceIds.length < 25 &&
      !obs.evidenceIds.includes(receipt.evidenceId)
    )
      obs.evidenceIds.push(receipt.evidenceId);
  };
  if (run.req.captureScreenshots !== false) {
    await markSensitive(page).catch(() => 0);
    const png = await page
      .screenshot({
        type: "png",
        fullPage: false,
        animations: "disabled",
        mask: [
          page.locator(
            "[data-qai-mask], input:not([type=hidden]), textarea, select",
          ),
        ],
        maskColor: "#3a3a3a",
      })
      .catch(() => undefined); // a page that navigated away has no screenshot; other evidence still counts
    if (png && png.length <= 3 * 1024 * 1024)
      await upload(
        "SCREENSHOT",
        "image/png",
        png,
        "Screenshot (sensitive text masked)",
      );
  }
  const dom = await snapshotDom(page).catch(() => "");
  if (dom)
    await upload(
      "DOM_SNAPSHOT",
      "text/html",
      Buffer.from(redact(dom), "utf8"),
      "Sanitized DOM",
    );
  const tree = await page
    .locator("body")
    .ariaSnapshot({ timeout: 5_000 })
    .catch(() => "");
  if (tree)
    await upload(
      "ACCESSIBILITY_TREE",
      "text/yaml",
      Buffer.from(redact(tree).slice(0, 1_000_000), "utf8"),
      "Accessibility tree",
    );
  if (obs.apiCalls.length) {
    const log = obs.apiCalls.map((c) => ({
      method: c.method,
      url: c.url,
      status: c.status,
      contentType: c.contentType ?? null,
      responseShape: c.responseShape ?? null,
    }));
    await upload(
      "NETWORK_LOG",
      "application/json",
      Buffer.from(redact(JSON.stringify(log, null, 1)), "utf8"),
      "API calls (no bodies)",
    );
  }
  await clearMarkers(page).catch(() => undefined);
}

async function flush(
  run: Run,
  client: DiscoveryClient,
  emit: (
    t: string,
    s: "INFO" | "WARN" | "ERROR",
    m: string,
    md?: Record<string, unknown>,
    x?: { moduleName?: string },
  ) => Promise<void>,
): Promise<void> {
  while (run.pending.length) {
    const batch = run.pending.splice(0, PAGE_BATCH);
    const resolved = await client.recordPages(batch.map((b) => b.observation));
    const byKey = new Map(resolved.map((r) => [r.key, r]));
    for (const b of batch) {
      const r = byKey.get(b.observation.key);
      if (!r) continue;
      b.resolved = r;
      if (r.modulesCreated > 0 && r.modulePath) {
        await emit(
          "exploration.module_discovered",
          "INFO",
          `Module ${r.modulePath}`,
          { pageId: r.pageId },
          r.moduleName ? { moduleName: r.moduleName } : {},
        );
      }
    }
  }
}

function buildReport(
  run: Run,
  engine: NonNullable<DiscoveryRequest["browser"]>,
  device: NonNullable<DiscoveryRequest["device"]>,
  mutation: boolean,
  auth: AuthOutcome,
  ctx: DiscoveryContext,
): ExplorationReport {
  if (run.queue.length && !run.limits.size) run.limits.add("MAX_PAGES");
  const resolvedPages = run.pages.filter((p) => p.resolved);
  const modules = new Map<
    string,
    { moduleId: string; name: string; path: string; pages: number }
  >();
  for (const p of resolvedPages) {
    const r = p.resolved!;
    if (!r.moduleId || !r.modulePath) continue;
    const m = modules.get(r.moduleId) ?? {
      moduleId: r.moduleId,
      name: (r.moduleName ?? r.modulePath).slice(0, 200),
      path: r.modulePath.slice(0, 1000),
      pages: 0,
    };
    m.pages += 1;
    modules.set(r.moduleId, m);
  }
  const visible = run.pages.filter(
    (p) => p.observation.access === "VISIBLE",
  ).length;
  for (const q of run.queue.slice(0, 200 - run.incomplete.length))
    run.incomplete.push({
      url: withoutQuery(q.url).slice(0, 2048),
      reason: "not visited: exploration limit reached",
    });
  for (const p of run.pages) {
    if (p.observation.access === "DENIED")
      run.incomplete.push({
        url: withoutQuery(p.observation.url),
        reason: "access denied for this role",
      });
    if (p.observation.access === "LOGIN_REDIRECT")
      run.incomplete.push({
        url: withoutQuery(p.observation.url),
        reason: "redirected to sign-in",
      });
  }
  const limitsReached = [...run.limits];
  const coverage: ExplorationReport["coverage"] =
    visible === 0
      ? {
          status: "NONE",
          statement:
            "No page could be explored; nothing is known about this application yet.",
        }
      : {
          status:
            limitsReached.length || run.incomplete.length || run.sessionLost
              ? "PARTIAL"
              : "BOUNDED",
          statement:
            `Explored ${run.pages.length} page(s) reachable by safe same-origin navigation within depth ${run.req.maxDepth}, ` +
            `${run.req.maxPages} pages and ${run.req.maxRunSeconds}s` +
            (limitsReached.length
              ? ` (limits reached: ${limitsReached.join(", ")})`
              : "") +
            ". Coverage is not complete: content behind blocked or unclassified actions, form submissions, other roles, " +
            "feature flags and data-dependent states was not explored.",
        };
  const limitations = [
    "Read-only: forms are never submitted and only tabs, accordions, menus, disclosure toggles and dialog openers are clicked.",
    "Links and requests that name a state-changing action (delete, reset, approve, logout, ...) are never followed, even as GET.",
    "Pages are identified by route template; screens that differ only by query parameters share one page record.",
    "Field values, request and response bodies, cookies and headers are never captured; API responses are recorded as shapes only.",
    "Evidence is redacted (emails, numbers, tokens and secrets removed; sensitive text masked in screenshots) before storage.",
  ];
  if (!mutation && run.req.mode === "MUTATION")
    limitations.push(
      "Mutation was requested but not approved for this environment; ran read-only.",
    );
  if (run.sessionLost)
    limitations.push(
      "The session ended during discovery; later pages were not explored.",
    );
  if (auth.status !== "ANONYMOUS")
    limitations.push(
      `Explored as one application role (${ctx.authProfile?.appRole ?? ctx.authProfile?.name ?? "unknown"}); other roles may see different pages.`,
    );

  const startPage = resolvedPages.find(
    (p) => p.observation.depth === 0,
  )?.resolved;
  const report: ExplorationReport = {
    explorationId: ctx.explorationId,
    startUrl: run.startUrl.slice(0, 2048),
    browser: engine,
    device,
    mode: mutation ? "MUTATION_APPROVED" : "READ_ONLY",
    coverage,
    auth: {
      status: auth.status,
      ...(ctx.authProfile
        ? {
            profileName: ctx.authProfile.name,
            appRole: ctx.authProfile.appRole ?? null,
          }
        : {}),
    },
    stats: {
      pagesVisited: run.pages.length,
      statesVisited: run.states.size,
      elements: run.elements,
      apiEndpoints: run.apis.size,
      evidence: run.evidence.size,
      actionsBlocked: run.actionsBlocked,
      requestsBlocked: run.requestsBlocked,
      revealClicks: run.revealClicks,
      durationMs: Date.now() - run.began,
      queueRemaining: run.queue.length,
      limitsReached,
    },
    pages: resolvedPages.slice(0, 200).map((p) => {
      const r = p.resolved!;
      const entry: ExplorationReport["pages"][number] = {
        pageId: r.pageId,
        moduleId: r.moduleId ?? null,
        modulePath: r.modulePath ?? null,
        url: p.observation.url,
        title: p.observation.title,
        depth: p.observation.depth,
        access: p.observation.access,
        elementCount: p.observation.elements.length,
        components: p.components,
        evidenceIds: p.observation.evidenceIds,
      };
      return entry;
    }),
    modules: [...modules.values()].slice(0, 500),
    apis: [...run.apis.values()]
      .slice(0, 300)
      .map((a) => ({
        method: a.method,
        route: a.route,
        statuses: [...a.statuses],
        blocked: a.blocked,
      })),
    relationships: [...run.relationships.values()].slice(0, 1000),
    blockedActions: run.blocked.slice(0, 200),
    limitations: limitations.slice(0, 50),
    incompleteAreas: dedupe(run.incomplete).slice(0, 200),
    dependencies: [...run.dependencies.entries()]
      .slice(0, 100)
      .map(([host, types]) => ({ host, resourceTypes: [...types] })),
  };
  if (run.req.moduleName) {
    report.requestedModule = {
      name: run.req.moduleName.slice(0, 200),
      resolution: startPage?.modulePath
        ? `Start page placed in "${startPage.modulePath}" from navigation evidence${startPage.moduleName === run.req.moduleName ? "" : " (the name given was used only where the application shows none)"}`
        : "The start page could not be placed in a module",
      ...(startPage?.moduleId ? { moduleId: startPage.moduleId } : {}),
    };
  }
  return report;
}

function toElements(raw: RawElement[]): ElementObservation[] {
  const out: ElementObservation[] = [];
  const seen = new Set<string>();
  for (const e of raw) {
    const locator = e.locator.slice(0, 500);
    const key = `${e.kind}|${locator}`;
    if (seen.has(key)) continue;
    seen.add(key);
    const el: ElementObservation = {
      kind: e.kind as ElementObservation["kind"],
      name: redact(e.name).slice(0, 200),
      locator,
    };
    if (e.role) el.role = e.role.slice(0, 40);
    if (e.attributes) {
      const attrs: Record<string, string | number | boolean | null> = {};
      for (const [k, v] of Object.entries(e.attributes).slice(0, 30))
        attrs[k] = typeof v === "string" ? redact(v).slice(0, 200) : v;
      el.attributes = attrs;
    }
    if (e.kind === "LINK") el.safety = "NAVIGATION";
    out.push(el);
  }
  return out;
}

function labelled(
  items: Array<{ label: string; url?: string }>,
  max: number,
): LabelledLink[] {
  return items.slice(0, max).map((i) => {
    const l: LabelledLink = {
      label: redact(i.label).slice(0, 200) || "(unlabelled)",
    };
    if (i.url) {
      const url = canonicalUrl(i.url);
      if (url) l.url = url.slice(0, 2048);
    }
    return l;
  });
}

function dedupe(
  items: Array<{ url: string; reason: string }>,
): Array<{ url: string; reason: string }> {
  const seen = new Set<string>();
  return items.filter((i) => {
    const k = `${i.url}|${i.reason}`;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
}

function withTimeout<T>(promise: Promise<T>, ms: number): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error(`timed out after ${ms}ms`)), ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

function sha(text: string): string {
  return createHash("sha256").update(text).digest("hex");
}
