/**
 * Client side of the project event stream (GET /api/v1/projects/{id}/events/stream, contract
 * platform-event.schema.json). fetch() is used instead of EventSource so the bearer token can be sent
 * in a header. The server assigns a gap-free sequenceNumber per project and uses it as the SSE id:
 * the client orders and de-duplicates by it and resumes after a disconnect with Last-Event-ID.
 */
import type { PlatformEvent } from "@/lib/types";

export interface SseMessage {
  event: string;
  id?: string;
  data: string;
}

/** Incremental text/event-stream parser (WHATWG rules: \n, \r\n or \r line ends; ":" comments). */
export class SseParser {
  private buffer = "";
  private event = "";
  private id: string | undefined;
  private data: string[] = [];

  push(chunk: string): SseMessage[] {
    this.buffer += chunk;
    const out: SseMessage[] = [];
    for (;;) {
      const match = /\r\n|\r|\n/.exec(this.buffer);
      if (!match) break;
      // A lone \r at the end may be the first half of \r\n: wait for more input.
      if (match[0] === "\r" && match.index === this.buffer.length - 1) break;
      const line = this.buffer.slice(0, match.index);
      this.buffer = this.buffer.slice(match.index + match[0].length);
      const message = this.line(line);
      if (message) out.push(message);
    }
    return out;
  }

  private line(line: string): SseMessage | undefined {
    if (line === "") {
      if (this.data.length === 0 && !this.event) return undefined;
      const message: SseMessage = {
        event: this.event || "message",
        data: this.data.join("\n"),
        ...(this.id !== undefined ? { id: this.id } : {}),
      };
      this.event = "";
      this.id = undefined;
      this.data = [];
      return message;
    }
    if (line.startsWith(":")) return undefined; // heartbeat comment
    const colon = line.indexOf(":");
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1);
    if (field === "event") this.event = value;
    else if (field === "data") this.data.push(value);
    else if (field === "id" && !value.includes("\0")) this.id = value;
    return undefined;
  }
}

/**
 * Events of one project ordered by sequenceNumber, without duplicates. Bounded: the oldest events are
 * dropped beyond `capacity` (they stay available through the history API).
 */
export class EventBuffer {
  private items: PlatformEvent[] = [];
  private seen = new Set<number>();

  constructor(private readonly capacity = 5000) {}

  get events(): readonly PlatformEvent[] {
    return this.items;
  }

  get lastSequence(): number {
    return this.items.at(-1)?.sequenceNumber ?? 0;
  }

  get firstSequence(): number {
    return this.items[0]?.sequenceNumber ?? 0;
  }

  /** Adds events in any order; returns how many were new. */
  addAll(events: readonly PlatformEvent[]): number {
    let added = 0;
    for (const e of events) {
      if (this.seen.has(e.sequenceNumber)) continue;
      this.seen.add(e.sequenceNumber);
      this.insert(e);
      added++;
    }
    while (this.items.length > this.capacity) {
      const dropped = this.items.shift();
      if (dropped) this.seen.delete(dropped.sequenceNumber);
    }
    return added;
  }

  clear(): void {
    this.items = [];
    this.seen.clear();
  }

  private insert(e: PlatformEvent) {
    const last = this.items[this.items.length - 1];
    if (!last || last.sequenceNumber < e.sequenceNumber) {
      this.items.push(e);
      return;
    }
    let lo = 0;
    let hi = this.items.length;
    while (lo < hi) {
      const mid = (lo + hi) >> 1;
      if ((this.items[mid]?.sequenceNumber ?? 0) < e.sequenceNumber) lo = mid + 1;
      else hi = mid;
    }
    this.items.splice(lo, 0, e);
  }
}

export type StreamStatus =
  "connecting" | "live" | "reconnecting" | "revoked" | "failed" | "closed";

export interface StreamCallbacks {
  onEvent(event: PlatformEvent): void;
  onStatus(status: StreamStatus, detail?: string): void;
  /** The server could not replay everything since `fromSequence`; load the gap through history. */
  onGap?(fromSequence: number, resumeSequence: number): void;
}

