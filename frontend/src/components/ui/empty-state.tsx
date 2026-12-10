import type { ReactNode } from "react";
import { Inbox } from "lucide-react";
import { cn } from "@/lib/utils";

/** Shown when a section has no data yet: says so plainly and, where possible, what produces the data. */
export function EmptyState({
  title,
  description,
  action,
  className,
}: {
  title: string;
  description?: ReactNode;
  action?: ReactNode;
  className?: string;
}) {
  return (
    <div
      className={cn(
        "flex flex-col items-center gap-2 rounded-md border border-dashed border-border px-4 py-8 text-center",
        className,
      )}
    >
      <Inbox className="size-6 text-muted" aria-hidden />
      <p className="text-sm font-medium">{title}</p>
      {description && (
        <div className="max-w-md text-sm text-muted">{description}</div>
      )}
      {action}
    </div>
  );
}

/** A metric the platform does not collect (yet): labelled, never estimated. */
export function Unavailable({ reason }: { reason: string }) {
  return (
    <span className="text-xs text-muted italic" title={reason}>
      Not available - {reason}
    </span>
  );
}
