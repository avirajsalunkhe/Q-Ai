import { createServer, type Server } from "node:http";

export interface HealthSource {
  isReady(): boolean;
  readonly activeJobs: number;
}

/** Minimal liveness/readiness HTTP endpoints for container orchestration: GET /health/live and /health/ready. */
export function startHealthServer(
  port: number,
  service: string,
  source: HealthSource,
): Promise<Server> {
  const server = createServer((req, res) => {
    const send = (status: number, body: Record<string, unknown>): void => {
      res.writeHead(status, {
        "Content-Type": "application/json",
        "Cache-Control": "no-store",
      });
      res.end(JSON.stringify(body));
    };
    if (req.method !== "GET")
      return send(405, { status: "METHOD_NOT_ALLOWED" });
    if (req.url === "/health/live") return send(200, { status: "UP", service });
    if (req.url === "/health/ready") {
      const ready = source.isReady();
      return send(ready ? 200 : 503, {
        status: ready ? "UP" : "DOWN",
        service,
        activeJobs: source.activeJobs,
      });
    }
    return send(404, { status: "NOT_FOUND" });
  });
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, () => resolve(server));
  });
}
