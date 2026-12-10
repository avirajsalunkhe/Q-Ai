import { Badge } from "@/components/ui/badge";
import { EmptyState } from "@/components/ui/empty-state";
import { humanize, relativeTime } from "@/lib/format";
import type { EventSeverity, PlatformEvent } from "@/lib/types";

export const SEVERITY_TONE: Record<
  EventSeverity,
  "neutral" | "info" | "warning" | "danger"
> = {
  DEBUG: "neutral",
  INFO: "info",
  WARN: "warning",
  ERROR: "danger",
};

export function ActivityList({ events }: { events: readonly PlatformEvent[] }) {
  if (events.length === 0)
    return (
      <EmptyState
        title="No activity yet"
        description="Job, exploration and execution events appear here as they are recorded."
      />
    );
  return (
    <ol className="divide-y divide-border text-sm">
      {events.map((e) => (
        <li key={e.eventId} className="flex items-start gap-2 py-2">
          <Badge tone={SEVERITY_TONE[e.severity]} className="shrink-0">
            {e.severity}
          </Badge>
          <div className="min-w-0 flex-1">
            <p className="truncate" title={e.message}>
              {e.message}
            </p>
            <p className="text-xs text-muted">
              {humanize(e.stage)} · {e.eventType} ·{" "}
              <time
                dateTime={e.timestamp}
                title={new Date(e.timestamp).toLocaleString()}
              >
                {relativeTime(e.timestamp)}
              </time>
            </p>
          </div>
        </li>
      ))}
    </ol>
  );
}
