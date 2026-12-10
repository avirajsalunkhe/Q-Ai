import {
  chromium,
  devices,
  firefox,
  webkit,
  type Browser,
  type BrowserContext,
  type BrowserContextOptions,
  type BrowserType,
  type LaunchOptions,
} from "playwright";

export type EngineName = "CHROMIUM" | "FIREFOX" | "WEBKIT" | "CHROME" | "EDGE";
export type DeviceName = "DESKTOP" | "MOBILE" | "TABLET";

export interface BrowserPoolOptions {
  /** Browser contexts open at once across all jobs of this worker. */
  maxContexts: number;
  /** Visible (headed) browsers need a desktop session; off by default (containers, servers). */
  allowHeaded: boolean;
  /** A shared browser process without contexts is closed after this idle time. */
  idleCloseMs: number;
  navigationTimeoutMs: number;
  actionTimeoutMs: number;
}

export function browserPoolOptionsFromEnv(
  env: NodeJS.ProcessEnv = process.env,
): BrowserPoolOptions {
  const int = (
    name: string,
    dflt: number,
    min: number,
    max: number,
  ): number => {
    const v = Number(env[name]);
    return Number.isInteger(v) ? Math.min(max, Math.max(min, v)) : dflt;
  };
  return {
    maxContexts: int("QAI_BROWSER_MAX_CONTEXTS", 4, 1, 32),
    allowHeaded:
      (env["QAI_BROWSER_ALLOW_HEADED"] ?? "").toLowerCase() === "true",
    idleCloseMs: int("QAI_BROWSER_IDLE_CLOSE_MS", 60_000, 1_000, 3_600_000),
    navigationTimeoutMs: int(
      "QAI_BROWSER_NAV_TIMEOUT_MS",
      30_000,
      1_000,
      120_000,
    ),
    actionTimeoutMs: int("QAI_BROWSER_ACTION_TIMEOUT_MS", 5_000, 500, 60_000),
  };
}

/** The requested browser cannot run on this worker (not installed, channel missing, no display). */
export class BrowserUnavailableError extends Error {
  constructor(
    readonly engine: EngineName,
    message: string,
  ) {
    super(message);
  }
}

export interface ContextRequest {
  engine: EngineName;
  device: DeviceName;
  viewport?: { width: number; height: number } | undefined;
  headless: boolean;
  /** Playwright storage state (object form); never logged. */
  storageState?: BrowserContextOptions["storageState"];
  signal: AbortSignal;
}

export interface ContextLease {
  context: BrowserContext;
  engine: EngineName;
  close(): Promise<void>;
}

interface Shared {
  browser: Promise<Browser>;
  contexts: number;
  idleTimer?: ReturnType<typeof setTimeout>;
}

const ENGINES: Record<EngineName, { type: BrowserType; channel?: string }> = {
  CHROMIUM: { type: chromium },
  CHROME: { type: chromium, channel: "chrome" },
  EDGE: { type: chromium, channel: "msedge" },
  FIREFOX: { type: firefox },
  WEBKIT: { type: webkit },
};

/**
 * Browser manager. Browser processes are shared between jobs (launching is slow) but every job gets its own
 * BrowserContext — separate cookies, storage, cache and permissions — so sessions, credentials and projects never
 * mix. Headed browsers (manual sign-in, debugging) are never shared and close with their context.
 */
export class BrowserPool {
  private readonly shared = new Map<string, Shared>();
  private active = 0;
  private readonly waiters: Array<() => void> = [];
  private closed = false;

  constructor(readonly options: BrowserPoolOptions) {}

  async open(req: ContextRequest): Promise<ContextLease> {
    if (this.closed)
      throw new BrowserUnavailableError(
        req.engine,
        "the browser pool is shut down",
      );
    if (!req.headless && !this.options.allowHeaded) {
      throw new BrowserUnavailableError(
        req.engine,
        "this worker does not allow visible browsers (set QAI_BROWSER_ALLOW_HEADED=true on a worker with a desktop session)",
      );
    }
    await this.acquire(req.signal);
    let released = false;
    const release = (): void => {
      if (released) return;
      released = true;
      this.active -= 1;
      this.waiters.shift()?.();
    };
    try {
      const options = contextOptions(req);
      if (!req.headless) {
        const browser = await this.launch(req.engine, false);
        const context = await browser.newContext(options);
        this.configure(context);
        return {
          context,
          engine: req.engine,
          close: async () => {
            await browser.close().catch(() => undefined); // already gone when the job was aborted
            release();
          },
        };
      }
      const key = req.engine;
      let entry = this.shared.get(key);
      if (!entry) {
        entry = { browser: this.launch(req.engine, true), contexts: 0 };
        this.shared.set(key, entry);
        entry.browser.catch(() => this.shared.delete(key));
      }
      if (entry.idleTimer) clearTimeout(entry.idleTimer);
      entry.contexts += 1;
      const shared = entry;
      let browser: Browser;
      try {
        browser = await shared.browser;
      } catch (err) {
        shared.contexts -= 1;
        throw err;
      }
      const context = await browser.newContext(options);
      this.configure(context);
      return {
        context,
        engine: req.engine,
        close: async () => {
          await context.close().catch(() => undefined); // the browser may have crashed or been closed
          shared.contexts -= 1;
          if (shared.contexts === 0 && this.shared.get(key) === shared) {
            shared.idleTimer = setTimeout(() => {
              if (shared.contexts === 0 && this.shared.get(key) === shared) {
                this.shared.delete(key);
                void browser.close().catch(() => undefined);
              }
            }, this.options.idleCloseMs);
            shared.idleTimer.unref?.();
          }
          release();
        },
      };
    } catch (err) {
      release();
      throw err;
    }
  }

