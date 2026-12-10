import { useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { resultSegments, StackedBar } from "@/components/charts";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Select } from "@/components/ui/form";
import {
  formatDateTime,
  formatDuration,
  humanize,
  relativeTime,
} from "@/lib/format";
import { api } from "@/lib/session";
import type {
  ExecutionResultSummary,
  ExecutionRunSummary,
  JobState,
  Page,
} from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { JobList } from "./JobList";
import { LogView } from "./LogView";
import {
  JobStateBadge,
  ProjectGate,
  query,
  Section,
  StatusBadge,
} from "./common";

const STATES: JobState[] = [
  "QUEUED",
  "RUNNING",
  "PAUSED",
  "CANCELLING",
  "CANCELLED",
  "SUCCEEDED",
  "PARTIALLY_SUCCEEDED",
  "FAILED",
];

/** Test Execution: execution jobs in flight and their live log. */
export function ExecutionPage() {
  return (
    <ProjectGate permission="execution.read">
      {(p) => <Execution projectId={p.id} />}
    </ProjectGate>
  );
}

function Execution({ projectId }: { projectId: string }) {
  const [jobId, setJobId] = useState<string | null>(null);
  return (
    <>
      <PageTitle
        title="Test execution"
        description="Execution jobs for this project. Runs start from published manifests once the execution engine is connected."
      />
      <div className="space-y-4">
        <Section title="Execution jobs">
          <JobList
            projectId={projectId}
            family="execution"
            selectedId={jobId}
            onSelect={(j) => setJobId(j.job.id)}
            emptyText="No execution has been requested in this project yet."
          />
        </Section>
        {jobId && (
          <Section title={`Live log · job ${jobId.slice(0, 8)}`}>
            <LogView key={jobId} projectId={projectId} jobId={jobId} compact />
          </Section>
        )}
      </div>
    </>
  );
}

/** Execution History: completed and running runs with per-result drill-down. */
export function HistoryPage() {
  return (
    <ProjectGate permission="execution.read">
      {(p) => <History projectId={p.id} />}
    </ProjectGate>
  );
}

function History({ projectId }: { projectId: string }) {
  const [state, setState] = useState("");
  const [page, setPage] = useState(0);
  const [run, setRun] = useState<ExecutionRunSummary | null>(null);
  const runs = useLoad(
    () =>
      api.get<Page<ExecutionRunSummary>>(
        `/api/v1/projects/${projectId}/execution-runs${query({ state, page, size: 20 })}`,
      ),
    [projectId, state, page],
  );
  return (
    <>
      <PageTitle title="Execution history">
        <Select
          aria-label="Run state"
          value={state}
          onChange={(e) => {
            setPage(0);
            setState(e.target.value);
          }}
        >
          <option value="">All states</option>
          {STATES.map((s) => (
            <option key={s} value={s}>
              {humanize(s)}
            </option>
          ))}
        </Select>
      </PageTitle>
      <div className="space-y-4">
        <DataTable
          caption="Execution runs"
          rows={runs.data?.items ?? null}
          loading={runs.loading}
          error={runs.error}
          rowKey={(r) => r.id}
          selectedKey={run?.id}
          onRowClick={setRun}
          empty={{
            title: "No execution runs yet",
            description: "Runs are recorded here once tests execute.",
          }}
          columns={[
            {
              key: "created",
              header: "Started",
              sortValue: (r) => r.createdAt,
              render: (r) => (
                <span title={formatDateTime(r.createdAt)}>
                  {relativeTime(r.createdAt)}
                </span>
              ),
            },
            {
              key: "state",
              header: "State",
              render: (r) => <JobStateBadge state={r.state} />,
            },
            {
              key: "trigger",
              header: "Trigger",
              render: (r) => humanize(r.trigger),
            },
            {
              key: "results",
              header: "Results",
              render: (r) =>
                r.total === 0 ? (
                  <span className="text-xs text-muted">no results</span>
                ) : (
                  <div className="w-40">
                    <StackedBar
                      label="Run results"
                      segments={resultSegments({
                        total: r.total,
                        passed: r.passed,
                        failed: r.failed,
                        skipped: r.skipped,
                        flaky: r.flaky,
                        error: 0,
                        timedOut: 0,
                      })}
                    />
                  </div>
                ),
            },
            {
              key: "pass",
              header: "Passed",
              sortValue: (r) => r.passed,
              render: (r) => `${r.passed}/${r.total}`,
              className: "text-right",
            },
            {
              key: "dur",
              header: "Duration",
              render: (r) =>
                r.startedAt && r.finishedAt
                  ? formatDuration(
                      new Date(r.finishedAt).getTime() -
                        new Date(r.startedAt).getTime(),
                    )
                  : "—",
            },
          ]}
          footer={
            runs.data && (
              <Pagination
                page={runs.data.page}
                size={runs.data.size}
                total={runs.data.total}
                onPage={setPage}
              />
            )
          }
        />
        {run && <RunResults projectId={projectId} run={run} />}
      </div>
    </>
  );
}

function RunResults({
  projectId,
  run,
}: {
  projectId: string;
  run: ExecutionRunSummary;
}) {
  const [status, setStatus] = useState("");
  const [page, setPage] = useState(0);
  const results = useLoad(
    () =>
      api.get<Page<ExecutionResultSummary>>(
        `/api/v1/projects/${projectId}/execution-runs/${run.id}/results${query({ status, page, size: 25 })}`,
      ),
    [projectId, run.id, status, page],
  );
  return (
    <Section
      title={`Run ${run.id.slice(0, 8)} results`}
      action={
        <Select
          aria-label="Result status"
          value={status}
          onChange={(e) => {
            setPage(0);
            setStatus(e.target.value);
          }}
        >
          <option value="">All results</option>
          {["PASSED", "FAILED", "SKIPPED", "FLAKY", "ERROR", "TIMED_OUT"].map(
            (s) => (
              <option key={s} value={s}>
                {humanize(s)}
              </option>
            ),
          )}
        </Select>
      }
    >
      <DataTable
        caption="Execution results"
        rows={results.data?.items ?? null}
        loading={results.loading}
        error={results.error}
        rowKey={(r) => r.id}
        empty={{
          title: "No results",
          description: "This run has no recorded results for the filter.",
        }}
        columns={[
          {
            key: "status",
            header: "Status",
            render: (r) => <StatusBadge status={r.status} />,
          },
          {
            key: "script",
            header: "Script",
            render: (r) => (
              <span className="font-mono text-xs">
                {r.testScriptId.slice(0, 8)}
              </span>
            ),
          },
          {
            key: "browser",
            header: "Browser",
            render: (r) => (r.browser ? humanize(r.browser) : "—"),
          },
          { key: "attempt", header: "Attempt", render: (r) => r.attempt },
          {
            key: "dur",
            header: "Duration",
            sortValue: (r) => r.durationMs ?? 0,
            render: (r) =>
              r.durationMs !== undefined ? formatDuration(r.durationMs) : "—",
          },
        ]}
        footer={
          results.data && (
            <Pagination
              page={results.data.page}
              size={results.data.size}
              total={results.data.total}
              onPage={setPage}
            />
          )
        }
      />
    </Section>
  );
}
