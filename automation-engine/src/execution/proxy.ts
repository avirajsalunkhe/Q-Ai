/**
 * Egress proxy of a run: browsers reach only the run's origins, each pinned to the address the worker resolved and
 * checked once (no DNS rebinding). Plain HTTP is forwarded per request; HTTPS and WebSockets are tunnelled with
 * CONNECT (the proxy sees host and port, never the encrypted content). It imports nothing but Node built-ins, so the
 * container executor runs this same file as a sidecar (`QAI_PROXY_MAIN=1`, rules in `QAI_PROXY_RULES`).
 */
import http from "node:http";
import net from "node:net";

export interface ProxyRule {
  /** scheme://host[:port] */
  origin: string;
  host: string;
  port: number;
  /** Pinned IP address the host resolved to. */
  address: string;
}

export interface Blocked {
  target: string;
  reason: string;
}

const HOP_BY_HOP = new Set([
  "proxy-connection",
  "proxy-authorization",
  "connection",
  "keep-alive",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
]);

export class EgressProxy {
  private readonly server: http.Server;
  private readonly sockets = new Set<net.Socket>();
  private readonly byOrigin = new Map<string, ProxyRule>();
  private readonly byHostPort = new Map<string, ProxyRule>();

  constructor(
    rules: ProxyRule[],
    private readonly onBlocked: (b: Blocked) => void = () => undefined,
  ) {
    for (const r of rules) {
      this.byOrigin.set(r.origin.toLowerCase(), r);
      this.byHostPort.set(`${r.host.toLowerCase()}:${r.port}`, r);
    }
    this.server = http.createServer((req, res) => this.forward(req, res));
    this.server.on("connect", (req, socket, head) =>
      this.tunnel(req, socket as net.Socket, head),
    );
    this.server.on("connection", (s: net.Socket) => {
      this.sockets.add(s);
      s.on("close", () => this.sockets.delete(s));
    });
  }

  listen(host: string, port = 0): Promise<number> {
    return new Promise((resolve, reject) => {
      this.server.once("error", reject);
      this.server.listen(port, host, () => {
        const a = this.server.address();
        resolve(typeof a === "object" && a ? a.port : port);
      });
    });
  }

  close(): Promise<void> {
    for (const s of this.sockets) s.destroy();
    return new Promise((resolve) => this.server.close(() => resolve()));
  }

  private forward(req: http.IncomingMessage, res: http.ServerResponse): void {
    let url: URL;
    try {
      url = new URL(req.url ?? "");
    } catch {
      return this.deny(res, req.url ?? "", "not a proxy request");
    }
    const port = Number(url.port || (url.protocol === "https:" ? 443 : 80));
    const rule = this.byOrigin.get(
      `${url.protocol}//${url.hostname}${url.port ? `:${url.port}` : ""}`.toLowerCase(),
    );
    if (url.protocol !== "http:" || !rule)
      return this.deny(res, url.origin, "origin is not allowed for this run");
    const headers: http.OutgoingHttpHeaders = {};
    for (const [k, v] of Object.entries(req.headers))
      if (!HOP_BY_HOP.has(k.toLowerCase()) && v !== undefined) headers[k] = v;
    headers["host"] = url.host;
    const upstream = http.request(
      {
        host: rule.address,
        port,
        method: req.method,
        path: url.pathname + url.search,
        headers,
        timeout: 120_000,
      },
      (up) => {
        res.writeHead(up.statusCode ?? 502, up.headers);
        up.pipe(res);
      },
    );
    upstream.on("timeout", () => upstream.destroy(new Error("timeout")));
    upstream.on("error", () => {
      if (!res.headersSent) res.writeHead(502).end();
      else res.destroy();
    });
    req.pipe(upstream);
  }

  private tunnel(
    req: http.IncomingMessage,
    socket: net.Socket,
    head: Buffer,
  ): void {
    const target = (req.url ?? "").toLowerCase();
    const rule = this.byHostPort.get(target);
    if (!rule) {
      this.onBlocked({ target, reason: "origin is not allowed for this run" });
      socket.end("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n");
      return;
    }
    const upstream = net.connect(rule.port, rule.address, () => {
      socket.write("HTTP/1.1 200 Connection Established\r\n\r\n");
      if (head.length) upstream.write(head);
      upstream.pipe(socket);
      socket.pipe(upstream);
    });
    upstream.setTimeout(300_000, () => upstream.destroy());
    const close = (): void => {
      upstream.destroy();
      socket.destroy();
    };
    upstream.on("error", close);
    socket.on("error", close);
    upstream.on("close", () => socket.destroy());
    socket.on("close", () => upstream.destroy());
  }

  private deny(res: http.ServerResponse, target: string, reason: string): void {
    this.onBlocked({ target, reason });
    res
      .writeHead(403, { "content-type": "text/plain" })
      .end("Blocked by the Q-AI egress policy\n");
  }
}

if (process.env["QAI_PROXY_MAIN"] === "1") {
  const rules = JSON.parse(
    process.env["QAI_PROXY_RULES"] ?? "[]",
  ) as ProxyRule[];
  const proxy = new EgressProxy(rules, (b) =>
    process.stdout.write(JSON.stringify({ blocked: b }) + "\n"),
  );
  const port = await proxy.listen(
    "0.0.0.0",
    Number(process.env["QAI_PROXY_PORT"] ?? 3128),
  );
  process.stdout.write(JSON.stringify({ listening: port }) + "\n");
  const stop = (): void => {
    void proxy.close().then(() => process.exit(0));
  };
  process.on("SIGTERM", stop);
  process.on("SIGINT", stop);
}
