import { describe, expect, it } from "vitest";
import {
  connectEventStream,
  EventBuffer,
  reconnectDelay,
  SseParser,
  streamPath,
  type StreamStatus,
} from "../src/lib/events";
import type { PlatformEvent } from "../src/lib/types";

function event(seq: number, message = `event-${seq}`): PlatformEvent {
  return {
    eventId: `00000000-0000-4000-8000-${String(seq).padStart(12, "0")}`,
    eventType: "test.event",
    timestamp: new Date(1_700_000_000_000 + seq * 1000).toISOString(),
    projectId: "11111111-1111-4111-8111-111111111111",
    stage: "SYSTEM",
    severity: "INFO",
    message,
    sequenceNumber: seq,
  };
}

function frame(e: PlatformEvent): string {
  return `id: ${e.sequenceNumber}\nevent: platform-event\ndata: ${JSON.stringify(e)}\n\n`;
}

function sseResponse(chunks: string[], status = 200): Response {
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      const enc = new TextEncoder();
      for (const c of chunks) controller.enqueue(enc.encode(c));
      controller.close();
    },
  });
  return new Response(body, {
    status,
    headers: { "Content-Type": "text/event-stream" },
  });
}

describe("SseParser", () => {
  it("parses events split across chunks, CRLF line ends and multi-line data", () => {
    const p = new SseParser();
    const out = [
      ...p.push("id: 7\r\nevent: platform-event\r\nda"),
      ...p.push("ta: line1\r\ndata: line2\r"),
      ...p.push("\n\r\n"),
    ];
    expect(out).toEqual([
      { event: "platform-event", id: "7", data: "line1\nline2" },
    ]);
  });

  it("ignores heartbeat comments and defaults the event name", () => {
    const p = new SseParser();
    expect(p.push(":hb\n\n")).toEqual([]);
    expect(p.push("data: x\n\n")).toEqual([{ event: "message", data: "x" }]);
  });

  it("strips exactly one leading space after the colon", () => {
    const p = new SseParser();
    expect(p.push("data:  two\n\n")).toEqual([
      { event: "message", data: " two" },
    ]);
  });
});

describe("EventBuffer", () => {
  it("orders by sequence number and drops duplicates", () => {
    const b = new EventBuffer();
    expect(b.addAll([event(3), event(1), event(2)])).toBe(3);
    expect(b.addAll([event(2), event(3), event(5), event(4)])).toBe(2);
    expect(b.events.map((e) => e.sequenceNumber)).toEqual([1, 2, 3, 4, 5]);
    expect(b.firstSequence).toBe(1);
    expect(b.lastSequence).toBe(5);
  });

  it("keeps only the newest events beyond its capacity", () => {
    const b = new EventBuffer(3);
    b.addAll([1, 2, 3, 4, 5].map((n) => event(n)));
    expect(b.events.map((e) => e.sequenceNumber)).toEqual([3, 4, 5]);
    // a dropped event can be added again (e.g. loaded through history)
    expect(b.addAll([event(1)])).toBe(1);
  });

  it("is empty after clear", () => {
    const b = new EventBuffer();
    b.addAll([event(1)]);
    b.clear();
    expect(b.events).toEqual([]);
    expect(b.lastSequence).toBe(0);
  });
});

describe("reconnectDelay", () => {
  it("grows exponentially with jitter and is capped", () => {
    expect(reconnectDelay(0, 30_000, () => 0)).toBe(500);
    expect(reconnectDelay(0, 30_000, () => 1)).toBe(1000);
    expect(reconnectDelay(3, 30_000, () => 1)).toBe(8000);
    expect(reconnectDelay(20, 30_000, () => 1)).toBe(30_000);
  });
});

describe("connectEventStream", () => {
  const projectId = "11111111-1111-4111-8111-111111111111";

  it("builds a project-scoped stream path with optional job and run filters", () => {
    expect(streamPath({ projectId })).toBe(
      `/api/v1/projects/${projectId}/events/stream`,
    );
    expect(streamPath({ projectId, jobId: "j" })).toBe(
      `/api/v1/projects/${projectId}/events/stream?jobId=j`,
    );
  });

  it("reconnects after the stream ends and resumes with Last-Event-ID", async () => {
    const calls: Record<string, string>[] = [];
    const received: number[] = [];
    const statuses: StreamStatus[] = [];
    const responses = [
      sseResponse([
        "event: ready\ndata: {}\n\n",
        frame(event(11)),
        frame(event(12)),
      ]),
      // replay overlaps with what was already delivered: the caller's buffer de-duplicates
      sseResponse(["event: ready\ndata: {}\n\n", frame(event(13))]),
    ];
    await new Promise<void>((resolve) => {
      const stream = connectEventStream({
        projectId,
        after: 10,
        open: async (_path, headers) => {
          calls.push(headers);
          const r = responses.shift();
          if (!r) {
            stream.close();
            resolve();
            return new Response(null, { status: 404 });
          }
          return r;
        },
        sleep: async () => undefined,
        onEvent: (e) => received.push(e.sequenceNumber),
        onStatus: (s) => statuses.push(s),
      });
    });
    expect(calls.map((h) => h["Last-Event-ID"])).toEqual(["10", "12", "13"]);
    expect(received).toEqual([11, 12, 13]);
    expect(statuses).toContain("live");
    expect(statuses).toContain("reconnecting");
  });

  it("stops for good when access is revoked", async () => {
    const statuses: StreamStatus[] = [];
    let opens = 0;
    await new Promise<void>((resolve) => {
      connectEventStream({
        projectId,
        open: async () => {
          opens++;
          return sseResponse([
            "event: ready\ndata: {}\n\n",
            "event: revoked\ndata: {}\n\n",
          ]);
        },
        sleep: async () => undefined,
        onEvent: () => undefined,
        onStatus: (s) => {
          statuses.push(s);
          if (s === "revoked") resolve();
        },
      });
    });
    expect(opens).toBe(1);
    expect(statuses.at(-1)).toBe("revoked");
  });

  it("does not retry a rejected stream (401/403/404)", async () => {
    let opens = 0;
    const status = await new Promise<string | undefined>((resolve) => {
      connectEventStream({
        projectId,
        open: async () => {
          opens++;
          return new Response(null, { status: 403 });
        },
        sleep: async () => undefined,
        onEvent: () => undefined,
        onStatus: (s, detail) => {
          if (s === "failed") resolve(detail);
        },
      });
    });
    expect(opens).toBe(1);
    expect(status).toContain("403");
  });

  it("reports a gap the server could not replay", async () => {
    const gap = await new Promise<[number, number]>((resolve) => {
      const s = connectEventStream({
        projectId,
        after: 1,
        open: async () =>
          sseResponse([
            "event: ready\ndata: {}\n\n",
            'event: gap\ndata: {"fromSequence":2,"resumeSequence":9000}\n\n',
          ]),
        sleep: async () => undefined,
        onEvent: () => undefined,
        onStatus: () => undefined,
        onGap: (from, resume) => {
          s.close();
          resolve([from, resume]);
        },
      });
    });
    expect(gap).toEqual([2, 9000]);
  });
});
