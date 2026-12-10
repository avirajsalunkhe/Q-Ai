import { useEffect, useMemo, useRef, useState } from "react";
import { ChevronDown, ChevronRight, Download, Pin, PinOff } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText, Input, Select } from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import type { StreamStatus } from "@/lib/events";
import { formatTime, humanize } from "@/lib/format";
import { errorMessage, session } from "@/lib/session";
import {
  EVENT_SEVERITIES,
  EVENT_STAGES,
  type EventSeverity,
  type PlatformEvent,
} from "@/lib/types";
import { useEventStream } from "@/lib/useEventStream";
import { cn } from "@/lib/utils";
import { SEVERITY_TONE } from "./ActivityList";
import { query } from "./common";

const MAX_ROWS = 1000;
const RANK: Record<EventSeverity, number> = {
  DEBUG: 0,
  INFO: 1,
  WARN: 2,
  ERROR: 3,
};

export interface LogFilter {
  q: string;
  minSeverity: EventSeverity | "";
  stage: string;
  agentId: string;
}

export const EMPTY_FILTER: LogFilter = {
  q: "",
  minSeverity: "",
  stage: "",
  agentId: "",
};

/** Client-side filter over loaded events (the export applies the same filter server-side). */
export function matchesFilter(e: PlatformEvent, f: LogFilter): boolean {
  if (f.minSeverity && RANK[e.severity] < RANK[f.minSeverity]) return false;
  if (f.stage && e.stage !== f.stage) return false;
  if (f.agentId && e.agentId !== f.agentId) return false;
  if (f.q) {
    const needle = f.q.toLowerCase();
    const hay =
      `${e.message} ${e.eventType} ${e.moduleName ?? ""}`.toLowerCase();
    if (!hay.includes(needle)) return false;
  }
  return true;
}

const STATUS_TEXT: Record<
  StreamStatus,
  { label: string; tone: "success" | "warning" | "danger" | "neutral" | "info" }
> = {
  connecting: { label: "Connecting", tone: "info" },
  live: { label: "Live", tone: "success" },
  reconnecting: { label: "Reconnecting", tone: "warning" },
  revoked: { label: "Access revoked", tone: "danger" },
  failed: { label: "Disconnected", tone: "danger" },
  closed: { label: "Closed", tone: "neutral" },
};

export function StreamBadge({
  status,
  detail,
}: {
  status: StreamStatus;
  detail?: string;
}) {
  const s = STATUS_TEXT[status];
  return (
    <span role="status" aria-live="polite" title={detail}>
      <Badge tone={s.tone}>
        <span
          aria-hidden
          className={cn(
            "mr-1 inline-block size-1.5 rounded-full bg-current",
            status === "live" && "animate-pulse",
          )}
        />
        {s.label}
      </Badge>
    </span>
  );
}

