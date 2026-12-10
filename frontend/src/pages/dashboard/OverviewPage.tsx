import { useState } from "react";
import { RefreshCw } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import {
  BarList,
  ChartTable,
  Legend,
  RESULT_LEGEND,
  Meter,
  resultSegments,
  StackedBar,
  StatTile,
} from "@/components/charts";
import { Button } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText, Select } from "@/components/ui/form";
import {
  compactNumber,
  formatNumber,
  formatUsd,
  humanize,
  percent,
} from "@/lib/format";
import { api } from "@/lib/session";
import type { DashboardOverview } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ActivityList } from "./ActivityList";
import { query, Section } from "./common";

/** Overview: every number comes from /api/v1/dashboard/overview (MySQL); nothing is estimated client-side. */
export function OverviewPage() {
  const { project } = useProject();
  const [scope, setScope] = useState<"project" | "all">("project");
  const [days, setDays] = useState(30);
  const projectId = scope === "project" ? project?.id : undefined;
  const data = useLoad(
    () =>
      api.get<DashboardOverview>(
        `/api/v1/dashboard/overview${query({ projectId, days })}`,
      ),
    [projectId, days],
  );
  const o = data.data;

  return (
    <>
      <PageTitle
        title="Overview"
        description={
          o
            ? `Generated ${new Date(o.generatedAt).toLocaleTimeString()} · last ${o.windowDays} days`
            : undefined
        }
      >
        <Select
          aria-label="Scope"
          value={scope}
          onChange={(e) => setScope(e.target.value as "project" | "all")}
        >
          <option value="project" disabled={!project}>
            {project ? project.name : "Selected project"}
          </option>
          <option value="all">All my projects</option>
        </Select>
        <Select
          aria-label="Time window"
          value={days}
          onChange={(e) => setDays(Number(e.target.value))}
        >
          <option value={7}>7 days</option>
          <option value={30}>30 days</option>
          <option value={90}>90 days</option>
        </Select>
        <Button
          variant="outline"
          size="sm"
          onClick={data.reload}
          disabled={data.loading}
          aria-label="Refresh"
        >
          <RefreshCw className="size-4" aria-hidden />
        </Button>
      </PageTitle>
      {data.error && <ErrorText>{data.error}</ErrorText>}
      {!o && data.loading && (
        <p className="text-sm text-muted">Loading metrics…</p>
      )}
      {o && <OverviewBody o={o} />}
    </>
  );
}

