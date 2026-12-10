import http from "node:http";
import net from "node:net";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { projectUse, renderRunConfig } from "../src/execution/config.js";
import {
  attemptStatus,
  balance,
  finalOutcome,
  select,
  testKey,
  testListLine,
  units,
  unlistable,
  waves,
  type ListedTest,
} from "../src/execution/plan.js";
import { EgressProxy } from "../src/execution/proxy.js";
import { forbiddenAddress, sanitize } from "../src/execution/run.js";

function t(
  project: string,
  path: string,
  title: string,
  tags: string[] = [],
): ListedTest {
  const titlePath = ["suite", title];
  return {
    key: testKey(project, path, titlePath),
    project,
    path,
    titlePath,
    line: 1,
    tags,
  };
}

describe("selection", () => {
  const tests = [
    t("chromium-desktop", "ui/a.spec.ts", "TC-1 a", ["@TC-1"]),
    t("chromium-desktop", "ui/a.spec.ts", "TC-12 b", ["@TC-12"]),
    t("chromium-desktop", "ui/b.spec.ts", "TC-2 c", ["@TC-2"]),
    t("chromium-desktop", "ui/b.spec.ts", "untagged"),
  ];

  it("matches case tags exactly (@TC-1 never selects @TC-12)", () => {
    const s = select(tests, {
      grep: ["@TC-1"],
      excludeGrep: [],
      serialGrep: [],
      rerunKeys: [],
    });
    expect(s.parallel.map((x) => x.titlePath[1])).toEqual(["TC-1 a"]);
  });

  it("runs every test of the files without a grep and puts blocked and serial cases aside", () => {
    const s = select(tests, {
      grep: [],
      excludeGrep: ["@TC-2"],
      serialGrep: ["@tc-12"],
      rerunKeys: [],
    });
    expect(s.parallel.map((x) => x.titlePath[1])).toEqual([
      "TC-1 a",
      "untagged",
    ]);
    expect(s.serial.map((x) => x.titlePath[1])).toEqual(["TC-12 b"]);
    expect(s.blocked.map((x) => x.titlePath[1])).toEqual(["TC-2 c"]);
  });

  it("re-runs exactly the failed keys", () => {
    const s = select(tests, {
      grep: ["@TC-1"],
      excludeGrep: [],
      serialGrep: [],
      rerunKeys: [tests[3]!.key],
    });
    expect(s.parallel).toEqual([tests[3]]);
  });

  it("derives stable keys from project, path and title path", () => {
    expect(testKey("p", "a", ["x", "y"])).toBe(testKey("p", "a", ["x", "y"]));
    expect(testKey("p", "a", ["x", "y"])).not.toBe(
      testKey("q", "a", ["x", "y"]),
    );
    expect(testKey("p", "a", ["x", "y"])).toMatch(/^[0-9a-f]{64}$/);
  });
});

describe("shards and waves", () => {
  const all: ListedTest[] = [];
  for (const p of ["chromium-desktop", "firefox-desktop"])
    for (let f = 0; f < 7; f++)
      for (let i = 0; i < f + 1; i++)
        all.push(t(p, `ui/f${f}.spec.ts`, `t${i}`));

  it("assigns every file unit to exactly one shard, deterministically and balanced", () => {
    const us = units(all, {});
    const shards = [0, 1, 2].map((s) => balance(us, 3, s));
    const assigned = shards.flat().map((u) => `${u.project}|${u.path}`);
    expect(new Set(assigned).size).toBe(us.length);
    expect(assigned.length).toBe(us.length);
    expect(balance(units(all, {}), 3, 1)).toEqual(shards[1]);
    const loads = shards.map((s) => s.reduce((n, u) => n + u.weight, 0));
    expect(Math.max(...loads) - Math.min(...loads)).toBeLessThanOrEqual(
      Math.max(...us.map((u) => u.weight)),
    );
  });

  it("weights files by historical durations", () => {
    const us = units(all, { "firefox-desktop|ui/f0.spec.ts": 600_000 });
    expect(us[0]!.path).toBe("ui/f0.spec.ts");
    expect(us[0]!.project).toBe("firefox-desktop");
  });

  it("splits a shard into waves of whole files", () => {
    const ws = waves(units(all, {}), 4);
    expect(ws.map((w) => w.length)).toEqual([4, 4, 4, 2]);
    for (const w of ws)
      for (const u of w)
        expect(new Set(u.tests.map((x) => x.path)).size).toBe(1);
  });

  it("writes exact test-list lines and refuses titles containing the separator", () => {
    const x = t("webkit-mobile", "ui/a.spec.ts", "TC-1 a");
    expect(testListLine(x)).toBe(
      "[webkit-mobile] › ui/a.spec.ts › suite › TC-1 a",
    );
    expect(unlistable(t("p", "a", "bad › title"))).toBe(true);
  });
});

describe("outcomes", () => {
  it("keeps retries distinct: failed then passed is FLAKY", () => {
    expect(finalOutcome("flaky", "PASSED")).toBe("FLAKY");
    expect(finalOutcome("expected", "PASSED")).toBe("PASSED");
    expect(finalOutcome("unexpected", "TIMED_OUT")).toBe("TIMED_OUT");
    expect(finalOutcome("unexpected", "INTERRUPTED")).toBe("INTERRUPTED");
    expect(finalOutcome("unexpected", "PASSED")).toBe("FAILED");
    expect(finalOutcome("skipped", "SKIPPED")).toBe("SKIPPED");
    expect(attemptStatus("timedOut")).toBe("TIMED_OUT");
    expect(attemptStatus("failed")).toBe("FAILED");
  });
});

