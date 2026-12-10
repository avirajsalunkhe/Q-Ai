import type { ReactNode } from "react";
import { Link } from "react-router-dom";
import { Badge } from "@/components/ui/badge";
import { EmptyState } from "@/components/ui/empty-state";
import type { JobState, Project } from "@/lib/types";
import { humanize } from "@/lib/format";
import { useProject } from "@/project/ProjectContext";

/**
 * Renders children only for a selected project in which the user holds `permission`; otherwise explains
 * why the page is empty. The API enforces the same permission.
 */
export function ProjectGate({
  permission,
  children,
}: {
  permission: string;
  children: (project: Project) => ReactNode;
}) {
  const { project, permissions, loading, error } = useProject();
  if (loading) return <p className="text-sm text-muted">Loading project…</p>;
  if (!project)
    return (
      <EmptyState
        title="No project selected"
        description={
          error ?? "Create a project or ask an administrator to add you to one."
        }
        action={
          <Link to="/projects" className="text-sm text-primary underline">
            Go to projects
          </Link>
        }
      />
    );
  if (permissions.size === 0)
    return <p className="text-sm text-muted">Loading permissions…</p>;
  if (!permissions.has(permission))
    return (
      <EmptyState
        title="Not available with your role"
        description={`This section needs the "${permission}" permission in ${project.name}.`}
      />
    );
  return <>{children(project)}</>;
}

type Tone = "success" | "warning" | "danger" | "neutral" | "info";

const JOB_TONES: Record<JobState, Tone> = {
  QUEUED: "info",
  RUNNING: "info",
  PAUSED: "warning",
  CANCELLING: "warning",
  CANCELLED: "neutral",
  SUCCEEDED: "success",
  PARTIALLY_SUCCEEDED: "warning",
  FAILED: "danger",
};

export function JobStateBadge({ state }: { state: JobState }) {
  return <Badge tone={JOB_TONES[state] ?? "neutral"}>{humanize(state)}</Badge>;
}

const RESULT_TONES: Record<string, Tone> = {
  PASSED: "success",
  FAILED: "danger",
  ERROR: "danger",
  TIMED_OUT: "danger",
  FLAKY: "warning",
  SKIPPED: "neutral",
};

export function StatusBadge({ status }: { status: string }) {
  return (
    <Badge tone={RESULT_TONES[status] ?? "neutral"}>{humanize(status)}</Badge>
  );
}

export function Section({
  title,
  action,
  children,
  className,
}: {
  title: string;
  action?: ReactNode;
  children: ReactNode;
  className?: string;
}) {
  return (
    <section
      className={`rounded-lg border border-border bg-card p-4 ${className ?? ""}`}
      aria-label={title}
    >
      <div className="mb-3 flex items-center justify-between gap-2">
        <h2 className="text-sm font-semibold">{title}</h2>
        {action}
      </div>
      {children}
    </section>
  );
}

/** Builds a query string, skipping empty values. */
export function query(
  params: Record<string, string | number | boolean | undefined | null>,
): string {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== "") q.set(k, String(v));
  }
  const s = q.toString();
  return s ? `?${s}` : "";
}
