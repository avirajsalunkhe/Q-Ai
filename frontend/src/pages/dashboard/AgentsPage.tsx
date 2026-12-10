import { useEffect } from "react";
import { RefreshCw } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable } from "@/components/ui/data-table";
import { Unavailable } from "@/components/ui/empty-state";
import { ErrorText } from "@/components/ui/form";
import {
  compactNumber,
  formatDateTime,
  formatDuration,
  formatUsd,
  humanize,
  relativeTime,
} from "@/lib/format";
import { api } from "@/lib/session";
import type { AgentMonitor } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { JobStateBadge, ProjectGate, Section } from "./common";

const REFRESH_MS = 15_000;

export function AgentsPage() {
  return (
    <ProjectGate permission="project.read">
      {(p) => <Agents projectId={p.id} />}
    </ProjectGate>
  );
}

/** Agent monitoring: only what workers and agent tasks actually report. Missing metrics are labelled. */
function Agents({ projectId }: { projectId: string }) {
  const m = useLoad(
    () => api.get<AgentMonitor>(`/api/v1/projects/${projectId}/agents/monitor`),
    [projectId],
  );
  const { reload } = m;
  useEffect(() => {
    const t = window.setInterval(() => {
      if (document.visibilityState === "visible") reload();
    }, REFRESH_MS);
    return () => window.clearInterval(t);
  }, [reload]);
  const d = m.data;
  const unavailable = new Map(
    d?.unavailable.map((u) => [u.metric, u.reason]) ?? [],
  );
  const tokenReason = unavailable.get("agent.tokens");

  return (
    <>
      <PageTitle
        title="AI agents"
        description={
          d
            ? `Updated ${relativeTime(d.generatedAt)} · refreshes every 15 s`
            : undefined
        }
      >
        <Button
          variant="outline"
          size="sm"
          onClick={reload}
          disabled={m.loading}
          aria-label="Refresh"
        >
          <RefreshCw className="size-4" aria-hidden />
        </Button>
      </PageTitle>
      {m.error && <ErrorText>{m.error}</ErrorText>}
      {d && (
        <div className="space-y-4">
          <Section title="Agent tasks">
            <DataTable
              caption="Agent tasks"
              rows={d.agents}
              rowKey={(a) => a.taskId}
              empty={{
                title: "No agent tasks",
                description:
                  "AI agents record a task per step they run. None have run in this project.",
              }}
              columns={[
                {
                  key: "agent",
                  header: "Agent",
                  render: (a) => (
                    <span className="font-medium">{humanize(a.agentType)}</span>
                  ),
                },
                {
                  key: "state",
                  header: "Status",
                  render: (a) => <JobStateBadge state={a.state} />,
                },
                {
                  key: "task",
                  header: "Current task",
                  render: (a) => (
                    <span>
                      {humanize(a.kind)}
                      {unavailable.has("agent.currentStep") && (
                        <span className="block">
                          <Unavailable
                            reason={
                              unavailable.get("agent.currentStep") ??
                              "not reported"
                            }
                          />
                        </span>
                      )}
                    </span>
                  ),
                },
                {
                  key: "dur",
                  header: "Duration",
                  sortValue: (a) => a.durationMs,
                  render: (a) => formatDuration(a.durationMs),
                },
                {
                  key: "retry",
                  header: "Retries",
                  render: (a) =>
                    `${a.retryCount} (attempt ${a.attempt}/${a.maxAttempts})`,
                },
                {
                  key: "model",
                  header: "Provider / model",
                  render: (a) =>
                    a.provider ? (
                      <span className="text-xs">
                        {a.provider}
                        {a.model && (
                          <span className="text-muted block font-mono">
                            {a.model}
                          </span>
                        )}
                      </span>
                    ) : (
                      <span className="text-muted">—</span>
                    ),
                },
                {
                  key: "tokens",
                  header: "Tokens",
                  render: (a) =>
                    a.totalTokens !== undefined ? (
                      <span>
                        {compactNumber(a.totalTokens)}
                        {a.estimatedCostUsd !== undefined && (
                          <span className="text-muted">
                            {" "}
                            · {formatUsd(a.estimatedCostUsd)}
                          </span>
                        )}
                      </span>
                    ) : (
                      <Unavailable reason={tokenReason ?? "not reported"} />
                    ),
                },
                {
                  key: "last",
                  header: "Last activity",
                  sortValue: (a) => a.lastActivityAt,
                  render: (a) => (
                    <span title={formatDateTime(a.lastActivityAt)}>
                      {relativeTime(a.lastActivityAt)}
                    </span>
                  ),
                },
              ]}
            />
          </Section>
          <div className="grid gap-4 lg:grid-cols-2">
            <Section title="Queues">
              <DataTable
                caption="Queue state"
                rows={d.queues}
                rowKey={(q) => q.queue}
                empty={{
                  title: "No queued work",
                  description:
                    "No jobs of this project are waiting or running.",
                }}
                columns={[
                  {
                    key: "q",
                    header: "Queue",
                    render: (q) => (
                      <span className="font-mono text-xs">{q.queue}</span>
                    ),
                  },
                  {
                    key: "queued",
                    header: "Queued",
                    render: (q) => q.queued,
                    className: "text-right",
                  },
                  {
                    key: "running",
                    header: "Running",
                    render: (q) => q.running,
                    className: "text-right",
                  },
                  {
                    key: "paused",
                    header: "Paused",
                    render: (q) => q.paused,
                    className: "text-right",
                  },
                  {
                    key: "oldest",
                    header: "Oldest queued",
                    render: (q) => relativeTime(q.oldestQueuedAt),
                  },
                ]}
              />
            </Section>
            <Section title="Workers">
              {unavailable.has("workers") ? (
                <Unavailable
                  reason={unavailable.get("workers") ?? "restricted"}
                />
              ) : (
                <DataTable
                  caption="Workers"
                  rows={d.workers}
                  rowKey={(w) => w.workerId}
                  empty={{
                    title: "No workers connected",
                    description: "Start a worker service to process jobs.",
                  }}
                  columns={[
                    { key: "svc", header: "Service", render: (w) => w.service },
                    {
                      key: "status",
                      header: "Status",
                      render: (w) => (
                        <Badge
                          tone={w.status === "ACTIVE" ? "success" : "warning"}
                        >
                          {humanize(w.status)}
                        </Badge>
                      ),
                    },
                    {
                      key: "load",
                      header: "Load",
                      render: (w) => `${w.activeJobs}/${w.concurrency}`,
                    },
                    {
                      key: "types",
                      header: "Job types",
                      render: (w) => (
                        <span className="text-xs">
                          {w.jobTypes?.join(", ") || "any"}
                        </span>
                      ),
                    },
                    {
                      key: "hb",
                      header: "Heartbeat",
                      render: (w) => relativeTime(w.lastHeartbeatAt),
                    },
                  ]}
                />
              )}
              {(unavailable.has("worker.cpu") ||
                unavailable.has("worker.memory")) && (
                <p className="mt-2">
                  <Unavailable reason="workers do not report CPU or memory usage" />
                </p>
              )}
            </Section>
          </div>
        </div>
      )}
    </>
  );
}
