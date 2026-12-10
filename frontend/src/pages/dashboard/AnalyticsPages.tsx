import { useState } from "react";
import { Download } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import {
  DailyColumns,
  resultSegments,
  StackedBar,
  Legend,
  TrendColumns,
  StatTile,
} from "@/components/charts";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable } from "@/components/ui/data-table";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText, Select } from "@/components/ui/form";
import {
  compactNumber,
  formatDuration,
  formatNumber,
  formatUsd,
  percent,
} from "@/lib/format";
import {
  percentileText,
  type Basis,
  type Insights,
} from "@/lib/notifications";
import { api } from "@/lib/session";
import type { DashboardOverview, Trends, TrendDay } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { ProjectGate, query, Section } from "./common";

function WindowSelect({
  days,
  onChange,
}: {
  days: number;
  onChange: (d: number) => void;
}) {
  return (
    <Select
      aria-label="Time window"
      value={days}
      onChange={(e) => onChange(Number(e.target.value))}
    >
      <option value={7}>7 days</option>
      <option value={30}>30 days</option>
      <option value={90}>90 days</option>
    </Select>
  );
}

export function hasActivity(days: TrendDay[]): boolean {
  return days.some(
    (d) =>
      d.passed +
        d.failed +
        d.skipped +
        d.flaky +
        d.otherResults +
        d.jobsCreated +
        d.totalTokens >
      0,
  );
}

export function AnalyticsPage() {
  return (
    <ProjectGate permission="report.read">
      {(p) => <Analytics projectId={p.id} />}
    </ProjectGate>
  );
}

function Analytics({ projectId }: { projectId: string }) {
  const [days, setDays] = useState(30);
  const trends = useLoad(
    () =>
      api.get<Trends>(
        `/api/v1/projects/${projectId}/analytics/trends${query({ days })}`,
      ),
    [projectId, days],
  );
  const t = trends.data;
  return (
    <>
      <PageTitle
        title="Analytics"
        description="Daily trends from recorded results, jobs and AI usage (UTC days)."
      >
        <WindowSelect days={days} onChange={setDays} />
      </PageTitle>
      {trends.error && <ErrorText>{trends.error}</ErrorText>}
      {t && !hasActivity(t.days) && (
        <EmptyState
          title="No activity in this window"
          description="Trends appear once jobs run and results are recorded."
          className="mb-4"
        />
      )}
      {t && (
        <div className="grid gap-4 lg:grid-cols-2">
          <Section title="Test results per day" className="lg:col-span-2">
            <TrendColumns days={t.days} />
          </Section>
          <Section title="Jobs created per day">
            <DailyColumns
              points={t.days.map((d) => ({ date: d.date, value: d.jobsCreated }))}
              label="Jobs created"
            />
          </Section>
          <Section title="Failed jobs per day">
            <DailyColumns
              points={t.days.map((d) => ({ date: d.date, value: d.jobsFailed }))}
              label="Failed jobs"
            />
          </Section>
          <Section title="AI tokens per day">
            <DailyColumns
              points={t.days.map((d) => ({ date: d.date, value: d.totalTokens }))}
              label="AI tokens"
              format={compactNumber}
            />
          </Section>
          <Section title="Estimated AI cost per day">
            <DailyColumns
              points={t.days.map((d) => ({ date: d.date, value: d.estimatedCostUsd }))}
              label="Estimated AI cost"
              format={formatUsd}
            />
          </Section>
        </div>
      )}
      <InsightsPanel projectId={projectId} days={days} />
    </>
  );
}

function BasisBadge({ basis }: { basis: Basis }) {
  return (
    <Badge
      tone={basis === "MEASURED" ? "success" : "warning"}
      title={
        basis === "MEASURED"
          ? "From recorded timestamps, outcomes and provider token counts"
          : "Computed from a price table; not an invoice"
      }
    >
      {basis === "MEASURED" ? "Measured" : "Estimated"}
    </Badge>
  );
}

function rateText(rate: number | undefined): string {
  return rate === undefined ? "n/a" : `${rate}%`;
}