export interface StreamOptions extends StreamCallbacks {
  projectId: string;
  /** Last sequence the caller already has (0 or undefined = live events only). */
  after?: number;
  jobId?: string;
  runId?: string;
  /** Opens the HTTP stream (session.stream in the app). */
  open(
    path: string,
    headers: Record<string, string>,
    signal: AbortSignal,
  ): Promise<Response>;
  /** Injectable for tests. */
  sleep?(ms: number, signal: AbortSignal): Promise<void>;
  maxBackoffMs?: number;
}

/** Exponential backoff with full jitter, capped. attempt starts at 0. */
export function reconnectDelay(
  attempt: number,
  maxMs = 30_000,
  random = Math.random,
): number {
  const base = Math.min(maxMs, 1000 * 2 ** Math.min(attempt, 10));
  return Math.round(base / 2 + random() * (base / 2));
}

function defaultSleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const t = setTimeout(resolve, ms);
    signal.addEventListener(
      "abort",
      () => {
        clearTimeout(t);
        resolve();
      },
      { once: true },
    );
  });
}

export function streamPath(
  o: Pick<StreamOptions, "projectId" | "jobId" | "runId">,
): string {
  const q = new URLSearchParams();
  if (o.jobId) q.set("jobId", o.jobId);
  if (o.runId) q.set("runId", o.runId);
  const qs = q.toString();
  return `/api/v1/projects/${encodeURIComponent(o.projectId)}/events/stream${qs ? `?${qs}` : ""}`;
}

/**
 * Keeps a project event stream open until close(): reconnects with backoff after network errors or
 * server-side stream timeouts, resuming after the last received sequence number. Stops for good when
 * access is revoked or the server rejects the request (401/403/404).
 */
export function connectEventStream(options: StreamOptions): { close(): void } {
  const controller = new AbortController();
  const sleep = options.sleep ?? defaultSleep;
  let last = options.after ?? 0;
  let attempt = 0;

  const run = async () => {
    while (!controller.signal.aborted) {
      options.onStatus(attempt === 0 ? "connecting" : "reconnecting");
      let stop = false;
      try {
        const headers: Record<string, string> = {};
        if (last > 0) headers["Last-Event-ID"] = String(last);
        const response = await options.open(
          streamPath(options),
          headers,
          controller.signal,
        );
        if ([401, 403, 404].includes(response.status)) {
          options.onStatus(
            "failed",
            `Stream rejected (HTTP ${response.status})`,
          );
          return;
        }
        if (!response.ok || !response.body)
          throw new Error(`HTTP ${response.status}`);
        const reader = response.body
          .pipeThrough(new TextDecoderStream())
          .getReader();
        const parser = new SseParser();
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          for (const m of parser.push(value)) {
            if (m.event === "ready") {
              attempt = 0;
              options.onStatus("live");
            } else if (m.event === "platform-event") {
              const event = JSON.parse(m.data) as PlatformEvent;
              if (event.sequenceNumber > last) last = event.sequenceNumber;
              options.onEvent(event);
            } else if (m.event === "gap") {
              const gap = JSON.parse(m.data) as {
                fromSequence: number;
                resumeSequence: number;
              };
              options.onGap?.(gap.fromSequence, gap.resumeSequence);
            } else if (m.event === "revoked") {
              stop = true;
            }
          }
          if (stop) break;
        }
        reader.releaseLock();
      } catch (err) {
        if (controller.signal.aborted) break;
        options.onStatus(
          "reconnecting",
          err instanceof Error ? err.message : String(err),
        );
      }
      if (stop) {
        options.onStatus(
          "revoked",
          "Access to this project's events was revoked",
        );
        return;
      }
      if (controller.signal.aborted) break;
      await sleep(
        reconnectDelay(attempt++, options.maxBackoffMs),
        controller.signal,
      );
    }
    options.onStatus("closed");
  };
  void run();
  return { close: () => controller.abort() };
}
