import { useState } from "react";
import { Link } from "react-router-dom";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Checkbox, ErrorText, Select } from "@/components/ui/form";
import { formatDateTime, humanize } from "@/lib/format";
import { api } from "@/lib/session";
import type {
  CoverageCount,
  CoverageReport,
  TraceTarget,
  TraceabilityRow,
} from "@/lib/testcases";
import type { Page } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { ProjectGate, Section, query } from "./common";
import { CaseStatusBadge } from "./TestCaseDetail";
import { TestCaseTabs } from "./TestCasesPage";

export function CoveragePage() {
  return (
    <ProjectGate permission="generation.read">
      {(p) => <Coverage projectId={p.id} />}
    </ProjectGate>
  );
}

/** "covered of total" with the share; no percentage is shown for an empty set (nothing to cover is not 100%). */
export function coverageText(c: CoverageCount): string {
  if (c.total === 0) return "none recorded";
  return `${c.covered} of ${c.total} (${Math.floor((c.covered / c.total) * 100)}%)`;
}

function Stat({ label, value }: { label: string; value: string | number }) {
  return (
    <div>
      <dt className="text-xs text-muted">{label}</dt>
      <dd className="text-sm font-medium">{value}</dd>
    </div>
  );
}

function GapList({
  title,
  items,
  total,
}: {
  title: string;
  items: TraceTarget[];
  total: number;
}) {
  return (
    <div>
      <p className="mb-1 text-sm font-medium">
        {title} (
        {total > items.length ? `${items.length} of ${total}` : items.length})
      </p>
      {items.length ? (
        <ul className="space-y-0.5 text-xs">
          {items.map((g) => (
            <li key={g.id}>
              {g.label}
              {g.detail && <span className="ml-1 text-muted">{g.detail}</span>}
            </li>
          ))}
        </ul>
      ) : (
        <p className="text-xs text-muted">None</p>
      )}
    </div>
  );
}

const VIEWS = [
  "requirements",
  "pages",
  "elements",
  "endpoints",
  "modules",
] as const;

