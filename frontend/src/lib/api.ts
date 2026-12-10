/** Thin client for the public backend API (same-origin; dev server and nginx proxy /api and /actuator/health). */

export interface SystemInfo {
  name: string;
  version: string;
  contractVersion: string;
  phase: number;
  serverTime: string;
}

export interface Heartbeat {
  status: string;
  serverTime: string;
}

const TIMEOUT_MS = 5_000;

async function getJson(
  path: string,
  signal?: AbortSignal,
): Promise<{ status: number; body: unknown }> {
  const timeout = AbortSignal.timeout(TIMEOUT_MS);
  const response = await fetch(path, {
    headers: { Accept: "application/json" },
    signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
  });
  const text = await response.text();
  return {
    status: response.status,
    body: text ? (JSON.parse(text) as unknown) : null,
  };
}

export async function fetchSystemInfo(
  signal?: AbortSignal,
): Promise<SystemInfo> {
  const { status, body } = await getJson("/api/v1/system/info", signal);
  if (status !== 200) {
    throw new Error(`System info request failed with HTTP ${status}`);
  }
  return body as SystemInfo;
}

/** Health responds 503 with a JSON body when DOWN; that body is still meaningful, so it is returned as-is. */
export async function fetchHealth(signal?: AbortSignal): Promise<unknown> {
  const { body } = await getJson("/actuator/health", signal);
  return body;
}

/** Subscribes to the system SSE stream; EventSource reconnects automatically. Returns an unsubscribe function. */
export function subscribeSystemStream(
  onHeartbeat: (heartbeat: Heartbeat) => void,
  onConnectionChange: (connected: boolean) => void,
): () => void {
  const source = new EventSource("/api/v1/system/stream");
  source.addEventListener("open", () => onConnectionChange(true));
  source.addEventListener("error", () => onConnectionChange(false));
  source.addEventListener("heartbeat", (event) => {
    onHeartbeat(JSON.parse((event as MessageEvent<string>).data) as Heartbeat);
  });
  return () => source.close();
}
