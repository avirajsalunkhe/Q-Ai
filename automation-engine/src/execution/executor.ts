import { execFile, spawn, type ChildProcess } from "node:child_process";
import { existsSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import os from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";
import { randomBytes } from "node:crypto";
import type { ProxyRule } from "./proxy.js";

const require = createRequire(import.meta.url);
const PLAYWRIGHT_DIR = path.dirname(
  require.resolve("@playwright/test/package.json"),
);
/** node_modules holding @playwright/test: the generated repository's only dependency. */
export const NODE_MODULES = path.dirname(path.dirname(PLAYWRIGHT_DIR));

/** Host folders of one shard's workspace. */
export interface Workspace {
  root: string;
  /** The repository snapshot (read-only for tests). */
  repo: string;
  /** Reporter, proxy, test lists (read-only for tests). */
  qai: string;
  /** Storage states per role (read-only for tests). */
  auth: string;
  /** Results, attachments and blob reports (the only folder tests write to). */
  out: string;
  tmp: string;
}

/** The same folders as the test process sees them. */
export interface ExecPaths {
  repo: string;
  qai: string;
  auth: string;
  out: string;
  tmp: string;
  nodeModules: string;
}

export interface ExecRequest {
  /** Script (an ExecPaths path) and arguments for node. */
  args: string[];
  env: Record<string, string>;
  timeoutMs: number;
  /** Aborted = stop: the process gets graceMs to finish its current tests, then is killed. */
  stop?: AbortSignal;
  graceMs?: number;
  onLine(line: string): void;
}

export interface ExecResult {
  code: number | null;
  timedOut: boolean;
  killed: boolean;
  stderr: string;
}

/** Where generated tests run. A remote browser or device grid provider would implement the same contract. */
export interface Executor {
  readonly kind: "PROCESS" | "CONTAINER";
  readonly paths: ExecPaths;
  /** Engines this executor can never provide (reported as unavailable, never silently substituted). */
  readonly unsupportedEngines: ReadonlySet<string>;
  /** Starts the egress proxy (and, for containers, the isolated network); returns the proxy URL for browsers. */
  start(
    rules: ProxyRule[],
    onBlocked: (target: string, reason: string) => void,
  ): Promise<string>;
  run(req: ExecRequest): Promise<ExecResult>;
  dispose(): Promise<void>;
}

/** Reserved for real-device and remote-browser grids (not implemented; selecting one fails the shard clearly). */
export interface RemoteBrowserProvider {
  readonly name: string;
  supports(engine: string, device: string): boolean;
  /** A Playwright `connectOptions` for the target (wsEndpoint + headers), resolved per run. */
  connectOptions(
    engine: string,
    device: string,
  ): Promise<{ wsEndpoint: string; headers?: Record<string, string> }>;
}

const MAX_STDERR = 64_000;

/** JSON of a log line, or undefined when the line is not JSON. */
function parseJson(line: string): unknown {
  if (!line.startsWith("{")) return undefined;
  try {
    return JSON.parse(line) as unknown;
  } catch {
    return undefined;
  }
}

/** Reads lines from a stream; partial lines are buffered (a reporter line can be long). */
function lines(
  stream: NodeJS.ReadableStream,
  onLine: (l: string) => void,
): void {
  let buf = "";
  stream.setEncoding("utf8");
  stream.on("data", (chunk: string) => {
    buf += chunk;
    let i: number;
    while ((i = buf.indexOf("\n")) >= 0) {
      const line = buf.slice(0, i).replace(/\r$/, "");
      buf = buf.slice(i + 1);
      onLine(line);
    }
    if (buf.length > 8_000_000) buf = "";
  });
  stream.on("end", () => {
    if (buf) onLine(buf);
  });
}

function waitFor(
  child: ChildProcess,
  req: ExecRequest,
  kill: () => void,
): Promise<ExecResult> {
  return new Promise((resolve, reject) => {
    let stderr = "";
    let timedOut = false;
    let killed = false;
    let graceTimer: NodeJS.Timeout | undefined;
    if (child.stdout) lines(child.stdout, req.onLine);
    child.stderr?.setEncoding("utf8");
    child.stderr?.on("data", (c: string) => {
      if (stderr.length < MAX_STDERR) stderr += c;
    });
    const hard = (): void => {
      killed = true;
      kill();
    };
    const timer = setTimeout(() => {
      timedOut = true;
      hard();
    }, req.timeoutMs);
    const onStop = (): void => {
      graceTimer = setTimeout(hard, req.graceMs ?? 30_000);
    };
    if (req.stop?.aborted) onStop();
    else req.stop?.addEventListener("abort", onStop, { once: true });
    child.on("error", (e) => {
      clearTimeout(timer);
      if (graceTimer) clearTimeout(graceTimer);
      reject(e);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      if (graceTimer) clearTimeout(graceTimer);
      req.stop?.removeEventListener("abort", onStop);
      resolve({ code, timedOut, killed, stderr });
    });
  });
}

/** Kills a process and all its descendants (browsers included). */
function killTree(child: ChildProcess): void {
  if (child.pid === undefined || child.exitCode !== null) return;
  if (process.platform === "win32") {
    execFile(
      "taskkill",
      ["/pid", String(child.pid), "/T", "/F"],
      { windowsHide: true },
      () => undefined,
    );
  } else {
    try {
      process.kill(-child.pid, "SIGKILL");
    } catch {
      child.kill("SIGKILL");
    }
  }
}

/** Default Playwright browser cache of this machine (or PLAYWRIGHT_BROWSERS_PATH). */
export function browsersPath(): string {
  const set = process.env["PLAYWRIGHT_BROWSERS_PATH"];
  if (set && set !== "0") return set;
  if (process.platform === "win32")
    return path.join(
      process.env["LOCALAPPDATA"] ?? os.homedir(),
      "ms-playwright",
    );
  if (process.platform === "darwin")
    return path.join(os.homedir(), "Library", "Caches", "ms-playwright");
  return path.join(os.homedir(), ".cache", "ms-playwright");
}

/** Install folders of branded Chrome/Edge (read access for the channel lookup). */
function channelDirs(): string[] {
  const out: string[] = [];
  if (process.platform === "win32") {
    for (const base of [
      process.env["ProgramFiles"],
      process.env["ProgramFiles(x86)"],
      process.env["LOCALAPPDATA"],
    ]) {
      if (!base) continue;
      out.push(
        path.join(base, "Google", "Chrome"),
        path.join(base, "Microsoft", "Edge"),
      );
    }
  } else if (process.platform === "darwin") {
    out.push(
      "/Applications/Google Chrome.app",
      "/Applications/Microsoft Edge.app",
    );
  } else {
    out.push("/opt/google/chrome", "/opt/microsoft/msedge");
  }
  return out.filter((d) => existsSync(d));
}

const PASS_ENV = [
  "SystemRoot",
  "windir",
  "ProgramFiles",
  "ProgramFiles(x86)",
  "LOCALAPPDATA",
  "DISPLAY",
  "WAYLAND_DISPLAY",
  "XDG_RUNTIME_DIR",
];

/** Environment marker that arms the parent watch in the process the executor starts (not in its descendants). */
export const PARENT_WATCH_ENV = "QAI_PARENT_WATCH";

/**
 * Preloaded into every process-mode child. Its stdin is a pipe held by the automation worker; EOF means the worker is
 * gone (crash, SIGKILL), so the child ends its own process group: the test runner and its test workers. Their
 * browsers exit when their pipe to the test worker closes. Without this, a runner started detached on POSIX outlives
 * a killed worker and keeps testing the target while the job is retried elsewhere. The marker is removed before
 * Playwright forks test workers, so they load this module as a no-op.
 */
const PARENT_WATCH = `if (process.env.${PARENT_WATCH_ENV} === "1") {
  delete process.env.${PARENT_WATCH_ENV};
  const stop = () => {
    if (process.platform !== "win32") {
      try {
        process.kill(-process.pid, "SIGKILL");
      } catch (error) {
        process.stderr.write("qai parent watch: process group kill failed: " + error + "\\n");
      }
    }
    process.exit(137);
  };
  process.stdin.on("end", stop);
  process.stdin.on("error", stop);
  process.stdin.resume();
  if (typeof process.stdin.unref === "function") process.stdin.unref();
}
`;

/**
 * Runs tests as a local child process: no inherited environment (no service token, no secrets), the Node
 * permission model confines file access to the workspace (writes to out/ and tmp/ only), a hard timeout, and the
 * whole process tree is killed on stop. Child processes must stay allowed (browsers), so this is defence in depth,
 * not a sandbox: CPU/memory limits, non-root and network isolation need the container executor.
 */
export class LocalProcessExecutor implements Executor {
  readonly kind = "PROCESS" as const;
  readonly paths: ExecPaths;
  readonly unsupportedEngines = new Set<string>();
  private proxy: { close(): Promise<void> } | undefined;
  private proxyUrl: string | undefined;

  /**
   * @param confine Node permission model on (default). Off only for trusted tooling that runs no test code
   * (merging reports reads the shards' recorded paths).
   */
  constructor(
    private readonly ws: Workspace,
    private readonly confine = true,
  ) {
    this.paths = { ...ws, nodeModules: NODE_MODULES };
  }

  async start(
    rules: ProxyRule[],
    onBlocked: (t: string, r: string) => void,
  ): Promise<string> {
    const { EgressProxy } = await import("./proxy.js");
    const proxy = new EgressProxy(rules, (b) => onBlocked(b.target, b.reason));
    const port = await proxy.listen("127.0.0.1", 0);
    this.proxy = proxy;
    this.proxyUrl = `http://127.0.0.1:${port}`;
    return this.proxyUrl;
  }

  run(req: ExecRequest): Promise<ExecResult> {
    const env: Record<string, string> = {};
    for (const k of PASS_ENV) {
      const v = process.env[k];
      if (v) env[k] = v;
    }
    Object.assign(env, {
      TEMP: this.ws.tmp,
      TMP: this.ws.tmp,
      TMPDIR: this.ws.tmp,
      HOME: this.ws.tmp,
      PLAYWRIGHT_BROWSERS_PATH: browsersPath(),
      ...proxyEnv(this.proxyUrl),
      ...req.env,
      [PARENT_WATCH_ENV]: "1",
    });
    const watch = path.join(this.ws.qai, "parent-watch.mjs");
    if (!existsSync(watch)) writeFileSync(watch, PARENT_WATCH, "utf8");
    const permission = [
      "--permission",
      `--allow-fs-read=${this.ws.root}`,
      `--allow-fs-read=${NODE_MODULES}`,
      `--allow-fs-read=${browsersPath()}`,
      ...channelDirs().map((d) => `--allow-fs-read=${d}`),
      `--allow-fs-write=${this.ws.out}`,
      `--allow-fs-write=${this.ws.tmp}`,
      "--allow-child-process",
      // API tests (Playwright's request fixture) need sockets; their traffic goes through the egress proxy.
      // The permission model cannot limit sockets per host, so process mode stays defence in depth (see docs).
      "--allow-net",
    ];
    const args = [
      ...(this.confine ? permission : []),
      "--no-warnings",
      "--import",
      pathToFileURL(watch).href,
      ...req.args,
    ];
    // stdin stays open and unwritten for the child's lifetime: it closes only when this worker process ends.
    const child = spawn(process.execPath, args, {
      cwd: this.ws.repo,
      env,
      stdio: ["pipe", "pipe", "pipe"],
      windowsHide: true,
      detached: process.platform !== "win32",
    });
    return waitFor(child, req, () => killTree(child));
  }

  async dispose(): Promise<void> {
    await this.proxy?.close();
    this.proxy = undefined;
    this.proxyUrl = undefined;
  }
}

/**
 * Routes the test runner's own HTTP (Playwright's request fixture already uses the configured proxy; raw fetch and
 * http calls in test code follow these variables on Node >= 24) through the egress proxy.
 */
function proxyEnv(proxy: string | undefined): Record<string, string> {
  if (!proxy) return {};
  return {
    NODE_USE_ENV_PROXY: "1",
    HTTP_PROXY: proxy,
    HTTPS_PROXY: proxy,
    NO_PROXY: "",
  };
}

export interface ContainerOptions {
  image: string;
  cpus: number;
  memoryMb: number;
  /** Labels every container and network (run id, shard) for cleanup. */
  label: string;
}

function docker(args: string[], timeoutMs = 120_000): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile(
      "docker",
      args,
      { timeout: timeoutMs, windowsHide: true, maxBuffer: 4_000_000 },
      (err, stdout, stderr) => {
        if (err)
          reject(
            new Error(
              `docker ${args[0]} failed: ${(stderr || err.message).trim().slice(0, 500)}`,
            ),
          );
        else resolve(stdout.trim());
      },
    );
  });
}