function OverviewBody({ o }: { o: DashboardOverview }) {
  const restricted = new Map(o.restricted.map((r) => [r.section, r.reason]));
  const r = o.results;
  const totalJobs =
    o.activeJobs.exploration + o.activeJobs.generation + o.activeJobs.execution;
  return (
    <div className="space-y-4">
      {o.projectIds.length === 0 && (
        <EmptyState
          title="No projects in scope"
          description="Create a project or get added to one; the dashboard then shows its real metrics."
        />
      )}
      <div className="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-6">
        <StatTile
          label="Projects"
          value={formatNumber(o.projects.total)}
          detail={`${o.projects.active} active · ${o.projects.archived} archived`}
        />
        <StatTile label="Modules" value={formatNumber(o.modules.total)} />
        <StatTile
          label="Test cases"
          value={o.testCases ? formatNumber(o.testCases.total) : "—"}
          detail={o.testCases ? undefined : restricted.get("testCases")}
        />
        <StatTile
          label="Published scripts"
          value={o.scripts ? formatNumber(o.scripts.published) : "—"}
          detail={
            o.scripts
              ? `of ${formatNumber(o.scripts.total)} scripts`
              : restricted.get("scripts")
          }
        />
        <StatTile
          label="Active jobs"
          value={formatNumber(totalJobs)}
          detail={`${o.activeJobs.exploration} exploration · ${o.activeJobs.generation} generation · ${o.activeJobs.execution} execution`}
        />
        <StatTile
          label="AI tokens (month)"
          value={o.aiUsage ? compactNumber(o.aiUsage.totalTokens) : "—"}
          detail={
            o.aiUsage
              ? `${formatUsd(o.aiUsage.estimatedCostUsd)} estimated`
              : restricted.get("aiUsage")
          }
        />
      </div>

      <div className="grid gap-4 lg:grid-cols-2">
        <Section title={`Test results (${o.windowDays} days)`}>
          {!r ? (
            <EmptyState
              title="Restricted"
              description={restricted.get("results")}
            />
          ) : r.total === 0 ? (
            <EmptyState
              title="No test results yet"
              description="Results appear after the first execution run."
            />
          ) : (
            <div className="space-y-3">
              <p className="text-sm">
                <span className="text-2xl font-semibold tabular-nums">
                  {percent(r.passed, r.total)}%
                </span>{" "}
                <span className="text-muted">
                  pass rate across {formatNumber(r.total)} results
                </span>
              </p>
              <StackedBar label="Results" segments={resultSegments(r)} />
              <Legend items={resultSegments(r)} />
              <ChartTable
                caption="Test results"
                headers={["Result", "Count"]}
                rows={resultSegments(r).map((s) => [s.label, s.value])}
              />
            </div>
          )}
        </Section>

        <Section title="Browser-wise results">
          {o.browsers.length === 0 ? (
            <EmptyState
              title="No browser results yet"
              description="Each execution result records its browser."
            />
          ) : (
            <div className="space-y-3">
              {o.browsers.map((b) => (
                <div key={b.browser}>
                  <div className="flex justify-between text-xs">
                    <span className="font-medium">{humanize(b.browser)}</span>
                    <span className="text-muted tabular-nums">
                      {formatNumber(b.counts.passed)}/
                      {formatNumber(b.counts.total)} passed
                    </span>
                  </div>
                  <StackedBar
                    label={b.browser}
                    segments={resultSegments(b.counts)}
                  />
                </div>
              ))}
              <Legend items={RESULT_LEGEND} />
            </div>
          )}
        </Section>

        <Section title="Test cases by category">
          {!o.testCases ? (
            <EmptyState
              title="Restricted"
              description={restricted.get("testCases")}
            />
          ) : o.testCases.byCategory.length === 0 ? (
            <EmptyState
              title="No test cases yet"
              description="Test cases are designed from explored modules by AI generation."
            />
          ) : (
            <BarList
              caption="Test cases by category"
              items={o.testCases.byCategory.map((c) => ({
                key: c.category,
                label: humanize(c.category),
                value: c.count,
              }))}
            />
          )}
        </Section>

        <Section title="Coverage">
          <div className="space-y-4">
            <Meter
              label="Modules with test cases"
              value={percent(
                o.coverage.modulesWithTests,
                o.coverage.modulesTotal,
              )}
              detail={`${o.coverage.modulesWithTests} of ${o.coverage.modulesTotal} modules`}
            />
            <Meter
              label="Test cases with scripts"
              value={percent(
                o.coverage.casesWithScripts,
                o.coverage.casesTotal,
              )}
              detail={`${o.coverage.casesWithScripts} of ${o.coverage.casesTotal} test cases`}
            />
            <Meter
              label="Pages mapped to modules"
              value={percent(o.coverage.pagesMapped, o.coverage.pagesTotal)}
              detail={`${o.coverage.pagesMapped} of ${o.coverage.pagesTotal} discovered pages`}
            />
          </div>
        </Section>

        <Section title="AI usage this month">
          {!o.aiUsage ? (
            <EmptyState
              title="Restricted"
              description={restricted.get("aiUsage")}
            />
          ) : o.aiUsage.byModel.length === 0 ? (
            <EmptyState
              title="No AI requests yet"
              description="Token usage and estimated cost are recorded per AI request."
            />
          ) : (
            <div className="space-y-3 text-sm">
              <p>
                {formatNumber(o.aiUsage.inputTokens)} input ·{" "}
                {formatNumber(o.aiUsage.outputTokens)} output tokens
                {o.aiUsage.tokenLimit
                  ? ` · limit ${compactNumber(o.aiUsage.tokenLimit)}`
                  : ""}
              </p>
              <ChartTable
                caption="AI usage by model"
                headers={["Model", "Requests", "Tokens", "Est. cost (USD)"]}
                rows={o.aiUsage.byModel.map((m) => [
                  `${m.provider}/${m.model}`,
                  m.requests,
                  m.totalTokens,
                  m.estimatedCostUsd.toFixed(4),
                ])}
              />
            </div>
          )}
        </Section>

        <Section title="Recent activity">
          <ActivityList events={o.recentActivity} />
        </Section>
      </div>
    </div>
  );
}