  /** Closes every browser process (worker shutdown). */
  async closeAll(): Promise<void> {
    this.closed = true;
    const all = [...this.shared.values()];
    this.shared.clear();
    await Promise.all(
      all.map(async (s) => {
        if (s.idleTimer) clearTimeout(s.idleTimer);
        const b = await s.browser.catch(() => undefined);
        await b?.close().catch(() => undefined);
      }),
    );
  }

  /** Browser contexts currently leased (tests and health). */
  get inUse(): number {
    return this.active;
  }

  /** Number of shared browser processes currently open (tests and health). */
  get openBrowsers(): number {
    return this.shared.size;
  }

  private configure(context: BrowserContext): void {
    context.setDefaultNavigationTimeout(this.options.navigationTimeoutMs);
    context.setDefaultTimeout(this.options.actionTimeoutMs);
  }

  private async launch(
    engine: EngineName,
    headless: boolean,
  ): Promise<Browser> {
    const spec = ENGINES[engine];
    const options: LaunchOptions = { headless, timeout: 60_000 };
    if (spec.channel) options.channel = spec.channel;
    try {
      return await spec.type.launch(options);
    } catch (err) {
      const text = String(err);
      if (
        /Executable doesn't exist|is not found|not installed|distribution .* is not found/i.test(
          text,
        )
      ) {
        throw new BrowserUnavailableError(
          engine,
          `${engine.toLowerCase()} is not installed on this worker`,
        );
      }
      if (!headless && /display|XServer|DISPLAY|headed/i.test(text)) {
        throw new BrowserUnavailableError(
          engine,
          "no display is available for a visible browser on this worker",
        );
      }
      throw err;
    }
  }

  private acquire(signal: AbortSignal): Promise<void> {
    if (this.active < this.options.maxContexts) {
      this.active += 1;
      return Promise.resolve();
    }
    return new Promise<void>((resolve, reject) => {
      const onAbort = (): void => {
        const i = this.waiters.indexOf(grant);
        if (i >= 0) this.waiters.splice(i, 1);
        reject(new Error("aborted while waiting for a browser"));
      };
      const grant = (): void => {
        signal.removeEventListener("abort", onAbort);
        this.active += 1;
        resolve();
      };
      if (signal.aborted) return onAbort();
      signal.addEventListener("abort", onAbort, { once: true });
      this.waiters.push(grant);
    });
  }
}

/** Isolated, conservative context options: no downloads, no service workers, device emulation. */
export function contextOptions(req: ContextRequest): BrowserContextOptions {
  const base: BrowserContextOptions = {
    acceptDownloads: false,
    serviceWorkers: "block",
    locale: "en-US",
    timezoneId: "UTC",
    ignoreHTTPSErrors: false,
  };
  if (req.storageState) base.storageState = req.storageState;
  if (req.device === "DESKTOP") {
    return { ...base, viewport: req.viewport ?? { width: 1366, height: 768 } };
  }
  const preset =
    req.device === "MOBILE"
      ? devices[req.engine === "WEBKIT" ? "iPhone 15" : "Pixel 7"]
      : devices[req.engine === "WEBKIT" ? "iPad Pro 11" : "Galaxy Tab S9"];
  if (!preset)
    return { ...base, viewport: req.viewport ?? { width: 1366, height: 768 } };
  const { defaultBrowserType: _ignored, ...descriptor } = preset;
  const emulation: BrowserContextOptions = { ...descriptor };
  if (req.engine === "FIREFOX") delete emulation.isMobile; // Firefox has no mobile emulation mode
  if (req.viewport) emulation.viewport = req.viewport;
  return { ...base, ...emulation };
}
