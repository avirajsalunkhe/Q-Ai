import { useMemo, useState } from "react";
import { NavLink, useSearchParams } from "react-router-dom";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Modal } from "@/components/ui/dialog";
import { ErrorText, Input, Select, Table, Td } from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api, errorMessage, session } from "@/lib/session";
import {
  BASES,
  FEASIBILITIES,
  PRIORITIES,
  SCENARIO_TYPES,
  SEVERITIES,
  TEST_CASE_STATUSES,
  type BulkResult,
  type ImportPreview,
} from "@/lib/testcases";
import {
  TEST_CATEGORIES,
  type ModuleTree,
  type Page,
  type TestCaseSummary,
} from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query } from "./common";
import {
  BasisBadge,
  CaseStatusBadge,
  TestCaseDetailView,
} from "./TestCaseDetail";
import { TestCaseEditor } from "./TestCaseEditor";

export function TestCasesPage() {
  return (
    <ProjectGate permission="generation.read">
      {(p) => <TestCases projectId={p.id} />}
    </ProjectGate>
  );
}

/** Sub-navigation of the Test Cases section. */
export function TestCaseTabs() {
  const tabs = [
    ["/test-cases", "Cases"],
    ["/test-cases/generation", "Generation"],
    ["/test-cases/requirements", "Requirements"],
    ["/test-cases/coverage", "Coverage & traceability"],
  ] as const;
  return (
    <nav
      aria-label="Test cases"
      className="mb-4 flex flex-wrap gap-1 border-b border-border"
    >
      {tabs.map(([to, label]) => (
        <NavLink
          key={to}
          to={to}
          end
          className={({ isActive }) =>
            `px-3 py-2 text-sm ${isActive ? "border-b-2 border-primary font-medium" : "text-muted hover:text-foreground"}`
          }
        >
          {label}
        </NavLink>
      ))}
    </nav>
  );
}

const PRIORITY_TONE = {
  P0: "danger",
  P1: "warning",
  P2: "info",
  P3: "neutral",
} as const;

interface Filters {
  q: string;
  status: string;
  priority: string;
  category: string;
  subcategory: string;
  severity: string;
  basis: string;
  source: string;
  automation: string;
  tag: string;
}

const NO_FILTERS: Filters = {
  q: "",
  status: "",
  priority: "",
  category: "",
  subcategory: "",
  severity: "",
  basis: "",
  source: "",
  automation: "",
  tag: "",
};

