import { useState } from "react";
import { useSearchParams } from "react-router-dom";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Input, Select } from "@/components/ui/form";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import { TEST_CATEGORIES, type Page, type TestCaseSummary } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { ProjectGate, query } from "./common";

export function TestCasesPage() {
  return (
    <ProjectGate permission="generation.read">
      {(p) => <TestCases projectId={p.id} />}
    </ProjectGate>
  );
}

const PRIORITY_TONE = {
  P0: "danger",
  P1: "warning",
  P2: "info",
  P3: "neutral",
} as const;

function TestCases({ projectId }: { projectId: string }) {
  const [search, setSearch] = useSearchParams();
  const moduleId = search.get("moduleId") ?? undefined;
  const [q, setQ] = useState("");
  const [status, setStatus] = useState("");
  const [priority, setPriority] = useState("");
  const [category, setCategory] = useState("");
  const [page, setPage] = useState(0);
  const cases = useLoad(
    () =>
      api.get<Page<TestCaseSummary>>(
        `/api/v1/projects/${projectId}/test-cases${query({ moduleId, q, status, priority, category, page, size: 25 })}`,
      ),
    [projectId, moduleId, q, status, priority, category, page],
  );
  const reset =
    <T,>(fn: (v: T) => void) =>
    (v: T) => {
      setPage(0);
      fn(v);
    };

  return (
    <>
      <PageTitle
        title="Test cases"
        description="Designed test cases with their category, priority and script coverage."
      >
        {moduleId && (
          <button
            type="button"
            className="text-sm text-primary underline"
            onClick={() => setSearch({})}
          >
            Clear module filter
          </button>
        )}
      </PageTitle>
      <div className="mb-3 flex flex-wrap gap-2">
        <Input
          type="search"
          aria-label="Search test cases"
          placeholder="Search title or key…"
          value={q}
          onChange={(e) => reset(setQ)(e.target.value)}
          className="w-60"
        />
        <Select
          aria-label="Status"
          value={status}
          onChange={(e) => reset(setStatus)(e.target.value)}
        >
          <option value="">All statuses</option>
          {["DRAFT", "ACTIVE", "DEPRECATED", "ARCHIVED"].map((s) => (
            <option key={s} value={s}>
              {humanize(s)}
            </option>
          ))}
        </Select>
        <Select
          aria-label="Priority"
          value={priority}
          onChange={(e) => reset(setPriority)(e.target.value)}
        >
          <option value="">All priorities</option>
          {["P0", "P1", "P2", "P3"].map((s) => (
            <option key={s} value={s}>
              {s}
            </option>
          ))}
        </Select>
        <Select
          aria-label="Category"
          value={category}
          onChange={(e) => reset(setCategory)(e.target.value)}
        >
          <option value="">All categories</option>
          {TEST_CATEGORIES.map((c) => (
            <option key={c} value={c}>
              {humanize(c)}
            </option>
          ))}
        </Select>
      </div>
      <DataTable
        caption="Test cases"
        rows={cases.data?.items ?? null}
        loading={cases.loading}
        error={cases.error}
        rowKey={(c) => c.id}
        empty={{
          title: "No test cases",
          description:
            "Test cases are designed from explored modules once AI generation runs.",
        }}
        columns={[
          {
            key: "key",
            header: "Key",
            sortValue: (c) => c.key,
            render: (c) => <span className="font-mono text-xs">{c.key}</span>,
          },
          {
            key: "title",
            header: "Title",
            sortValue: (c) => c.title,
            render: (c) => c.title,
          },
          {
            key: "priority",
            header: "Priority",
            sortValue: (c) => c.priority,
            render: (c) => (
              <Badge tone={PRIORITY_TONE[c.priority]}>{c.priority}</Badge>
            ),
          },
          {
            key: "category",
            header: "Category",
            render: (c) => (c.category ? humanize(c.category) : "—"),
          },
          {
            key: "status",
            header: "Status",
            render: (c) => humanize(c.status),
          },
          {
            key: "scripts",
            header: "Scripts",
            sortValue: (c) => c.scriptCount,
            render: (c) => c.scriptCount,
            className: "text-right",
          },
          {
            key: "version",
            header: "Version",
            render: (c) => `v${c.currentVersion}`,
          },
          {
            key: "updated",
            header: "Updated",
            sortValue: (c) => c.updatedAt,
            render: (c) => (
              <span title={formatDateTime(c.updatedAt)}>
                {relativeTime(c.updatedAt)}
              </span>
            ),
          },
        ]}
        footer={
          cases.data && (
            <Pagination
              page={cases.data.page}
              size={cases.data.size}
              total={cases.data.total}
              onPage={setPage}
            />
          )
        }
      />
    </>
  );
}