/** Durations, browser compatibility, flaky trend, agents, queues and workers; each section states its basis. */
function InsightsPanel({ projectId, days }: { projectId: string; days: number }) {
  const insights = useLoad(
    () =>
      api.get<Insights>(
        `/api/v1/projects/${projectId}/analytics/insights${query({ days })}`,
      ),
    [projectId, days],
  );
  const i = insights.data;
  if (insights.error) return <ErrorText>{insights.error}</ErrorText>;
  if (!i) return null;
  return (
    <div className="mt-4 space-y-4">
      <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
        <StatTile
          label="Run duration"
          value={percentileText(i.runs.runDurationMs, formatDuration)}
          detail={<BasisBadge basis={i.runs.basis} />}
        />
        <StatTile
          label="Test duration"
          value={percentileText(i.runs.testDurationMs, formatDuration)}
          detail={<BasisBadge basis={i.runs.basis} />}
        />
        <StatTile
          label="AI tokens (in / out)"
          value={
            i.ai
              ? `${compactNumber(i.ai.inputTokens)} / ${compactNumber(i.ai.outputTokens)}`
              : "restricted"
          }
          detail={i.ai && <BasisBadge basis={i.ai.basis} />}
        />
        <StatTile
          label="AI cost"
          value={
            i.ai
              ? i.ai.estimatedCostUsd === undefined
                ? "no price data"
                : formatUsd(i.ai.estimatedCostUsd)
              : "restricted"
          }
          detail={i.ai && <BasisBadge basis={i.ai.costBasis} />}
        />
      </div>
      <div className="grid gap-4 lg:grid-cols-2">
        <Section
          title="Browser compatibility"
          action={<BasisBadge basis={i.browsers.basis} />}
        >
          <DataTable
            caption="Browser compatibility"
            rows={i.browsers.engines}
            rowKey={(r) => r.engine}
            empty={{ title: "No results in this window" }}
            columns={[
              { key: "engine", header: "Engine", render: (r) => r.engine },
              { key: "executed", header: "Executed", render: (r) => formatNumber(r.executed) },
              { key: "failed", header: "Failed", render: (r) => formatNumber(r.failed) },
              { key: "flaky", header: "Flaky", render: (r) => formatNumber(r.flaky) },
              { key: "rate", header: "Pass rate", render: (r) => rateText(r.passRate) },
            ]}
          />
        </Section>
        <Section title="Flaky results per day" action={<BasisBadge basis={i.flaky.basis} />}>
          <DailyColumns
            points={i.flaky.days.map((d) => ({ date: d.day, value: d.flakyResults }))}
            label="Flaky results"
          />
          {Object.keys(i.flaky.currentStates).length > 0 && (
            <p className="mt-2 text-xs text-muted">
              Now:{" "}
              {Object.entries(i.flaky.currentStates)
                .map(([state, n]) => `${n} ${state.toLowerCase()}`)
                .join(", ")}
            </p>
          )}
        </Section>
        <Section
          title="Slowest tests"
          className="lg:col-span-2"
          action={<BasisBadge basis={i.slowest.basis} />}
        >
          <DataTable
            caption="Slowest tests"
            rows={i.slowest.tests}
            rowKey={(r) => `${r.path}|${r.title}|${r.engine}`}
            empty={{ title: "No timed results in this window" }}
            columns={[
              { key: "test", header: "Test", render: (r) => <span title={r.path}>{r.title}</span> },
              { key: "engine", header: "Browser", render: (r) => r.engine },
              { key: "n", header: "Results", render: (r) => formatNumber(r.results) },
              { key: "avg", header: "Average", render: (r) => formatDuration(r.avgMs) },
              { key: "max", header: "Max", render: (r) => formatDuration(r.maxMs) },
            ]}
          />
        </Section>
        <Section title="AI agents" action={<BasisBadge basis={i.agents.basis} />}>
          <DataTable
            caption="AI agents"
            rows={i.agents.agents}
            rowKey={(r) => r.agentType}
            empty={{ title: "No agent attempts in this window" }}
            columns={[
              { key: "agent", header: "Agent", render: (r) => r.agentType },
              { key: "attempts", header: "Attempts", render: (r) => `${r.attempts} (${r.failed} failed)` },
              { key: "duration", header: "Duration", render: (r) => percentileText(r.durationMs, formatDuration) },
              {
                key: "tokens",
                header: "Tokens in / out",
                render: (r) => `${compactNumber(r.inputTokens)} / ${compactNumber(r.outputTokens)}`,
              },
            ]}
          />
        </Section>
        <Section title="Queues" action={<BasisBadge basis={i.queues.basis} />}>
          <DataTable
            caption="Queues"
            rows={i.queues.queues}
            rowKey={(r) => r.queue}
            empty={{ title: "No jobs in this window" }}
            columns={[
              { key: "queue", header: "Queue", render: (r) => r.queue },
              {
                key: "jobs",
                header: "Jobs",
                render: (r) => `${r.jobs} (${r.failed} failed, ${r.deadLettered} dead)`,
              },
              { key: "wait", header: "Wait", render: (r) => percentileText(r.waitMs, formatDuration) },
              { key: "run", header: "Run", render: (r) => percentileText(r.runMs, formatDuration) },
            ]}
          />
        </Section>
        <Section
          title="Worker utilization (now)"
          className="lg:col-span-2"
          action={<BasisBadge basis={i.workers.basis} />}
        >
          <DataTable
            caption="Worker utilization"
            rows={i.workers.services}
            rowKey={(r) => r.service}
            empty={{ title: "No workers have reported" }}
            columns={[
              { key: "service", header: "Service", render: (r) => r.service },
              { key: "workers", header: "Workers", render: (r) => `${r.active} active, ${r.stale} stale` },
              { key: "slots", header: "Busy / slots", render: (r) => `${r.activeJobs} / ${r.concurrency}` },
              { key: "util", header: "Utilization", render: (r) => rateText(r.utilization) },
            ]}
          />
        </Section>
      </div>
    </div>
  );
}