/** Docker is installed, the daemon answers and the image is present (never pulled implicitly). */
export async function dockerReady(image: string): Promise<string | undefined> {
  try {
    await docker(["version", "--format", "{{.Server.Version}}"], 20_000);
  } catch {
    return "Docker is not available on this worker";
  }
  try {
    await docker(["image", "inspect", "--format", "{{.Id}}", image], 20_000);
  } catch {
    return `The execution image ${image} is not present on this worker (pull it first)`;
  }
  return undefined;
}

const HARDENING = [
  "--user",
  "pwuser",
  "--read-only",
  "--cap-drop",
  "ALL",
  "--security-opt",
  "no-new-privileges",
];

/**
 * Runs tests in an ephemeral container: non-root (pwuser), read-only root file system, no capabilities, CPU, memory
 * and process limits, the snapshot, reporter and storage states mounted read-only, only out/ writable, and an
 * internal network whose only way out is the egress proxy sidecar. The Docker socket and the host file system are
 * never mounted. Branded Chrome/Edge are not in the image, so those targets are unavailable here.
 */
export class DockerExecutor implements Executor {
  readonly kind = "CONTAINER" as const;
  readonly paths: ExecPaths = {
    repo: "/work/repo",
    qai: "/work/qai",
    auth: "/work/auth",
    out: "/work/out",
    tmp: "/tmp",
    nodeModules: "/qai/node_modules",
  };
  readonly unsupportedEngines = new Set(["CHROME", "EDGE"]);
  private readonly name: string;
  private network: string | undefined;
  private proxyName: string | undefined;
  private proxyLogs: ChildProcess | undefined;