function Coverage({ projectId }: { projectId: string }) {
  const base = `/api/v1/projects/${projectId}`;
  const report = useLoad(
    () => api.get<CoverageReport>(`${base}/coverage`),
    [base],
  );
  const [view, setView] = useState<(typeof VIEWS)[number]>("requirements");
  const [uncovered, setUncovered] = useState(false);
  const [page, setPage] = useState(0);
  const matrix = useLoad(
    () =>
      api.get<Page<TraceabilityRow>>(
        `${base}/traceability${query({ view, uncovered, page, size: 25 })}`,
      ),
    [base, view, uncovered, page],
  );
  const r = report.data;
  return (
    <>
      <PageTitle
        title="Coverage & traceability"
        description="What the test cases cover, measured separately against discovered evidence, requirements and automation."
      />
      <TestCaseTabs />
      {report.error && <ErrorText>{report.error}</ErrorText>}
      {r && (
        <>
          <p
            className="mb-4 rounded-md border border-border bg-card p-3 text-sm"
            role="note"
          >
            {r.statement}
          </p>
          <div className="grid gap-4 lg:grid-cols-3">
            <Section title="Discovered coverage">
              <dl className="grid grid-cols-2 gap-3">
                <Stat
                  label="Modules with cases"
                  value={coverageText(r.discovered.modules)}
                />
                <Stat
                  label="Pages with cases"
                  value={coverageText(r.discovered.pages)}
                />
                <Stat
                  label="Elements with cases"
                  value={coverageText(r.discovered.elements)}
                />
                <Stat
                  label="Endpoints with cases"
                  value={coverageText(r.discovered.endpoints)}
                />
              </dl>
            </Section>
            <Section title="Requirements coverage">
              <dl className="grid grid-cols-2 gap-3">
                <Stat
                  label="Approved requirements with cases"
                  value={coverageText(r.requirements)}
                />
                <Stat
                  label="Awaiting approval (not counted)"
                  value={r.requirements.proposed}
                />
              </dl>
            </Section>
            <Section title="Automation coverage">
              <dl className="grid grid-cols-2 gap-3">
                <Stat label="Live test cases" value={r.automation.cases} />
                <Stat
                  label="With a linked script"
                  value={coverageText({
                    total: r.automation.cases,
                    covered: r.automation.withScripts,
                  })}
                />
                {Object.entries(r.automation.byStatus).map(([s, n]) => (
                  <Stat key={s} label={humanize(s)} value={n} />
                ))}
              </dl>
            </Section>
          </div>
          <Section title="Known gaps" className="mt-4">
            <div className="mb-3 flex flex-wrap gap-2 text-sm">
              <Badge tone={r.gaps.unverifiedCases ? "warning" : "neutral"}>
                {r.gaps.unverifiedCases} cases rest on assumptions only
              </Badge>
              <Badge tone={r.gaps.blockedCases ? "danger" : "neutral"}>
                {r.gaps.blockedCases} blocked cases
              </Badge>
              <span className="text-xs text-muted">
                Computed {formatDateTime(r.generatedAt)}
              </span>
            </div>
            <div className="grid gap-4 md:grid-cols-3">
              <GapList
                title="Pages without cases"
                items={r.gaps.pagesWithoutCases}
                total={r.discovered.pages.total - r.discovered.pages.covered}
              />
              <GapList
                title="Endpoints without cases"
                items={r.gaps.endpointsWithoutCases}
                total={
                  r.discovered.endpoints.total - r.discovered.endpoints.covered
                }
              />
              <GapList
                title="Requirements without cases"
                items={r.gaps.requirementsWithoutCases}
                total={r.requirements.total - r.requirements.covered}
              />
            </div>
          </Section>
        </>
      )}
      <Section
        title="Traceability matrix"
        className="mt-4"
        action={
          <div className="flex items-center gap-3">
            <Select
              aria-label="View"
              value={view}
              onChange={(e) => {
                setPage(0);
                setView(e.target.value as (typeof VIEWS)[number]);
              }}
              className="h-8 w-auto text-xs"
            >
              {VIEWS.map((v) => (
                <option key={v} value={v}>
                  {humanize(v)}
                </option>
              ))}
            </Select>
            <Checkbox
              label="Only without cases"
              checked={uncovered}
              onChange={(e) => {
                setPage(0);
                setUncovered(e.target.checked);
              }}
            />
          </div>
        }
      >
        <DataTable
          caption="Traceability matrix"
          rows={matrix.data?.items ?? null}
          loading={matrix.loading}
          error={matrix.error}
          rowKey={(row) => row.target.id}
          empty={{
            title: "Nothing to trace",
            description:
              "Explore the application or upload requirements first.",
          }}
          columns={[
            {
              key: "target",
              header: humanize(view),
              render: (row) => (
                <div>
                  <div>{row.target.label}</div>
                  {row.target.detail && (
                    <div className="text-xs text-muted">
                      {row.target.detail}
                    </div>
                  )}
                </div>
              ),
            },
            {
              key: "cases",
              header: "Test cases",
              render: (row) =>
                row.testCases.length ? (
                  <div className="flex flex-wrap gap-1">
                    {row.testCases.slice(0, 12).map((c) => (
                      <Link
                        key={c.id}
                        to={`/test-cases?case=${c.id}`}
                        className="inline-flex items-center gap-1 text-xs underline"
                      >
                        {c.key} <CaseStatusBadge status={c.status} />
                      </Link>
                    ))}
                    {row.testCases.length > 12 && (
                      <span className="text-xs text-muted">
                        +{row.testCases.length - 12}
                      </span>
                    )}
                  </div>
                ) : (
                  <span className="text-xs text-warning">No test case</span>
                ),
            },
            {
              key: "scripts",
              header: "Scripts",
              render: (row) => row.scripts,
              className: "text-right",
            },
          ]}
          footer={
            matrix.data && (
              <Pagination
                page={matrix.data.page}
                size={matrix.data.size}
                total={matrix.data.total}
                onPage={setPage}
              />
            )
          }
        />
      </Section>
    </>
  );
}
