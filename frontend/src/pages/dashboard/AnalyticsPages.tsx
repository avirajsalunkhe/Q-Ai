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
import { Button } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText, Select } from "@/components/ui/form";
import { compactNumber, formatNumber, formatUsd, percent } from "@/lib/format";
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
    </>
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