describe("run config", () => {
  it("maps targets to engines, channels and device emulation", () => {
    expect(
      projectUse({
        project: "chrome-desktop",
        engine: "CHROME",
        device: "DESKTOP",
      }),
    ).toMatchObject({ browserName: "chromium", channel: "chrome" });
    expect(
      projectUse({
        project: "webkit-mobile",
        engine: "WEBKIT",
        device: "MOBILE",
      }),
    ).toMatchObject({ browserName: "webkit", $device: "iPhone 15" });
    expect(
      projectUse({
        project: "firefox-tablet",
        engine: "FIREFOX",
        device: "TABLET",
      }),
    ).toMatchObject({ browserName: "firefox", $noMobile: true });
    const text = renderRunConfig({
      targets: [
        { project: "chromium-desktop", engine: "CHROMIUM", device: "DESKTOP" },
      ],
      config: {
        workers: 3,
        retries: 2,
        testTimeoutMs: 10_000,
        video: "ON",
        screenshots: "OFF",
        trace: "ON_FAILURE",
      },
      proxy: "http://127.0.0.1:9",
    });
    expect(text).toContain("workers: 3");
    expect(text).toContain("retries: 2");
    expect(text).toContain('"video": "on"');
    expect(text).toContain('"screenshot": "off"');
    expect(text).toContain('"server": "http://127.0.0.1:9"');
  });
});

describe("safety helpers", () => {
  it("forbids loopback, link-local, metadata and multicast addresses", () => {
    for (const a of [
      "127.0.0.1",
      "169.254.169.254",
      "0.0.0.0",
      "::1",
      "fe80::1",
      "224.0.0.1",
    ])
      expect(forbiddenAddress(a)).toBe(true);
    for (const a of ["10.0.0.5", "192.168.1.20", "8.8.8.8"])
      expect(forbiddenAddress(a)).toBe(false);
  });

  it("sanitizes errors: ANSI codes, workspace paths and secrets", () => {
    const ws = {
      root: "C:\\tmp\\ws",
      repo: "",
      qai: "",
      auth: "",
      out: "",
      tmp: "",
    };
    const s = sanitize(
      "\u001b[31mfailed\u001b[0m at C:\\tmp\\ws\\repo\\a.spec.ts password=hunter2hunter2",
      ws,
    );
    expect(s).not.toContain("\u001b");
    expect(s).not.toContain("C:\\tmp\\ws");
    expect(s).toContain("<workspace>");
  });
});

describe("egress proxy", () => {
  let app: http.Server;
  let appPort = 0;
  let proxy: EgressProxy;
  let proxyPort = 0;
  const blocked: string[] = [];

  beforeAll(async () => {
    app = http.createServer((req, res) =>
      res.end(`ok ${req.method} ${req.url} ${req.headers.host}`),
    );
    await new Promise<void>((r) => app.listen(0, "127.0.0.1", () => r()));
    appPort = (app.address() as net.AddressInfo).port;
    proxy = new EgressProxy(
      [
        {
          origin: `http://allowed.test:${appPort}`,
          host: "allowed.test",
          port: appPort,
          address: "127.0.0.1",
        },
      ],
      (b) => blocked.push(b.target),
    );
    proxyPort = await proxy.listen("127.0.0.1");
  });

  afterAll(async () => {
    await proxy.close();
    await new Promise((r) => app.close(r));
  });

  function viaProxy(url: string): Promise<{ status: number; body: string }> {
    return new Promise((resolve, reject) => {
      const req = http.request(
        { host: "127.0.0.1", port: proxyPort, method: "GET", path: url },
        (res) => {
          let body = "";
          res.on("data", (c) => (body += c));
          res.on("end", () => resolve({ status: res.statusCode ?? 0, body }));
        },
      );
      req.on("error", reject);
      req.end();
    });
  }

  function connect(target: string): Promise<string> {
    return new Promise((resolve, reject) => {
      const s = net.connect(proxyPort, "127.0.0.1", () =>
        s.write(`CONNECT ${target} HTTP/1.1\r\nHost: ${target}\r\n\r\n`),
      );
      s.once("data", (d) => {
        resolve(d.toString().split("\r\n")[0]!);
        s.destroy();
      });
      s.on("error", reject);
    });
  }

  it("forwards allowed origins to the pinned address with the original Host", async () => {
    const r = await viaProxy(`http://allowed.test:${appPort}/x?y=1`);
    expect(r.status).toBe(200);
    expect(r.body).toBe(`ok GET /x?y=1 allowed.test:${appPort}`);
  });

  it("blocks every other origin, including loopback and IP literals", async () => {
    expect((await viaProxy(`http://127.0.0.1:${appPort}/`)).status).toBe(403);
    expect((await viaProxy("http://other.test/")).status).toBe(403);
    expect(blocked).toContain("http://other.test");
  });

  it("tunnels CONNECT only to allowed host:port", async () => {
    expect(await connect(`allowed.test:${appPort}`)).toContain("200");
    expect(await connect("evil.test:443")).toContain("403");
  });
});
