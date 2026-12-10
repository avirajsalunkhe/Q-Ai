import { useEffect, useRef, useState } from "react";
import {
  connectEventStream,
  EventBuffer,
  type StreamStatus,
} from "@/lib/events";
import { api, errorMessage, session } from "@/lib/session";
import type { EventPage, PlatformEvent } from "@/lib/types";

export interface EventStreamState {
  events: readonly PlatformEvent[];
  status: StreamStatus;
  detail?: string;
  error: string | null;
  /** Loads the page of events older than the oldest one shown. */
  loadOlder: () => Promise<void>;
  hasOlder: boolean;
}

const GAP_PAGES = 5;

function historyPath(
  projectId: string,
  params: Record<string, string | number | undefined>,
) {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params))
    if (v !== undefined && v !== "") q.set(k, String(v));
  return `/api/v1/projects/${projectId}/events?${q.toString()}`;
}

/**
 * Recent history of a project's events (optionally one job or run) followed by the live stream, resumed
 * from the history's latestSequence so nothing between the two is missed or shown twice.
 */
export function useEventStream(
  projectId: string | undefined,
  filter: { jobId?: string; runId?: string } = {},
  initialLimit = 200,
): EventStreamState {
  const buffer = useRef(new EventBuffer());
  const [events, setEvents] = useState<readonly PlatformEvent[]>([]);
  const [status, setStatus] = useState<StreamStatus>("connecting");
  const [detail, setDetail] = useState<string | undefined>();
  const [error, setError] = useState<string | null>(null);
  const [hasOlder, setHasOlder] = useState(false);
  const { jobId, runId } = filter;

  useEffect(() => {
    if (!projectId) return;
    const buf = buffer.current;
    buf.clear();
    setEvents([]);
    setError(null);
    let cancelled = false;
    let stream: { close(): void } | null = null;
    // Batch renders: many events can arrive at once during replay.
    let scheduled = false;
    const flush = () => {
      if (scheduled) return;
      scheduled = true;
      requestAnimationFrame(() => {
        scheduled = false;
        if (!cancelled) setEvents([...buf.events]);
      });
    };

    (async () => {
      try {
        const page = await api.get<EventPage>(
          historyPath(projectId, { jobId, runId, limit: initialLimit }),
        );
        if (cancelled) return;
        buf.addAll(page.items);
        setHasOlder(page.hasMore);
        flush();
        stream = connectEventStream({
          projectId,
          jobId,
          runId,
          after: page.latestSequence,
          open: (path, headers, signal) =>
            session.stream(path, headers, signal),
          onEvent: (e) => {
            if (buf.addAll([e])) flush();
          },
          onStatus: (s, d) => {
            if (cancelled) return;
            setStatus(s);
            setDetail(d);
          },
          onGap: (from, resume) => {
            void (async () => {
              let after = from - 1;
              for (let i = 0; i < GAP_PAGES && after < resume - 1; i++) {
                const p = await api.get<EventPage>(
                  historyPath(projectId, { jobId, runId, after, limit: 500 }),
                );
                if (cancelled || p.items.length === 0) break;
                buf.addAll(p.items);
                after = p.items.at(-1)?.sequenceNumber ?? resume;
                if (!p.hasMore) break;
              }
              flush();
            })().catch((e: unknown) => setError(errorMessage(e)));
          },
        });
        if (cancelled) stream.close();
      } catch (e) {
        if (!cancelled) {
          setError(errorMessage(e));
          setStatus("failed");
        }
      }
    })();

    return () => {
      cancelled = true;
      stream?.close();
    };
  }, [projectId, jobId, runId, initialLimit]);

  const loadOlder = async () => {
    if (!projectId) return;
    const buf = buffer.current;
    try {
      const page = await api.get<EventPage>(
        historyPath(projectId, {
          jobId,
          runId,
          before: buf.firstSequence || undefined,
          limit: initialLimit,
        }),
      );
      buf.addAll(page.items);
      setHasOlder(page.hasMore);
      setEvents([...buf.events]);
    } catch (e) {
      setError(errorMessage(e));
    }
  };

  return { events, status, detail, error, loadOlder, hasOlder };
}