/** Live event log of a project, optionally scoped to one job or run. */
export function LogView({
  projectId,
  jobId,
  runId,
  compact,
}: {
  projectId: string;
  jobId?: string;
  runId?: string;
  compact?: boolean;
}) {
  const stream = useEventStream(projectId, { jobId, runId });
  const [filter, setFilter] = useState<LogFilter>(EMPTY_FILTER);
  const [follow, setFollow] = useState(true);
  const [expanded, setExpanded] = useState<Set<string>>(new Set());
  const [downloading, setDownloading] = useState(false);
  const notify = useToast();
  const scroller = useRef<HTMLDivElement>(null);

  const filtered = useMemo(() => {
    const rows = stream.events.filter((e) => matchesFilter(e, filter));
    return rows.length > MAX_ROWS ? rows.slice(rows.length - MAX_ROWS) : rows;
  }, [stream.events, filter]);
  const agents = useMemo(
    () =>
      [
        ...new Set(
          stream.events.map((e) => e.agentId).filter((a): a is string => !!a),
        ),
      ].sort(),
    [stream.events],
  );

  useEffect(() => {
    if (follow && scroller.current)
      scroller.current.scrollTop = scroller.current.scrollHeight;
  }, [filtered, follow]);

  async function download() {
    setDownloading(true);
    try {
      const blob = await session.download(
        `/api/v1/projects/${projectId}/events/export${query({
          jobId,
          runId,
          q: filter.q,
          minSeverity: filter.minSeverity,
          stage: filter.stage,
          agentId: filter.agentId,
        })}`,
      );
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `qai-events-${new Date().toISOString().slice(0, 19).replace(/:/g, "")}.ndjson`;
      a.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      notify("error", `Download failed: ${errorMessage(e)}`);
    } finally {
      setDownloading(false);
    }
  }

  const toggle = (id: string) =>
    setExpanded((s) => {
      const n = new Set(s);
      if (n.has(id)) n.delete(id);
      else n.add(id);
      return n;
    });

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <Input
          type="search"
          aria-label="Search messages"
          placeholder="Search messages…"
          value={filter.q}
          onChange={(e) => setFilter({ ...filter, q: e.target.value })}
          className="w-56"
        />
        <Select
          aria-label="Minimum severity"
          value={filter.minSeverity}
          onChange={(e) =>
            setFilter({
              ...filter,
              minSeverity: e.target.value as EventSeverity | "",
            })
          }
        >
          <option value="">All severities</option>
          {EVENT_SEVERITIES.map((s) => (
            <option key={s} value={s}>
              {s} and above
            </option>
          ))}
        </Select>
        <Select
          aria-label="Stage"
          value={filter.stage}
          onChange={(e) => setFilter({ ...filter, stage: e.target.value })}
        >
          <option value="">All stages</option>
          {EVENT_STAGES.map((s) => (
            <option key={s} value={s}>
              {humanize(s)}
            </option>
          ))}
        </Select>
        {!compact && (
          <Select
            aria-label="Agent"
            value={filter.agentId}
            onChange={(e) => setFilter({ ...filter, agentId: e.target.value })}
          >
            <option value="">All agents</option>
            {agents.map((a) => (
              <option key={a} value={a}>
                {a}
              </option>
            ))}
          </Select>
        )}
        <div className="ml-auto flex items-center gap-2">
          <StreamBadge status={stream.status} detail={stream.detail} />
          <Button
            variant="outline"
            size="sm"
            aria-pressed={follow}
            onClick={() => setFollow((f) => !f)}
            title={follow ? "Auto-scroll on" : "Auto-scroll off"}
          >
            {follow ? (
              <Pin className="size-4" aria-hidden />
            ) : (
              <PinOff className="size-4" aria-hidden />
            )}
            Auto-scroll
          </Button>
          <Button
            variant="outline"
            size="sm"
            onClick={() => void download()}
            disabled={downloading}
          >
            <Download className="size-4" aria-hidden />{" "}
            {downloading ? "Preparing…" : "Download"}
          </Button>
        </div>
      </div>
      {stream.error && <ErrorText>{stream.error}</ErrorText>}
      <div
        ref={scroller}
        className={cn(
          "overflow-auto rounded-md border border-border bg-card font-mono text-xs",
          compact ? "max-h-72" : "max-h-[65vh]",
        )}
        onWheel={(e) => {
          if (e.deltaY < 0 && follow) setFollow(false);
        }}
      >
        {stream.hasOlder && (
          <div className="border-b border-border p-1 text-center">
            <Button
              variant="ghost"
              size="sm"
              onClick={() => void stream.loadOlder()}
            >
              Load older events
            </Button>
          </div>
        )}
        {filtered.length === 0 ? (
          <EmptyState
            className="m-3 font-sans"
            title={
              stream.events.length === 0
                ? "No events yet"
                : "No events match the filters"
            }
            description={
              stream.events.length === 0
                ? "Events appear here in real time as jobs, workers and agents report progress."
                : undefined
            }
          />
        ) : (
          <table className="w-full text-left">
            <caption className="sr-only">Event log</caption>
            <thead className="sticky top-0 bg-background text-[11px] text-muted uppercase">
              <tr>
                <th scope="col" className="w-6" />
                <th scope="col" className="px-2 py-1.5">
                  Time
                </th>
                <th scope="col" className="px-2 py-1.5">
                  Severity
                </th>
                {!compact && (
                  <th scope="col" className="px-2 py-1.5">
                    Agent
                  </th>
                )}
                {!compact && (
                  <th scope="col" className="px-2 py-1.5">
                    Module
                  </th>
                )}
                <th scope="col" className="px-2 py-1.5">
                  Stage
                </th>
                <th scope="col" className="px-2 py-1.5">
                  Message
                </th>
                <th scope="col" className="px-2 py-1.5 text-right">
                  Progress
                </th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((e) => {
                const open = expanded.has(e.eventId);
                const hasMeta =
                  !!e.metadata && Object.keys(e.metadata).length > 0;
                return (
                  <EventRow
                    key={e.eventId}
                    e={e}
                    open={open}
                    hasMeta={hasMeta}
                    compact={compact}
                    onToggle={toggle}
                  />
                );
              })}
            </tbody>
          </table>
        )}
      </div>
      <p className="text-xs text-muted">
        Showing {filtered.length} of {stream.events.length} loaded events
        {filtered.length === MAX_ROWS
          ? ` (latest ${MAX_ROWS}; download for the full log)`
          : ""}
        . Secrets are redacted by the server before events are stored.
      </p>
    </div>
  );
}

