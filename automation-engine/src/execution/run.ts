import { lookup } from "node:dns/promises";
import { readdir, readFile, stat, writeFile } from "node:fs/promises";
import net from "node:net";
import path from "node:path";
import type {
  AuthProfileContext,
  BrowserCheck,
  ExecutionAttemptReport,
  ExecutionContext,
  ExecutionTestReport,
  WorkerEvent,
} from "@qai/contracts";
import {
  PermanentJobError,
  type HandlerResult,
  type JobContext,
  type JobHandler,
} from "@qai/worker-runtime";
import type { BrowserPool } from "../browser/pool.js";
import { establishSession } from "../discovery/auth.js";
import { redact } from "../discovery/redact.js";
import { ExecutionClient } from "./client.js";
import { RUN_CONFIG, renderRunConfig } from "./config.js";
import {
  DockerExecutor,
  LocalProcessExecutor,
  dockerReady,
  type Executor,
  type Workspace,
} from "./executor.js";
import {
  attemptStatus,
  balance,
  finalOutcome,
  select,
  testListLine,
  units,
  unlistable,
  waves,
  type AttemptStatus,
  type ListedTest,
  type Outcome,
} from "./plan.js";
import type { ProxyRule } from "./proxy.js";
import { MARKER } from "./reporter.js";
import {
  createWorkspace,
  removeWorkspace,
  writeSnapshot,
  writeSupportFiles,
} from "./workspace.js";

const MAX_STEP_EVENTS = 1_500;
const MAX_ARTIFACT_BYTES = 256 * 1024 * 1024;
const LIST_TIMEOUT_MS = 180_000;

export interface ExecutionDeps {
  pool: BrowserPool;
  /** Container image (QAI_EXECUTION_DOCKER_IMAGE). */
  image?: string;
  /** Grace period of a graceful cancel before running tests are killed. */
  cancelGraceMs?: number;
}

interface Attempt {
  retry: number;
  status: AttemptStatus;
  durationMs: number;
  startedAt: string;
  error?: { message: string; stack?: string; location?: string };
}

interface Tracked {
  test: ListedTest;
  attempts: Attempt[];
  started: boolean;
  outcome?: Outcome;
}

/** Sanitized error text: no ANSI, no workspace paths, secrets redacted (the backend redacts again). */
export function sanitize(text: string, ws?: Workspace): string {
  let out = text.replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, "");
  if (ws)
    out = out
      .split(ws.root)
      .join("<workspace>")
      .split(ws.root.replace(/\\/g, "/"))
      .join("<workspace>");
  out = out.split("/work/").join("<workspace>/");
  return redact(out);
}

/** Loopback, link-local, metadata, unspecified and multicast addresses are never reachable by tests. */
export function forbiddenAddress(address: string): boolean {
  if (net.isIPv4(address)) {
    const [a, b] = address.split(".").map(Number) as [number, number];
    return a === 127 || a === 0 || (a === 169 && b === 254) || a >= 224;
  }
  const v6 = address.toLowerCase();
  return (
    v6 === "::1" ||
    v6 === "::" ||
    v6.startsWith("fe80:") ||
    v6.startsWith("ff") ||
    v6.startsWith("::ffff:127.")
  );
}

class Events {
  private queue: WorkerEvent[] = [];
  private steps = 0;
  private timer: NodeJS.Timeout | undefined;
  constructor(
    private readonly ctx: JobContext,
    private readonly runId: string,
  ) {}

  add(
    eventType: string,
    severity: "INFO" | "WARN" | "ERROR",
    message: string,
    metadata?: Record<string, unknown>,
  ): void {
    if (eventType === "execution.step" && ++this.steps > MAX_STEP_EVENTS)
      return;
    this.queue.push({
      eventType,
      stage: "EXECUTION",
      severity,
      message: (message || eventType).slice(0, 2000),
      runId: this.runId,
      agentId: "executor",
      ...(metadata ? { metadata } : {}),
    });
    if (this.queue.length >= 50) void this.flush();
    else if (!this.timer)
      this.timer = setTimeout(() => void this.flush(), 1_000);
  }