/** CSV of the trend days (built from the API response; nothing added). */
export function trendsCsv(days: TrendDay[]): string {
  const header =
    "date,passed,failed,skipped,flaky,error_or_timeout,jobs_created,jobs_failed,total_tokens,estimated_cost_usd";
  const rows = days.map((d) =>
    [
      d.date,
      d.passed,
      d.failed,
      d.skipped,
      d.flaky,
      d.otherResults,
      d.jobsCreated,
      d.jobsFailed,
      d.totalTokens,
      d.estimatedCostUsd,
    ].join(","),
  );
  return [header, ...rows].join("\n") + "\n";
}

export function ReportsPage() {
  return (
    <ProjectGate permission="report.read">
      {(p) => <Reports projectId={p.id} projectName={p.name} />}
    </ProjectGate>
  );
}

function Reports({
  projectId,
  projectName,
}: {
  projectId: string;
  projectName: string;
}) {
  const [days, setDays] = useState(30);
  const overview = useLoad(
    () =>
      api.get<DashboardOverview>(
        `/api/v1/dashboard/overview${query({ projectId, days })}`,
      ),
    [projectId, days],
  );
  const trends = useLoad(
    () =>
      api.get<Trends>(
        `/api/v1/projects/${projectId}/analytics/trends${query({ days })}`,
      ),
    [projectId, days],
  );
  const o = overview.data;
  const r = o?.results;

  function downloadCsv() {
    if (!trends.data) return;
    const blob = new Blob([trendsCsv(trends.data.days)], { type: "text/csv" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `qai-quality-report-${days}d.csv`;
    a.click();
    URL.revokeObjectURL(url);
  }

  return (
    <>
      <PageTitle
        title="Reports"
        description={`Quality summary for ${projectName}, last ${days} days.`}
      >
        <WindowSelect days={days} onChange={setDays} />
        <Button
          variant="outline"
          size="sm"
          onClick={downloadCsv}
          disabled={!trends.data}
        >
          <Download className="size-4" aria-hidden /> CSV
        </Button>
        <Button variant="outline" size="sm" onClick={() => window.print()}>
          Print
        </Button>
      </PageTitle>
      {(overview.error || trends.error) && (
        <ErrorText>{overview.error ?? trends.error}</ErrorText>
      )}
      {o && (
        <div className="space-y-4">
          <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
            <StatTile label="Results" value={r ? formatNumber(r.total) : "—"} />
            <StatTile
              label="Pass rate"
              value={
                r && r.total > 0 ? `${percent(r.passed, r.total)}%` : "n/a"
              }
            />
            <StatTile label="Failed" value={r ? formatNumber(r.failed) : "—"} />
            <StatTile label="Flaky" value={r ? formatNumber(r.flaky) : "—"} />
          </div>
          <Section title="Result distribution">
            {!r || r.total === 0 ? (
              <EmptyState
                title="No results in this window"
                description="Execution results are summarised here after test runs."
              />
            ) : (
              <div className="space-y-2">
                <StackedBar label="Results" segments={resultSegments(r)} />
                <Legend items={resultSegments(r)} />
              </div>
            )}
          </Section>
          {trends.data && hasActivity(trends.data.days) && (
            <Section title="Daily results">
              <TrendColumns days={trends.data.days} />
            </Section>
          )}
        </div>
      )}
    </>
  );
}