function EventRow({
  e,
  open,
  hasMeta,
  compact,
  onToggle,
}: {
  e: PlatformEvent;
  open: boolean;
  hasMeta: boolean;
  compact?: boolean;
  onToggle: (id: string) => void;
}) {
  const cols = compact ? 6 : 8;
  return (
    <>
      <tr className="border-t border-border align-top hover:bg-background">
        <td className="pl-1">
          {hasMeta && (
            <button
              type="button"
              aria-expanded={open}
              aria-label={open ? "Hide metadata" : "Show metadata"}
              onClick={() => onToggle(e.eventId)}
              className="rounded p-0.5 text-muted hover:text-foreground focus-visible:outline-2 focus-visible:outline-primary"
            >
              {open ? (
                <ChevronDown className="size-3.5" aria-hidden />
              ) : (
                <ChevronRight className="size-3.5" aria-hidden />
              )}
            </button>
          )}
        </td>
        <td className="px-2 py-1 whitespace-nowrap text-muted">
          <time dateTime={e.timestamp}>{formatTime(e.timestamp)}</time>
        </td>
        <td className="px-2 py-1">
          <Badge tone={SEVERITY_TONE[e.severity]}>{e.severity}</Badge>
        </td>
        {!compact && (
          <td className="px-2 py-1 whitespace-nowrap">{e.agentId ?? "—"}</td>
        )}
        {!compact && (
          <td className="px-2 py-1 whitespace-nowrap">{e.moduleName ?? "—"}</td>
        )}
        <td className="px-2 py-1 whitespace-nowrap">{humanize(e.stage)}</td>
        <td className="px-2 py-1 font-sans break-words">
          {e.message}
          <span className="ml-2 text-[10px] text-muted">{e.eventType}</span>
        </td>
        <td className="px-2 py-1 text-right tabular-nums">
          {e.progressPercent !== undefined ? `${e.progressPercent}%` : ""}
        </td>
      </tr>
      {open && (
        <tr className="bg-background">
          <td />
          <td colSpan={cols - 1} className="px-2 py-2">
            <pre className="max-h-64 overflow-auto whitespace-pre-wrap">
              {JSON.stringify(e.metadata, null, 2)}
            </pre>
            <p className="mt-1 text-[10px] text-muted">
              #{e.sequenceNumber}
              {e.jobId ? ` · job ${e.jobId}` : ""}
              {e.runId ? ` · run ${e.runId}` : ""}
              {e.correlationId ? ` · correlation ${e.correlationId}` : ""}
            </p>
          </td>
        </tr>
      )}
    </>
  );
}