function TestCases({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const canEdit = permissions.has("generation.run");
  const notify = useToast();
  const [search, setSearch] = useSearchParams();
  const moduleId = search.get("moduleId") ?? "";
  const openId = search.get("case");
  const [filters, setFilters] = useState<Filters>(NO_FILTERS);
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [creating, setCreating] = useState(false);
  const [importing, setImporting] = useState(false);
  const base = `/api/v1/projects/${projectId}/test-cases`;
  const params = { moduleId, ...filters };
  const cases = useLoad(
    () =>
      api.get<Page<TestCaseSummary>>(
        `${base}${query({ ...params, page, size: 25 })}`,
      ),
    [base, JSON.stringify(params), page],
  );
  const tree = useLoad(
    () => api.get<ModuleTree>(`/api/v1/projects/${projectId}/modules/tree`),
    [projectId],
  );
  const counts = useLoad(
    () => api.get<Record<string, number>>(`${base}/modules`),
    [base],
  );
  const modules = useMemo(
    () => (tree.data?.modules ?? []).filter((m) => m.status !== "REMOVED"),
    [tree.data],
  );
  const set = (key: keyof Filters) => (value: string) => {
    setPage(0);
    setSelected(new Set());
    setFilters((f) => ({ ...f, [key]: value }));
  };
  const reload = () => {
    cases.reload();
    counts.reload();
  };
  const openCase = (id: string | null) => {
    const next = new URLSearchParams(search);
    if (id) next.set("case", id);
    else next.delete("case");
    setSearch(next);
  };
  const rows = cases.data?.items ?? [];
  const allSelected = rows.length > 0 && rows.every((r) => selected.has(r.id));

  async function exportAs(format: "csv" | "xlsx" | "json") {
    try {
      const ids = selected.size ? [...selected].join(",") : undefined;
      const blob = await session.download(
        `${base}/export${query({ format, ...params, ids })}`,
      );
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `test-cases.${format}`;
      a.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      notify("error", `Export failed: ${errorMessage(e)}`);
    }
  }

  const filterSelect = (
    key: keyof Filters,
    label: string,
    values: readonly string[],
    all: string,
  ) => (
    <Select
      aria-label={label}
      value={filters[key]}
      onChange={(e) => set(key)(e.target.value)}
      className="w-auto"
    >
      <option value="">{all}</option>
      {values.map((v) => (
        <option key={v} value={v}>
          {v.length <= 3 ? v : humanize(v)}
        </option>
      ))}
    </Select>
  );

  return (
    <>
      <PageTitle
        title="Test cases"
        description="Structured, versioned test cases with their evidence basis, lifecycle and automation status."
      >
        <div className="flex flex-wrap gap-2">
          {canEdit && (
            <>
              <Button size="sm" onClick={() => setCreating(true)}>
                New test case
              </Button>
              <Button
                size="sm"
                variant="outline"
                onClick={() => setImporting(true)}
              >
                Import
              </Button>
            </>
          )}
          <Select
            aria-label="Export"
            value=""
            onChange={(e) =>
              e.target.value &&
              void exportAs(e.target.value as "csv" | "xlsx" | "json")
            }
            className="h-8 w-auto text-xs"
          >
            <option value="">
              {selected.size ? `Export ${selected.size} selected…` : "Export…"}
            </option>
            <option value="xlsx">Excel (.xlsx)</option>
            <option value="csv">CSV</option>
            <option value="json">JSON</option>
          </Select>
        </div>
      </PageTitle>
      <TestCaseTabs />
      <div className="mb-3 flex flex-wrap gap-2">
        <Input
          type="search"
          aria-label="Search test cases"
          placeholder="Search title or key…"
          value={filters.q}
          onChange={(e) => set("q")(e.target.value)}
          className="w-56"
        />
        <Select
          aria-label="Module"
          value={moduleId}
          onChange={(e) => {
            setPage(0);
            const next = new URLSearchParams(search);
            if (e.target.value) next.set("moduleId", e.target.value);
            else next.delete("moduleId");
            setSearch(next);
          }}
          className="w-auto"
        >
          <option value="">All modules</option>
          {modules.map((m) => (
            <option key={m.id} value={m.id}>
              {m.name} ({counts.data?.[m.id] ?? 0})
            </option>
          ))}
        </Select>
        {filterSelect("status", "Status", TEST_CASE_STATUSES, "All statuses")}
        {filterSelect(
          "category",
          "Category",
          TEST_CATEGORIES,
          "All categories",
        )}
        {filterSelect(
          "subcategory",
          "Scenario",
          SCENARIO_TYPES,
          "All scenarios",
        )}
        {filterSelect("priority", "Priority", PRIORITIES, "All priorities")}
        {filterSelect("severity", "Severity", SEVERITIES, "All severities")}
        {filterSelect("basis", "Evidence basis", BASES, "Any basis")}
        {filterSelect(
          "source",
          "Source",
          ["GENERATED", "MANUAL", "IMPORTED"],
          "All sources",
        )}
        {filterSelect(
          "automation",
          "Automation",
          FEASIBILITIES,
          "Any automation",
        )}
        <Input
          aria-label="Tag"
          placeholder="Tag"
          value={filters.tag}
          onChange={(e) => set("tag")(e.target.value)}
          className="w-32"
        />
      </div>
      {canEdit && selected.size > 0 && (
        <BulkBar
          base={base}
          ids={[...selected]}
          modules={modules}
          onDone={() => {
            setSelected(new Set());
            reload();
          }}
        />
      )}
      <DataTable
        caption="Test cases"
        rows={cases.data?.items ?? null}
        loading={cases.loading}
        error={cases.error}
        rowKey={(c) => c.id}
        onRowClick={(c) => openCase(c.id)}
        selectedKey={openId}
        empty={{
          title: "No test cases",
          description:
            "Generate test cases from exploration evidence and requirements, create them manually or import a file.",
        }}
        columns={[
          ...(canEdit
            ? [
                {
                  key: "select",
                  header: "",
                  render: (c: TestCaseSummary) => (
                    <input
                      type="checkbox"
                      className="size-4"
                      aria-label={`Select ${c.key}`}
                      checked={selected.has(c.id)}
                      onClick={(e) => e.stopPropagation()}
                      onChange={(e) =>
                        setSelected((s) => {
                          const next = new Set(s);
                          if (e.target.checked) next.add(c.id);
                          else next.delete(c.id);
                          return next;
                        })
                      }
                    />
                  ),
                },
              ]
            : []),
          {
            key: "key",
            header: "Key",
            sortValue: (c) => c.key,
            render: (c) => (
              <span className="whitespace-nowrap font-mono text-xs">
                {c.key}
              </span>
            ),
          },
          {
            key: "title",
            header: "Title",
            sortValue: (c) => c.title,
            render: (c) => (
              <div>
                <div>{c.title}</div>
                {c.modulePath && (
                  <div className="text-xs text-muted">{c.modulePath}</div>
                )}
              </div>
            ),
          },
          {
            key: "category",
            header: "Category",
            render: (c) => (
              <span className="text-xs">
                {c.category ? humanize(c.category) : "—"}
                {c.subcategory && (
                  <span className="block text-muted">
                    {humanize(c.subcategory)}
                  </span>
                )}
              </span>
            ),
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
            key: "basis",
            header: "Basis",
            render: (c) => <BasisBadge basis={c.basis} />,
          },
          {
            key: "status",
            header: "Status",
            render: (c) => <CaseStatusBadge status={c.status} />,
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
            <div className="flex items-center justify-between gap-2">
              {canEdit && rows.length > 0 && (
                <label className="flex items-center gap-2 px-2 text-xs">
                  <input
                    type="checkbox"
                    className="size-4"
                    checked={allSelected}
                    onChange={(e) =>
                      setSelected(
                        e.target.checked
                          ? new Set(rows.map((r) => r.id))
                          : new Set(),
                      )
                    }
                  />
                  Select page
                </label>
              )}
              <Pagination
                page={cases.data.page}
                size={cases.data.size}
                total={cases.data.total}
                onPage={setPage}
              />
            </div>
          )
        }
      />
      <Modal
        open={!!openId}
        title="Test case"
        wide
        onClose={() => openCase(null)}
      >
        {openId && (
          <TestCaseDetailView
            projectId={projectId}
            caseId={openId}
            modules={modules}
            canEdit={canEdit}
            onChanged={reload}
          />
        )}
      </Modal>
      <Modal
        open={creating}
        title="New test case"
        wide
        onClose={() => setCreating(false)}
      >
        <TestCaseEditor
          projectId={projectId}
          modules={modules}
          defaultModuleId={moduleId || undefined}
          onCancel={() => setCreating(false)}
          onSaved={(saved) => {
            setCreating(false);
            reload();
            openCase(saved.id);
          }}
        />
      </Modal>
      <Modal
        open={importing}
        title="Import test cases"
        wide
        onClose={() => setImporting(false)}
      >
        <ImportPanel
          base={base}
          onApplied={() => {
            setImporting(false);
            reload();
          }}
        />
      </Modal>
    </>
  );
}

function BulkBar({
  base,
  ids,
  modules,
  onDone,
}: {
  base: string;
  ids: string[];
  modules: { id: string; name: string }[];
  onDone: () => void;
}) {
  const [action, setAction] = useState("SET_STATUS");
  const [value, setValue] = useState("");
  const [reason, setReason] = useState("");
  const [result, setResult] = useState<BulkResult | null>(null);
  const run = useAction();
  const values: Record<string, readonly string[]> = {
    SET_STATUS: TEST_CASE_STATUSES,
    SET_PRIORITY: PRIORITIES,
  };
  async function apply() {
    const body: Record<string, unknown> = { ids, action };
    if (action === "SET_STATUS")
      Object.assign(body, {
        status: value,
        ...(reason.trim() ? { reason: reason.trim() } : {}),
      });
    if (action === "SET_PRIORITY") body["priority"] = value;
    if (action === "ADD_TAGS" || action === "REMOVE_TAGS")
      body["tags"] = value
        .split(/[;,]/)
        .map((t) => t.trim())
        .filter(Boolean);
    if (action === "MOVE_MODULE") body["moduleId"] = value || null;
    let res: BulkResult | null = null;
    const ok = await run.run(async () => {
      res = await api.post<BulkResult>(`${base}/bulk`, body);
    });
    if (ok && res) {
      setResult(res);
      if ((res as BulkResult).failed === 0) onDone();
    }
  }
  return (
    <div
      className="mb-3 space-y-2 rounded-md border border-border bg-card p-3 text-sm"
      aria-label="Bulk actions"
    >
      <div className="flex flex-wrap items-center gap-2">
        <span className="font-medium">{ids.length} selected</span>
        <Select
          aria-label="Bulk action"
          value={action}
          onChange={(e) => {
            setAction(e.target.value);
            setValue("");
            setResult(null);
          }}
          className="w-auto"
        >
          <option value="SET_STATUS">Set status</option>
          <option value="SET_PRIORITY">Set priority</option>
          <option value="ADD_TAGS">Add tags</option>
          <option value="REMOVE_TAGS">Remove tags</option>
          <option value="MOVE_MODULE">Move to module</option>
        </Select>
        {values[action] && (
          <Select
            aria-label="Value"
            value={value}
            onChange={(e) => setValue(e.target.value)}
            className="w-auto"
          >
            <option value="">Choose…</option>
            {values[action]!.map((v) => (
              <option key={v} value={v}>
                {v.length <= 3 ? v : humanize(v)}
              </option>
            ))}
          </Select>
        )}
        {(action === "ADD_TAGS" || action === "REMOVE_TAGS") && (
          <Input
            aria-label="Tags"
            placeholder="tag1; tag2"
            value={value}
            onChange={(e) => setValue(e.target.value)}
            className="w-48"
          />
        )}
        {action === "MOVE_MODULE" && (
          <Select
            aria-label="Module"
            value={value}
            onChange={(e) => setValue(e.target.value)}
            className="w-auto"
          >
            <option value="">No module</option>
            {modules.map((m) => (
              <option key={m.id} value={m.id}>
                {m.name}
              </option>
            ))}
          </Select>
        )}
        {action === "SET_STATUS" && value === "BLOCKED" && (
          <Input
            aria-label="Reason"
            placeholder="Reason"
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            className="w-48"
          />
        )}
        <Button
          size="sm"
          disabled={run.busy || (action !== "MOVE_MODULE" && !value)}
          onClick={apply}
        >
          Apply
        </Button>
      </div>
      <ErrorText>{run.error}</ErrorText>
      {result && result.failed > 0 && (
        <div>
          <p>
            {result.succeeded} updated, {result.failed} not changed:
          </p>
          <ul className="list-disc pl-5 text-xs">
            {result.results
              .filter((r) => !r.ok)
              .slice(0, 20)
              .map((r) => (
                <li key={r.id}>{r.message ?? r.code}</li>
              ))}
          </ul>
        </div>
      )}
    </div>
  );
}

function ImportPanel({
  base,
  onApplied,
}: {
  base: string;
  onApplied: () => void;
}) {
  const [file, setFile] = useState<File | null>(null);
  const [preview, setPreview] = useState<ImportPreview | null>(null);
  const run = useAction();
  async function send(dryRun: boolean) {
    if (!file) return;
    let res: ImportPreview | null = null;
    const ok = await run.run(async () => {
      res = await session.upload<ImportPreview>(
        `${base}/import${query({ dryRun, fileName: file.name })}`,
        file,
      );
    });
    if (!ok || !res) return;
    setPreview(res);
    if ((res as ImportPreview).applied) onApplied();
  }
  const errors = preview?.summary["ERROR"] ?? 0;
  return (
    <div className="space-y-3 text-sm">
      <p className="text-muted">
        Import an Excel, CSV or JSON file in the export format (at most 5 MB and
        2000 rows). Rows with a key update that case as a new version; rows
        without a key create a case unless the same scenario already exists.
        Nothing is written until you apply a preview without errors.
      </p>
      <input
        type="file"
        accept=".xlsx,.csv,.json"
        aria-label="File"
        onChange={(e) => {
          setFile(e.target.files?.[0] ?? null);
          setPreview(null);
        }}
      />
      <div className="flex gap-2">
        <Button
          size="sm"
          variant="outline"
          disabled={!file || run.busy}
          onClick={() => send(true)}
        >
          Preview
        </Button>
        <Button
          size="sm"
          disabled={!preview || errors > 0 || run.busy}
          onClick={() => send(false)}
        >
          Apply import
        </Button>
      </div>
      <ErrorText>{run.error}</ErrorText>
      {preview && (
        <>
          <div className="flex flex-wrap gap-2">
            {Object.entries(preview.summary).map(([k, v]) => (
              <Badge
                key={k}
                tone={k === "ERROR" && v > 0 ? "danger" : "neutral"}
              >
                {humanize(k)}: {v}
              </Badge>
            ))}
          </div>
          {errors > 0 && (
            <p className="text-danger">
              Fix the rows with errors; the import is applied only when every
              row is valid.
            </p>
          )}
          <Table head={["Row", "Action", "Key", "Title", "Details"]}>
            {preview.rows
              .filter((r) => r.action !== "UNCHANGED")
              .slice(0, 200)
              .map((r) => (
                <tr key={r.row}>
                  <Td>{r.row}</Td>
                  <Td>{humanize(r.action)}</Td>
                  <Td className="font-mono text-xs">{r.key ?? "—"}</Td>
                  <Td>{r.title ?? ""}</Td>
                  <Td className="text-xs">
                    {r.errors.join("; ")}
                    {r.changes.length > 0 &&
                      `Changes: ${r.changes.map((c) => c.field).join(", ")}`}
                  </Td>
                </tr>
              ))}
          </Table>
        </>
      )}
    </div>
  );
}