  constructor(
    private readonly ws: Workspace,
    private readonly opts: ContainerOptions,
  ) {
    this.name = `qai-exec-${randomBytes(5).toString("hex")}`;
  }

  async start(
    rules: ProxyRule[],
    onBlocked: (t: string, r: string) => void,
  ): Promise<string> {
    const labels = [
      "--label",
      "qai.execution=1",
      "--label",
      `qai.run=${this.opts.label}`,
    ];
    await this.removeStale();
    this.network = this.name;
    await docker(["network", "create", "--internal", ...labels, this.network]);
    this.proxyName = `${this.name}-proxy`;
    await docker([
      "run",
      "-d",
      "--name",
      this.proxyName,
      ...labels,
      ...HARDENING,
      "--memory",
      "256m",
      "--cpus",
      "0.5",
      "--pids-limit",
      "64",
      "-e",
      "QAI_PROXY_MAIN=1",
      "-e",
      `QAI_PROXY_RULES=${JSON.stringify(rules)}`,
      "-v",
      `${this.ws.qai}:/work/qai:ro`,
      this.opts.image,
      "node",
      "/work/qai/proxy.mjs",
    ]);
    await docker(["network", "connect", this.network, this.proxyName]);
    this.proxyLogs = spawn("docker", ["logs", "-f", this.proxyName], {
      stdio: ["ignore", "pipe", "ignore"],
      windowsHide: true,
    });
    if (this.proxyLogs.stdout)
      lines(this.proxyLogs.stdout, (l) => {
        const m = parseJson(l) as
          { blocked?: { target: string; reason: string } } | undefined;
        if (m?.blocked) onBlocked(m.blocked.target, m.blocked.reason);
      });
    return `http://${this.proxyName}:3128`;
  }