  async flush(): Promise<void> {
    if (this.timer) clearTimeout(this.timer);
    this.timer = undefined;
    const batch = this.queue;
    this.queue = [];
    if (batch.length === 0) return;
    try {
      await this.ctx.backend.emitEvents(
        this.ctx.job.id,
        this.ctx.workerId,
        batch,
        this.ctx.correlationId,
      );
    } catch (err) {
      this.ctx.logger.warn(
        { err: String(err) },
        "execution events could not be sent",
      );
    }
  }
}

function artifactKind(name: string, contentType: string): string {
  if (name === "screenshot" || contentType.startsWith("image/"))
    return "SCREENSHOT";
  if (name === "video" || contentType.startsWith("video/")) return "VIDEO";
  if (name === "trace") return "TRACE";
  return "OTHER";
}

function safeName(s: string): string {
  const cleaned = s
    .replace(/[^A-Za-z0-9._@+-]/g, "_")
    .replace(/^[^A-Za-z0-9_]+/, "");
  return (cleaned || "file").slice(0, 100);
}

/** Origins -> proxy rules: each origin passes the backend's network policy and is pinned to one resolved address. */
async function proxyRules(
  c: ExecutionContext,
  client: ExecutionClient,
  events: Events,
): Promise<ProxyRule[]> {
  const rules: ProxyRule[] = [];
  for (const origin of c.origins) {
    const u = new URL(origin);
    const decision = await client.allowed(origin);
    if (!decision.allowed) {
      events.add(
        "execution.origin_blocked",
        "WARN",
        `${origin} is not allowed by the network policy: ${decision.reason ?? "denied"}`,
      );
      continue;
    }
    const host = u.hostname.replace(/^\[|\]$/g, "");
    const address = net.isIP(host) ? host : (await lookup(host)).address;
    if (forbiddenAddress(address)) {
      events.add(
        "execution.origin_blocked",
        "WARN",
        `${origin} resolves to a forbidden address`,
      );
      continue;
    }
    rules.push({
      origin: `${u.protocol}//${u.host}`.toLowerCase(),
      host: host.toLowerCase(),
      port: Number(u.port || (u.protocol === "https:" ? 443 : 80)),
      address,
    });
  }
  return rules;
}

/** Signs in once per role with its auth profile and writes auth/<role>.json; returns the roles that failed. */
async function prepareRoles(
  c: ExecutionContext,
  ctx: JobContext,
  deps: ExecutionDeps,
  client: ExecutionClient,
  ws: Workspace,
  events: Events,
): Promise<Map<string, string>> {
  const failed = new Map<string, string>();
  const allowed = new Set(c.origins.map((o) => o.toLowerCase()));
  for (const r of c.roles) {
    const profile = r.authProfile as AuthProfileContext | undefined;
    if (!profile) {
      failed.set(r.role, `no auth profile is assigned to role "${r.role}"`);
      continue;
    }
    try {
      const outcome = await establishSession(profile, {
        pool: deps.pool,
        client,
        engine: "CHROMIUM",
        device: "DESKTOP",
        startUrl: c.environment.baseUrl,
        guard: {
          startOrigin: new URL(c.environment.baseUrl).origin,
          allowOrigin: (url: string) =>
            Promise.resolve(allowed.has(new URL(url).origin.toLowerCase())),
          denyPatterns: c.environment.denyPaths ?? [],
          onBlocked: () => undefined,
        },
        signal: ctx.signal,
        emit: (type, severity, message) => {
          events.add(type, severity, sanitize(message));
          return Promise.resolve();
        },
      });
      if (!outcome.storageState) {
        failed.set(
          r.role,
          outcome.header
            ? "token profiles cannot be used by browser tests (no storage state)"
            : "the auth profile produced no session",
        );
        continue;
      }
      await writeFile(
        path.join(ws.auth, `${r.role.replace(/[^A-Za-z0-9_-]/g, "_")}.json`),
        JSON.stringify(outcome.storageState),
        "utf8",
      );
      events.add(
        "execution.role_ready",
        "INFO",
        `Signed in as role "${r.role}" with profile "${profile.name}"`,
      );
    } catch (err) {
      failed.set(
        r.role,
        sanitize(err instanceof Error ? err.message : String(err)).slice(
          0,
          300,
        ),
      );
    }
  }
  for (const [role, reason] of failed)
    events.add(
      "execution.role_failed",
      "WARN",
      `Tests of role "${role}" will not run: ${reason}`,
    );
  return failed;
}