  run(req: ExecRequest): Promise<ExecResult> {
    const container = `${this.name}-${randomBytes(3).toString("hex")}`;
    const env: string[] = [];
    const all: Record<string, string> = {
      HOME: "/tmp",
      TMPDIR: "/tmp",
      CI: "1",
      ...proxyEnv(this.proxyName ? `http://${this.proxyName}:3128` : undefined),
      ...req.env,
    };
    for (const [k, v] of Object.entries(all)) env.push("-e", `${k}=${v}`);
    const args = [
      "run",
      "--rm",
      "--name",
      container,
      "--label",
      "qai.execution=1",
      "--label",
      `qai.run=${this.opts.label}`,
      "--network",
      this.network ?? "none",
      ...HARDENING,
      "--tmpfs",
      "/tmp:rw,size=1024m",
      "--shm-size",
      "512m",
      "--cpus",
      String(this.opts.cpus),
      "--memory",
      `${this.opts.memoryMb}m`,
      "--pids-limit",
      "1024",
      "-v",
      `${this.ws.repo}:/work/repo:ro`,
      "-v",
      `${this.ws.qai}:/work/qai:ro`,
      "-v",
      `${this.ws.auth}:/work/auth:ro`,
      "-v",
      `${this.ws.out}:/work/out`,
      "-v",
      `${NODE_MODULES}:/qai/node_modules:ro`,
      "-w",
      "/work/repo",
      ...env,
      this.opts.image,
      "node",
      ...req.args,
    ];
    const child = spawn("docker", args, {
      stdio: ["ignore", "pipe", "pipe"],
      windowsHide: true,
    });
    return waitFor(child, req, () => {
      execFile(
        "docker",
        ["kill", container],
        { windowsHide: true },
        () => undefined,
      );
      killTree(child);
    });
  }

  async dispose(): Promise<void> {
    this.proxyLogs?.kill();
    if (this.proxyName)
      await docker(["rm", "-f", this.proxyName]).catch(() => undefined);
    if (this.network)
      await docker(["network", "rm", this.network]).catch(() => undefined);
    this.proxyName = undefined;
    this.network = undefined;
  }

  /** Containers and networks left by an earlier attempt of the same shard (worker crash). */
  private async removeStale(): Promise<void> {
    const filter = ["--filter", `label=qai.run=${this.opts.label}`];
    const ids = await docker(["ps", "-aq", ...filter]).catch(() => "");
    if (ids)
      await docker(["rm", "-f", ...ids.split(/\s+/)]).catch(() => undefined);
    const nets = await docker(["network", "ls", "-q", ...filter]).catch(
      () => "",
    );
    if (nets)
      await docker(["network", "rm", ...nets.split(/\s+/)]).catch(
        () => undefined,
      );
  }
}