export function executionRunHandler(deps: ExecutionDeps): JobHandler {
  return async (ctx): Promise<HandlerResult> => {
    const { job } = ctx;
    const projectId = job.projectId;
    if (!projectId)
      throw new PermanentJobError(
        "NO_PROJECT",
        "execution.run needs a project",
      );
    const client = new ExecutionClient(
      ctx.backend,
      job.id,
      projectId,
      ctx.workerId,
      ctx.correlationId,
    );
    const c = await client.context();
    const began = Date.now();
    const events = new Events(ctx, c.runId);
    const label = `Shard ${c.shard + 1}/${c.shards}`;
    let ws: Workspace | undefined;
    let executor: Executor | undefined;
    const heartbeat = setInterval(
      () => void client.heartbeat().catch(() => undefined),
      20_000,
    );
    try {
      events.add(
        "execution.shard_started",
        "INFO",
        `${label} started on worker ${ctx.workerId} (attempt ${c.attempt}, ${c.isolation.toLowerCase()} isolation)`,
      );
      ws = await createWorkspace(`${c.runId.slice(0, 8)}-s${c.shard}`);
      const files = await writeSnapshot(ws, await client.snapshot());
      await writeSupportFiles(ws);
      if (c.isolation === "CONTAINER") {
        const image =
          deps.image ?? "mcr.microsoft.com/playwright:v1.65.2-noble";
        const problem = await dockerReady(image);
        if (problem)
          throw new PermanentJobError("CONTAINER_UNAVAILABLE", problem);
        executor = new DockerExecutor(ws, {
          image,
          cpus: c.container?.cpus ?? 2,
          memoryMb: c.container?.memoryMb ?? 4096,
          label: `${c.runId}-s${c.shard}`,
        });
      } else executor = new LocalProcessExecutor(ws);
      const ex = executor;
      let blockedEgress = 0;
      const proxy = await ex.start(
        await proxyRules(c, client, events),
        (target, reason) => {
          if (++blockedEgress <= 20)
            events.add(
              "execution.egress_blocked",
              "WARN",
              `Blocked ${target.slice(0, 200)}: ${reason}`,
            );
        },
      );
      await writeFile(
        path.join(ws.repo, RUN_CONFIG),
        renderRunConfig({ targets: c.targets, config: c.config, proxy }),
        "utf8",
      );
      events.add(
        "execution.initialized",
        "INFO",
        `${label}: repository version ${c.publicationNumber} (${files} files) prepared in an isolated workspace`,
      );

      const failedRoles = await prepareRoles(c, ctx, deps, client, ws, events);

      // Browser preflight: every target is launched once where the tests will run.
      const env = (
        extra: Record<string, string> = {},
      ): Record<string, string> => ({
        NODE_PATH: ex.paths.nodeModules,
        QAI_NODE_MODULES: ex.paths.nodeModules,
        PLAYWRIGHT_TRANSFORM_CACHE_DIR: `${ex.paths.tmp}/pw-transform`,
        QAI_BASE_URL: c.environment.baseUrl,
        QAI_API_BASE_URL: c.environment.apiBaseUrl ?? c.environment.baseUrl,
        QAI_ENVIRONMENT: c.environment.name,
        QAI_AUTH_DIR: ex.paths.auth,
        ...(c.config.testDataProfile
          ? { QAI_TEST_DATA_PROFILE: c.config.testDataProfile }
          : {}),
        CI: "1",
        NO_COLOR: "1",
        FORCE_COLOR: "0",
        ...extra,
      });
      const browsers: BrowserCheck[] = [];
      const runnable = c.targets.filter(
        (t) => !ex.unsupportedEngines.has(t.engine),
      );
      for (const t of c.targets)
        if (ex.unsupportedEngines.has(t.engine))
          browsers.push({
            project: t.project,
            engine: t.engine,
            device: t.device,
            available: false,
            reason: `${t.engine.toLowerCase()} is not available in container isolation`,
          });
      if (runnable.length > 0) {
        await ex.run({
          args: [`${ex.paths.qai}/preflight.mjs`],
          env: env({ QAI_TARGETS: JSON.stringify(runnable) }),
          timeoutMs: 240_000,
          stop: ctx.signal,
          graceMs: 0,
          onLine: (line) => {
            if (!line.startsWith(MARKER)) return;
            const b = JSON.parse(line.slice(MARKER.length)) as BrowserCheck & {
              t: string;
            };
            const { t: _t, ...check } = b;
            browsers.push(check);
          },
        });
      }
      for (const b of browsers)
        events.add(
          b.available
            ? "execution.browser_ready"
            : "execution.browser_unavailable",
          b.available ? "INFO" : "WARN",
          b.available
            ? `${b.project}: ${b.engine.toLowerCase()} ${b.version ?? ""} launched${b.engine === "WEBKIT" ? " (Playwright WebKit, not Safari)" : ""}`
            : `${b.project}: unavailable — ${b.reason ?? "launch failed"}`,
        );
      const available = new Set(
        browsers.filter((b) => b.available).map((b) => b.project),
      );
      ctx.signal.throwIfAborted();

      // Inventory: Playwright discovery of the selected files on every target.
      const listed: ListedTest[] = [];
      const listErrors: string[] = [];
      const listRes = await ex.run({
        args: [
          `${ex.paths.nodeModules}/@playwright/test/cli.js`,
          "test",
          "--list",
          "-c",
          RUN_CONFIG,
          "--reporter=../qai/reporter.mjs",
          ...c.files,
        ],
        env: env(),
        timeoutMs: LIST_TIMEOUT_MS,
        stop: ctx.signal,
        graceMs: 0,
        onLine: (line) => {
          if (!line.startsWith(MARKER)) return;
          const e = JSON.parse(line.slice(MARKER.length)) as Record<
            string,
            unknown
          >;
          if (e["t"] === "test") listed.push(e as unknown as ListedTest);
          if (e["t"] === "error")
            listErrors.push(
              String(
                (e["error"] as { message?: string } | undefined)?.message ??
                  "error",
              ),
            );
        },
      });
      if (listed.length === 0)
        throw new PermanentJobError(
          "DISCOVERY_FAILED",
          sanitize(
            `Playwright found no tests (exit ${listRes.code ?? "killed"}): ${listErrors.join("; ") || listRes.stderr}`,
            ws,
          ).slice(0, 1500),
        );
      const sel = select(listed, {
        grep: c.grep,
        excludeGrep: c.excludeGrep ?? [],
        serialGrep: c.serialGrep,
        rerunKeys: c.rerunKeys ?? [],
      });
      const roleOfCase = new Map<string, string>();
      for (const r of c.roles)
        for (const id of r.caseIds) roleOfCase.set(id.toLowerCase(), r.role);
      const notRun: { test: ListedTest; reason: string }[] = [];
      const runnableTest = (t: ListedTest): boolean => {
        if (!available.has(t.project)) {
          notRun.push({
            test: t,
            reason: `browser ${t.project} is unavailable`,
          });
          return false;
        }
        const role = t.caseId
          ? roleOfCase.get(t.caseId.toLowerCase())
          : undefined;
        if (role && failedRoles.has(role)) {
          notRun.push({
            test: t,
            reason: `role ${role}: ${failedRoles.get(role)}`,
          });
          return false;
        }
        if (unlistable(t)) {
          notRun.push({
            test: t,
            reason: "the test title cannot be addressed (contains ' › ')",
          });
          return false;
        }
        return true;
      };
      const mineUnits = balance(
        units(sel.parallel, c.durations),
        c.shards,
        c.shard,
      );
      const parallel = mineUnits.flatMap((u) => u.tests).filter(runnableTest);
      const serial = c.shard === 0 ? sel.serial.filter(runnableTest) : [];
      if (c.shard === 0)
        for (const t of sel.blocked)
          notRun.push({
            test: t,
            reason:
              "blocked: create/update/delete scenario not approved for this run",
          });
      const inv = (t: ListedTest, serialTest = false) => ({
        testKey: t.key,
        path: t.path,
        title: t.titlePath.join(" › ").slice(0, 1000),
        project: t.project,
        line: t.line,
        ...(t.caseId && /^[0-9a-f-]{36}$/i.test(t.caseId)
          ? { caseId: t.caseId.toLowerCase() }
          : {}),
        ...(serialTest ? { serial: true } : {}),
      });
      await client.inventory({
        tests: [
          ...parallel.map((t) => inv(t)),
          ...serial.map((t) => inv(t, true)),
        ],
        browsers,
        notRun: notRun.map((n) => ({
          test: inv(n.test),
          reason: n.reason.slice(0, 500),
        })),
        blocked: listErrors
          .slice(0, 5)
          .map((e) => sanitize(e, ws).slice(0, 500)),
      });
      events.add(
        "execution.inventory",
        "INFO",
        `${label}: ${parallel.length + serial.length} test(s) to run (${serial.length} serial), ${notRun.length} not run`,
        {
          tests: parallel.length + serial.length,
          serial: serial.length,
          notRun: notRun.length,
        },
      );

      // Waves of whole files; cancellation and the failure limit are checked between waves.
      const tracked = new Map<string, Tracked>();
      for (const t of [...parallel, ...serial])
        tracked.set(t.key, { test: t, attempts: [], started: false });
      const pending: ExecutionTestReport[] = [];
      let failures = 0;
      let stoppedEarly = false;
      const maxFailures =
        c.config.failureBehavior === "STOP_AFTER_FAILURES"
          ? (c.config.maxFailures ?? 1)
          : undefined;
      const flush = async (): Promise<void> => {
        const batch = pending.splice(0);
        if (batch.length) await client.results(batch);
      };
      const report = (tr: Tracked): void => {
        pending.push({
          test: inv(tr.test),
          outcome: tr.outcome ?? "NOT_RUN",
          attempts: tr.attempts.map((a): ExecutionAttemptReport => ({
            retry: a.retry,
            status: a.status,
            durationMs: a.durationMs,
            startedAt: a.startedAt,
            ...(a.error ? { error: a.error } : {}),
          })),
        });
      };
      const uploads: Promise<unknown>[] = [];
      const upload = (
        key: string,
        retry: number,
        a: { name: string; contentType: string; path: string },
      ): void => {
        const rel = a.path.startsWith(ex.paths.out)
          ? a.path.slice(ex.paths.out.length)
          : undefined;
        if (rel === undefined) return;
        const host = path.join(ws!.out, ...rel.split(/[\\/]/).filter(Boolean));
        if (!host.startsWith(ws!.out + path.sep)) return;
        uploads.push(
          (async () => {
            const s = await stat(host);
            if (!s.isFile() || s.size > MAX_ARTIFACT_BYTES) return;
            await client.upload({
              kind: artifactKind(a.name, a.contentType),
              name: `${key.slice(0, 12)}/r${retry}/${safeName(path.basename(host))}`,
              contentType: a.contentType,
              bytes: await readFile(host),
              testKey: key,
              retry,
            });
          })().catch((err: unknown) =>
            events.add(
              "execution.artifact_failed",
              "WARN",
              `An artifact could not be stored: ${sanitize(String(err)).slice(0, 200)}`,
            ),
          ),
        );
      };
      const onLine = (line: string): void => {
        if (!line.startsWith(MARKER)) return;
        const e = JSON.parse(line.slice(MARKER.length)) as Record<
          string,
          unknown
        >;
        const tr =
          typeof e["key"] === "string" ? tracked.get(e["key"]) : undefined;
        if (e["t"] === "start" && tr) {
          tr.started = true;
          events.add(
            "execution.test_started",
            "INFO",
            `${e["retry"] ? `Retry ${String(e["retry"])}: ` : ""}[${tr.test.project}] ${tr.test.titlePath.at(-1) ?? ""}`,
            { testKey: tr.test.key },
          );
        } else if (e["t"] === "step" && tr) {
          const err =
            typeof e["error"] === "string"
              ? ` — ${sanitize(e["error"], ws)}`
              : "";
          events.add(
            "execution.step",
            err ? "WARN" : "INFO",
            `${e["category"] === "assertion" ? "Assert" : "Step"}: ${String(e["title"])} (${String(e["durationMs"])} ms)${err}`,
            { testKey: tr.test.key },
          );
        } else if (e["t"] === "end" && tr) {
          const retry = Number(e["retry"]);
          const status = attemptStatus(String(e["status"]));
          const err = e["error"] as
            { message?: string; stack?: string; location?: string } | undefined;
          tr.attempts.push({
            retry,
            status,
            durationMs: Number(e["durationMs"]) || 0,
            startedAt: String(e["startedAt"]),
            ...(err
              ? {
                  error: {
                    message: sanitize(err.message ?? "Error", ws).slice(
                      0,
                      4000,
                    ),
                    ...(err.stack
                      ? { stack: sanitize(err.stack, ws).slice(0, 8000) }
                      : {}),
                    ...(err.location
                      ? { location: err.location.slice(0, 400) }
                      : {}),
                  },
                }
              : {}),
          });
          for (const a of (e["attachments"] as
            | { name: string; contentType: string; path: string }[]
            | undefined) ?? [])
            upload(tr.test.key, retry, a);
          if (e["final"] === true) {
            tr.outcome = finalOutcome(
              e["verdict"] as "expected" | "unexpected" | "flaky" | "skipped",
              status,
            );
            if (
              tr.outcome === "FAILED" ||
              tr.outcome === "TIMED_OUT" ||
              tr.outcome === "INTERRUPTED"
            )
              failures++;
            const sev =
              tr.outcome === "PASSED" || tr.outcome === "SKIPPED"
                ? "INFO"
                : tr.outcome === "FLAKY"
                  ? "WARN"
                  : "ERROR";
            const msg =
              err && sev === "ERROR"
                ? ` — ${sanitize(err.message ?? "", ws)
                    .split("\n")[0]!
                    .slice(0, 300)}`
                : "";
            events.add(
              "execution.test_finished",
              sev,
              `${tr.outcome}: [${tr.test.project}] ${tr.test.titlePath.at(-1) ?? ""} (${tr.attempts.length} attempt(s))${msg}`,
              {
                testKey: tr.test.key,
                outcome: tr.outcome,
                attempts: tr.attempts.length,
              },
            );
            report(tr);
          } else {
            events.add(
              "execution.test_retry",
              "WARN",
              `[${tr.test.project}] ${tr.test.titlePath.at(-1) ?? ""} failed attempt ${retry + 1} (${status.toLowerCase()}); retrying`,
              { testKey: tr.test.key },
            );
          }
        } else if (e["t"] === "error") {
          events.add(
            "execution.error",
            "ERROR",
            sanitize(
              String(
                (e["error"] as { message?: string } | undefined)?.message ??
                  "error",
              ),
              ws,
            ).slice(0, 1000),
          );
        }
      };

      const deadline = c.deadline
        ? Date.parse(c.deadline)
        : began + 60 * 60_000;
      const workers = Math.max(1, c.config.workers ?? 1);
      const plan = [
        ...waves(units(parallel, c.durations), workers * 3).map((w) => ({
          units: w,
          serial: false,
        })),
        ...waves(units(serial, c.durations), 1_000).map((w) => ({
          units: w,
          serial: true,
        })),
      ];
      const blobs: string[] = [];
      for (let i = 0; i < plan.length; i++) {
        if (ctx.signal.aborted) break;
        if (maxFailures !== undefined && failures >= maxFailures) {
          stoppedEarly = true;
          events.add(
            "execution.stopped",
            "WARN",
            `${label}: stopped after ${failures} failure(s) (failure limit ${maxFailures})`,
          );
          break;
        }
        const w = plan[i]!;
        const listFile = path.join(ws.qai, `wave-${i}.txt`);
        await writeFile(
          listFile,
          w.units
            .flatMap((u) => u.tests)
            .map(testListLine)
            .join("\n") + "\n",
          "utf8",
        );
        const blobName = `s${c.shard}-a${c.attempt}-w${i}`;
        const stop = new AbortController();
        const req = {
          args: [
            `${ex.paths.nodeModules}/@playwright/test/cli.js`,
            "test",
            "-c",
            RUN_CONFIG,
            "--test-list",
            `../qai/wave-${i}.txt`,
            ...(w.serial ? ["--workers=1"] : []),
            ...(maxFailures !== undefined
              ? [`--max-failures=${Math.max(1, maxFailures - failures)}`]
              : []),
          ],
          env: env({ QAI_WAVE_DIR: `../out/w${i}`, QAI_BLOB_NAME: blobName }),
          timeoutMs: Math.max(30_000, deadline - Date.now()),
          stop: stop.signal,
          graceMs: deps.cancelGraceMs ?? 30_000,
          onLine,
        };
        const onAbort = (): void => {
          req.graceMs =
            ctx.signal.reason === "cancel" ? (deps.cancelGraceMs ?? 30_000) : 0;
          if (ctx.signal.reason === "cancel")
            events.add(
              "execution.cancelling",
              "WARN",
              `${label}: no new tests are scheduled; running tests get ${Math.round(req.graceMs / 1000)} s to finish`,
            );
          stop.abort();
        };
        ctx.signal.addEventListener("abort", onAbort, { once: true });
        if (w.serial)
          events.add(
            "execution.serial_phase",
            "INFO",
            `${label}: ${w.units.reduce((n, u) => n + u.tests.length, 0)} serial test(s) run with one worker`,
          );
        const res = await ex.run(req);
        ctx.signal.removeEventListener("abort", onAbort);
        if (res.timedOut)
          events.add(
            "execution.timeout",
            "ERROR",
            `${label}: the run timeout was reached; running tests were stopped`,
          );
        await Promise.allSettled(uploads.splice(0));
        await flush();
        const blobDir = path.join(ws.out, `w${i}`, "blob");
        for (const f of await readdir(blobDir).catch(() => [] as string[]))
          if (f.endsWith(".zip")) blobs.push(path.join(blobDir, f));
        ctx.reportProgress({ wave: i + 1, waves: plan.length, failures });
        if (res.timedOut) break;
      }

      // Tests that never finished: interrupted when started, otherwise not run.
      for (const tr of tracked.values())
        if (!tr.outcome) {
          tr.outcome = tr.started ? "INTERRUPTED" : "NOT_RUN";
          report(tr);
        }
      await flush();
      for (const b of blobs)
        await client
          .upload({
            kind: "BLOB",
            name: `blobs/${safeName(path.basename(b))}`,
            contentType: "application/zip",
            bytes: await readFile(b),
          })
          .catch((err: unknown) =>
            events.add(
              "execution.artifact_failed",
              "WARN",
              `Blob report not stored: ${sanitize(String(err)).slice(0, 200)}`,
            ),
          );
      const cancelled = ctx.signal.aborted && ctx.signal.reason === "cancel";
      const counts: Record<string, number> = {};
      for (const tr of tracked.values())
        counts[tr.outcome!] = (counts[tr.outcome!] ?? 0) + 1;
      events.add(
        "execution.shard_finished",
        "INFO",
        `${label} ${cancelled ? "cancelled" : "finished"}: ${
          Object.entries(counts)
            .map(([k, v]) => `${v} ${k.toLowerCase().replace("_", " ")}`)
            .join(", ") || "no tests"
        }`,
        { counts },
      );
      await events.flush();
      if (ctx.signal.aborted && ctx.signal.reason !== "cancel")
        ctx.signal.throwIfAborted();
      await client.finish({
        status: cancelled ? "CANCELLED" : "COMPLETED",
        durationMs: Date.now() - began,
        stoppedEarly,
      });
      return { result: { tests: tracked.size, counts, stoppedEarly } };
    } catch (err) {
      const reason = ctx.signal.aborted ? ctx.signal.reason : undefined;
      if (reason !== "lease-lost" && reason !== "shutdown") {
        const permanent = err instanceof PermanentJobError;
        events.add(
          "execution.shard_failed",
          "ERROR",
          `${label} failed: ${sanitize(err instanceof Error ? err.message : String(err), ws).slice(0, 1000)}`,
        );
        if (permanent)
          await client
            .finish({
              status: "FAILED",
              durationMs: Date.now() - began,
              error: sanitize(err.message, ws).slice(0, 1000),
            })
            .catch(() => undefined);
      }
      await events.flush();
      throw err;
    } finally {
      clearInterval(heartbeat);
      await executor?.dispose().catch(() => undefined);
      if (ws) await removeWorkspace(ws).catch(() => undefined);
    }
  };
}

