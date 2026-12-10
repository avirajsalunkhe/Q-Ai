import { useEffect, useMemo, useState, type ReactNode } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Modal, useConfirm } from "@/components/ui/dialog";
import { EmptyState } from "@/components/ui/empty-state";
import { Checkbox, ErrorText, Select, Textarea } from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import {
  ACTIVE_RUN_STATES,
  buildTree,
  diagnosticsFor,
  diffLines,
  tokenize,
  type Diagnostic,
  type QuarantineEntry,
  type RepositoryPublication,
  type RepositoryTree,
  type RunState,
  type ScriptComparison,
  type ScriptFile,
  type ScriptRun,
  type TokenType,
  type TreeNode,
} from "@/lib/scripts";
import { api } from "@/lib/session";
import type { Page } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query, Section } from "./common";

export function RepositoryPage() {
  return (
    <ProjectGate permission="script.read">
      {(p) => <Repository projectId={p.id} />}
    </ProjectGate>
  );
}

type Tone = "success" | "warning" | "danger" | "neutral" | "info";

const RUN_TONE: Record<RunState, Tone> = {
  QUEUED: "info",
  BUILDING: "info",
  AUTHORING: "info",
  PUBLISHING: "info",
  PUBLISHED: "success",
  NO_CHANGES: "neutral",
  REJECTED: "warning",
  FAILED: "danger",
  CANCELLED: "neutral",
};

const TOKEN_CLASS: Record<TokenType, string> = {
  keyword: "text-info",
  string: "text-success",
  comment: "text-muted italic",
  number: "text-warning",
  type: "text-primary",
  plain: "",
};

function Repository({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const canEdit = permissions.has("script.edit");
  const base = `/api/v1/projects/${projectId}`;
  const [selected, setSelected] = useState<string | null>(null);
  const [runPage, setRunPage] = useState(0);
  const [pubPage, setPubPage] = useState(0);
  const [starting, setStarting] = useState(false);
  const tree = useLoad(
    () => api.get<RepositoryTree>(`${base}/repository/tree`),
    [base],
  );
  const runs = useLoad(
    () =>
      api.get<Page<ScriptRun>>(
        `${base}/script-runs${query({ page: runPage, size: 10 })}`,
      ),
    [base, runPage],
  );
  const publications = useLoad(
    () =>
      api.get<Page<RepositoryPublication>>(
        `${base}/repository/publications${query({ page: pubPage, size: 10 })}`,
      ),
    [base, pubPage],
  );
  const quarantine = useLoad(
    () =>
      api.get<Page<QuarantineEntry>>(
        `${base}/repository/quarantine${query({ open: true, size: 50 })}`,
      ),
    [base],
  );
  const reloadAll = () => {
    tree.reload();
    runs.reload();
    publications.reload();
    quarantine.reload();
  };

  // Follow active runs until they finish (validation and publication take seconds to minutes).
  const active = (runs.data?.items ?? []).some((r) =>
    ACTIVE_RUN_STATES.includes(r.state),
  );
  useEffect(() => {
    if (!active) return;
    const timer = setInterval(() => {
      runs.reload();
      tree.reload();
      publications.reload();
      quarantine.reload();
    }, 3000);
    return () => clearInterval(timer);
  }, [
    active,
    runs.reload,
    tree.reload,
    publications.reload,
    quarantine.reload,
  ]);

  return (
    <>
      <PageTitle
        title="Test repository"
        description="Playwright scripts generated from approved test cases. Every file is validated before it is published; each publication is versioned and can be rolled back. Tests are never run automatically."
      >
        {canEdit && (
          <Button onClick={() => setStarting(true)} disabled={active}>
            Generate scripts
          </Button>
        )}
      </PageTitle>
      <StartRunDialog
        open={starting}
        base={base}
        onClose={() => setStarting(false)}
        onStarted={() => {
          setStarting(false);
          setRunPage(0);
          runs.reload();
        }}
      />
      <div className="grid gap-4 xl:grid-cols-[minmax(16rem,22rem)_1fr]">
        <Section
          title={
            tree.data?.publicationNumber
              ? `Files · publication #${tree.data.publicationNumber}`
              : "Files"
          }
        >
          {tree.error && <ErrorText>{tree.error}</ErrorText>}
          {tree.loading && !tree.data && (
            <p className="text-sm text-muted">Loading…</p>
          )}
          {tree.data && tree.data.files.length === 0 && (
            <EmptyState
              title="Nothing published yet"
              description="Generate scripts from validated test cases; only files that pass validation are published."
            />
          )}
          {tree.data && tree.data.files.length > 0 && (
            <nav
              aria-label="Repository files"
              className="max-h-[32rem] overflow-auto text-sm"
            >
              <FileTree
                node={buildTree(tree.data.files)}
                selected={selected}
                onSelect={setSelected}
                depth={0}
              />
            </nav>
          )}
        </Section>
        <FilePanel
          base={base}
          scriptId={selected}
          canEdit={canEdit}
          latestRun={(runs.data?.items ?? []).find(
            (r) => r.kind === "VALIDATE",
          )}
          onEdited={() => {
            setRunPage(0);
            runs.reload();
          }}
        />
      </div>
      <RunsSection
        runs={runs}
        base={base}
        canEdit={canEdit}
        onPage={setRunPage}
        onChanged={reloadAll}
      />
      <PublicationsSection
        publications={publications}
        base={base}
        canEdit={canEdit}
        head={tree.data?.publicationNumber ?? 0}
        onPage={setPubPage}
        onChanged={reloadAll}
      />
      <QuarantineSection
        quarantine={quarantine}
        base={base}
        canEdit={canEdit}
        onChanged={quarantine.reload}
      />
    </>
  );
}

// --- tree -------------------------------------------------------------------------------------------------------

function FileTree({
  node,
  selected,
  onSelect,
  depth,
}: {
  node: TreeNode;
  selected: string | null;
  onSelect: (scriptId: string) => void;
  depth: number;
}) {
  return (
    <ul
      role={depth === 0 ? "tree" : "group"}
      className={depth ? "ml-3 border-l border-border pl-2" : ""}
    >
      {node.children.map((child) => (
        <TreeItem
          key={child.path}
          node={child}
          selected={selected}
          onSelect={onSelect}
          depth={depth}
        />
      ))}
    </ul>
  );
}

function TreeItem({
  node,
  selected,
  onSelect,
  depth,
}: {
  node: TreeNode;
  selected: string | null;
  onSelect: (scriptId: string) => void;
  depth: number;
}) {
  const [open, setOpen] = useState(depth < 2);
  if (node.entry) {
    const e = node.entry;
    const isSelected = selected === e.scriptId;
    return (
      <li role="treeitem" aria-selected={isSelected}>
        <button
          type="button"
          onClick={() => onSelect(e.scriptId)}
          className={`flex w-full items-center gap-2 rounded px-1.5 py-0.5 text-left font-mono text-xs hover:bg-border/60 ${isSelected ? "bg-primary/10 text-primary" : ""}`}
        >
          <span className="truncate">{node.name}</span>
          {e.caseCount > 0 && <span className="text-muted">{e.caseCount}</span>}
          {e.source === "MANUAL" && <Badge tone="info">edited</Badge>}
        </button>
      </li>
    );
  }
  return (
    <li role="treeitem" aria-expanded={open} aria-selected={false}>
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="flex w-full items-center gap-1 rounded px-1.5 py-0.5 text-left font-mono text-xs font-medium hover:bg-border/60"
      >
        <span aria-hidden className="w-3 text-muted">
          {open ? "▾" : "▸"}
        </span>
        {node.name}/
      </button>
      {open && (
        <FileTree
          node={node}
          selected={selected}
          onSelect={onSelect}
          depth={depth + 1}
        />
      )}
    </li>
  );
}

// --- file -------------------------------------------------------------------------------------------------------

function Code({
  source,
  highlight,
}: {
  source: string;
  highlight?: ReadonlySet<number>;
}) {
  const lines = useMemo(() => {
    const out: Array<Array<{ type: TokenType; text: string }>> = [[]];
    for (const t of tokenize(source)) {
      const parts = t.text.split("\n");
      parts.forEach((part, i) => {
        if (i > 0) out.push([]);
        if (part) out[out.length - 1]!.push({ type: t.type, text: part });
      });
    }
    return out;
  }, [source]);
  return (
    <pre className="max-h-[32rem] overflow-auto rounded-md border border-border bg-background p-2 text-xs leading-5">
      <code>
        {lines.map((tokens, i) => (
          <div
            key={i}
            className={`flex ${highlight?.has(i + 1) ? "bg-danger/10" : ""}`}
          >
            <span
              aria-hidden
              className="mr-3 w-8 shrink-0 select-none text-right text-muted"
            >
              {i + 1}
            </span>
            <span className="whitespace-pre">
              {tokens.map((t, j) => (
                <span key={j} className={TOKEN_CLASS[t.type]}>
                  {t.text}
                </span>
              ))}
            </span>
          </div>
        ))}
      </code>
    </pre>
  );
}

type FileTab = "source" | "compare" | "edit";

function FilePanel({
  base,
  scriptId,
  canEdit,
  latestRun,
  onEdited,
}: {
  base: string;
  scriptId: string | null;
  canEdit: boolean;
  latestRun?: ScriptRun;
  onEdited: () => void;
}) {
  const [tab, setTab] = useState<FileTab>("source");
  const file = useLoad(
    () =>
      scriptId
        ? api.get<ScriptFile>(`${base}/repository/files/${scriptId}`)
        : Promise.resolve(null),
    [base, scriptId],
  );
  useEffect(() => setTab("source"), [scriptId]);
  if (!scriptId)
    return (
      <Section title="File">
        <EmptyState
          title="Select a file"
          description="Pick a file in the tree to see its source, test cases, versions and validation results."
        />
      </Section>
    );
  const f = file.data;
  const editable = canEdit && f && f.entry.kind !== "MANIFEST";
  const own =
    latestRun && f && latestRun.targetPath === f.entry.path
      ? latestRun
      : undefined;
  return (
    <Section
      title={f ? f.entry.path : "File"}
      action={
        <div role="tablist" className="flex gap-1">
          {(
            ["source", "compare", ...(editable ? ["edit"] : [])] as FileTab[]
          ).map((t) => (
            <Button
              key={t}
              role="tab"
              aria-selected={tab === t}
              size="sm"
              variant={tab === t ? "default" : "ghost"}
              onClick={() => setTab(t)}
            >
              {humanize(t)}
            </Button>
          ))}
        </div>
      }
    >
      {file.error && <ErrorText>{file.error}</ErrorText>}
      {f && (
        <div className="space-y-3">
          <dl className="grid grid-cols-2 gap-x-4 gap-y-1 text-xs md:grid-cols-4">
            <Meta label="Kind" value={humanize(f.entry.kind)} />
            <Meta label="Version" value={`v${f.entry.currentVersion}`} />
            <Meta label="Source" value={humanize(f.entry.source)} />
            <Meta label="Updated" value={formatDateTime(f.entry.updatedAt)} />
            <Meta label="Size" value={`${f.entry.sizeBytes} bytes`} />
            <Meta
              label="SHA-256"
              value={
                <span className="font-mono" title={f.entry.contentSha256}>
                  {f.entry.contentSha256.slice(0, 12)}…
                </span>
              }
            />
          </dl>
          {f.cases.length > 0 && (
            <div>
              <h3 className="mb-1 text-xs font-semibold">
                Test cases ({f.cases.length})
              </h3>
              <ul className="space-y-0.5 text-xs">
                {f.cases.map((c) => (
                  <li key={c.testCaseId}>
                    <span className="font-mono">{c.key}</span> {c.title}{" "}
                    <Badge tone="neutral">{humanize(c.status)}</Badge>
                  </li>
                ))}
              </ul>
            </div>
          )}
          {tab === "source" && <Code source={f.content} />}
          {tab === "compare" && <Compare base={base} file={f} />}
          {tab === "edit" && editable && (
            <EditFile base={base} file={f} run={own} onSubmitted={onEdited} />
          )}
        </div>
      )}
    </Section>
  );
}

function Meta({ label, value }: { label: string; value: ReactNode }) {
  return (
    <div className="min-w-0">
      <dt className="text-muted">{label}</dt>
      <dd className="truncate">{value}</dd>
    </div>
  );
}

function Compare({ base, file }: { base: string; file: ScriptFile }) {
  const versions = file.versions
    .map((v) => v.versionNumber)
    .sort((a, b) => a - b);
  const latest = versions[versions.length - 1] ?? 1;
  const [from, setFrom] = useState(
    versions.length > 1 ? versions[versions.length - 2]! : latest,
  );
  const [to, setTo] = useState(latest);
  const cmp = useLoad(
    () =>
      api.get<ScriptComparison>(
        `${base}/repository/files/${file.entry.scriptId}/compare${query({ from, to })}`,
      ),
    [base, file.entry.scriptId, from, to],
  );
  const lines = useMemo(
    () => (cmp.data ? diffLines(cmp.data.fromContent, cmp.data.toContent) : []),
    [cmp.data],
  );
  if (versions.length < 2)
    return <p className="text-sm text-muted">Only one version exists.</p>;
  return (
    <div className="space-y-2">
      <div className="flex items-center gap-2 text-sm">
        <Select
          aria-label="From version"
          value={from}
          onChange={(e) => setFrom(Number(e.target.value))}
        >
          {versions.map((v) => (
            <option key={v} value={v}>
              v{v}
            </option>
          ))}
        </Select>
        <span aria-hidden>→</span>
        <Select
          aria-label="To version"
          value={to}
          onChange={(e) => setTo(Number(e.target.value))}
        >
          {versions.map((v) => (
            <option key={v} value={v}>
              v{v}
            </option>
          ))}
        </Select>
      </div>
      {cmp.error && <ErrorText>{cmp.error}</ErrorText>}
      <pre
        className="max-h-[32rem] overflow-auto rounded-md border border-border bg-background p-2 text-xs leading-5"
        aria-label="Line differences"
      >
        {lines.map((l, i) => (
          <div
            key={i}
            className={`flex ${l.kind === "added" ? "bg-success/10" : l.kind === "removed" ? "bg-danger/10" : ""}`}
          >
            <span
              aria-hidden
              className="w-8 shrink-0 select-none text-right text-muted"
            >
              {l.from ?? ""}
            </span>
            <span
              aria-hidden
              className="mr-2 w-8 shrink-0 select-none text-right text-muted"
            >
              {l.to ?? ""}
            </span>
            <span className="w-3 shrink-0">
              {l.kind === "added" ? "+" : l.kind === "removed" ? "−" : ""}
            </span>
            <span className="whitespace-pre">{l.text}</span>
          </div>
        ))}
      </pre>
    </div>
  );
}

function EditFile({
  base,
  file,
  run,
  onSubmitted,
}: {
  base: string;
  file: ScriptFile;
  run?: ScriptRun;
  onSubmitted: () => void;
}) {
  const [content, setContent] = useState(file.content);
  const action = useAction();
  const notify = useToast();
  useEffect(() => setContent(file.content), [file.content]);
  const own = run ? diagnosticsFor(run.diagnostics, file.entry.path) : [];
  const errorLines = new Set(
    own.filter((d) => d.severity === "ERROR" && d.line).map((d) => d.line!),
  );
  const submit = async () => {
    const ok = await action.run(() =>
      api.put<ScriptRun>(`${base}/repository/files/${file.entry.scriptId}`, {
        content,
        baseVersion: file.entry.currentVersion,
      }),
    );
    if (ok) {
      notify(
        "info",
        "Edit submitted: it is published only if it passes validation",
      );
      onSubmitted();
    }
  };
  return (
    <div className="space-y-2">
      <p className="text-xs text-muted">
        Edits go through the same validation as generated files (compiler,
        linter, policy, secret scan, traceability and test discovery). A failing
        edit is rejected and the published file stays as it is.
      </p>
      <Textarea
        aria-label={`Edit ${file.entry.path}`}
        className="min-h-80 font-mono text-xs"
        spellCheck={false}
        value={content}
        onChange={(e) => setContent(e.target.value)}
      />
      <div className="flex items-center gap-2">
        <Button
          onClick={submit}
          disabled={action.busy || content === file.content}
        >
          Validate and publish
        </Button>
        <Button
          variant="ghost"
          onClick={() => setContent(file.content)}
          disabled={content === file.content}
        >
          Discard changes
        </Button>
        {run && (
          <Badge tone={RUN_TONE[run.state]}>
            Last edit: {humanize(run.state)}
          </Badge>
        )}
      </div>
      <ErrorText>{action.error}</ErrorText>
      {own.length > 0 && (
        <>
          <Diagnostics items={own} />
          <Code
            source={run?.state === "REJECTED" ? content : file.content}
            highlight={errorLines}
          />
        </>
      )}
    </div>
  );
}

function Diagnostics({ items }: { items: readonly Diagnostic[] }) {
  if (!items.length) return null;
  return (
    <ul className="space-y-1 text-xs" aria-label="Validation diagnostics">
      {items.slice(0, 100).map((d, i) => (
        <li key={i} className="flex gap-2">
          <Badge tone={d.severity === "ERROR" ? "danger" : "warning"}>
            {d.check}
          </Badge>
          <span className="min-w-0">
            {d.path && (
              <span className="font-mono">
                {d.path}
                {d.line ? `:${d.line}` : ""}{" "}
              </span>
            )}
            {d.message}
            {d.rule && <span className="text-muted"> ({d.rule})</span>}
          </span>
        </li>
      ))}
    </ul>
  );
}

// --- runs -------------------------------------------------------------------------------------------------------

function StartRunDialog({
  open,
  base,
  onClose,
  onStarted,
}: {
  open: boolean;
  base: string;
  onClose: () => void;
  onStarted: () => void;
}) {
  const [useAi, setUseAi] = useState(false);
  const [overwrite, setOverwrite] = useState(false);
  const action = useAction();
  const start = async () => {
    const ok = await action.run(() =>
      api.post<ScriptRun>(`${base}/script-runs`, {
        useAi,
        overwriteManual: overwrite,
      }),
    );
    if (ok) onStarted();
  };
  return (
    <Modal open={open} title="Generate Playwright scripts" onClose={onClose}>
      <div className="space-y-3 text-sm">
        <p className="text-muted">
          Scripts are generated for validated test cases that are ready for
          automation and do not change data. Unchanged files are not
          republished; nothing is published unless it passes validation.
        </p>
        <Checkbox
          label="Use the script-authoring AI agent for cases without a deterministic rendering"
          checked={useAi}
          onChange={(e) => setUseAi(e.target.checked)}
        />
        <Checkbox
          label="Overwrite manually edited files"
          checked={overwrite}
          onChange={(e) => setOverwrite(e.target.checked)}
        />
        <ErrorText>{action.error}</ErrorText>
        <div className="flex justify-end gap-2">
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button onClick={start} disabled={action.busy}>
            Start
          </Button>
        </div>
      </div>
    </Modal>
  );
}

type Loaded<T> = {
  data: T | null;
  error: string | null;
  loading: boolean;
  reload: () => void;
};

function RunsSection({
  runs,
  base,
  canEdit,
  onPage,
  onChanged,
}: {
  runs: Loaded<Page<ScriptRun>>;
  base: string;
  canEdit: boolean;
  onPage: (page: number) => void;
  onChanged: () => void;
}) {
  const [open, setOpen] = useState<ScriptRun | null>(null);
  const action = useAction();
  const cancel = async (r: ScriptRun) => {
    if (await action.run(() => api.post(`${base}/script-runs/${r.id}/cancel`)))
      onChanged();
  };
  return (
    <Section title="Script runs" className="mt-4">
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="Script generation and validation runs"
        rows={runs.data?.items ?? null}
        loading={runs.loading && !runs.data}
        error={runs.error}
        rowKey={(r) => r.id}
        onRowClick={setOpen}
        empty={{
          title: "No runs yet",
          description: "Generation and edit validation runs appear here.",
        }}
        columns={[
          {
            key: "kind",
            header: "Kind",
            render: (r) =>
              r.kind === "VALIDATE"
                ? `Edit · ${r.targetPath ?? ""}`
                : "Generate",
          },
          {
            key: "state",
            header: "State",
            render: (r) => (
              <Badge tone={RUN_TONE[r.state]}>{humanize(r.state)}</Badge>
            ),
          },
          {
            key: "totals",
            header: "Result",
            render: (r) =>
              r.kind === "GENERATE"
                ? `${r.totals.rendered + r.totals.authored} tests · ${r.totals.rejected} rejected · ${r.totals.unrendered} manual`
                : `${r.checks.filter((c) => c.status === "FAILED").length} failed checks`,
          },
          {
            key: "pub",
            header: "Publication",
            render: (r) =>
              r.publicationNumber ? `#${r.publicationNumber}` : "—",
          },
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
            key: "actions",
            header: "",
            render: (r) =>
              canEdit &&
              ACTIVE_RUN_STATES.includes(r.state) &&
              r.state !== "PUBLISHING" ? (
                <Button
                  size="sm"
                  variant="ghost"
                  disabled={action.busy}
                  onClick={(e) => {
                    e.stopPropagation();
                    void cancel(r);
                  }}
                >
                  Cancel
                </Button>
              ) : null,
          },
        ]}
        footer={
          runs.data && (
            <Pagination
              page={runs.data.page}
              size={runs.data.size}
              total={runs.data.total}
              onPage={onPage}
            />
          )
        }
      />
      <Modal
        open={open !== null}
        title="Run details"
        onClose={() => setOpen(null)}
        wide
      >
        {open && <RunDetails run={open} />}
      </Modal>
    </Section>
  );
}

function RunDetails({ run }: { run: ScriptRun }) {
  const t = run.totals;
  return (
    <div className="space-y-3 text-sm">
      <p>
        <Badge tone={RUN_TONE[run.state]}>{humanize(run.state)}</Badge>{" "}
        {run.error && <span className="text-danger">{run.error}</span>}
      </p>
      {run.kind === "GENERATE" && (
        <p className="text-muted">
          {t.cases} eligible cases: {t.rendered} rendered, {t.authored}{" "}
          AI-authored, {t.rejected} rejected (quarantined), {t.unrendered} not
          automated. Files: {t.added} added, {t.updated} updated, {t.unchanged}{" "}
          unchanged, {t.removed} removed.
        </p>
      )}
      {run.checks.length > 0 && (
        <ul className="flex flex-wrap gap-2" aria-label="Validation checks">
          {run.checks.map((c) => (
            <li key={c.name}>
              <Badge
                tone={
                  c.status === "PASSED"
                    ? "success"
                    : c.status === "FAILED"
                      ? "danger"
                      : "neutral"
                }
              >
                {c.name} {c.issues ? `· ${c.issues}` : ""}
              </Badge>
            </li>
          ))}
        </ul>
      )}
      <Diagnostics items={run.diagnostics} />
    </div>
  );
}

// --- publications and quarantine ------------------------------------------------------------------------------

function PublicationsSection({
  publications,
  base,
  canEdit,
  head,
  onPage,
  onChanged,
}: {
  publications: Loaded<Page<RepositoryPublication>>;
  base: string;
  canEdit: boolean;
  head: number;
  onPage: (page: number) => void;
  onChanged: () => void;
}) {
  const confirm = useConfirm();
  const notify = useToast();
  const action = useAction();
  const rollback = async (p: RepositoryPublication) => {
    const ok = await confirm({
      title: `Roll back to publication #${p.number}?`,
      message:
        "The repository is republished with that publication's files as a new version. Nothing is deleted from history.",
      confirmLabel: "Roll back",
    });
    if (!ok) return;
    if (
      await action.run(() =>
        api.post(`${base}/repository/rollback`, {
          publicationNumber: p.number,
        }),
      )
    ) {
      notify("success", `Rolled back to publication #${p.number}`);
      onChanged();
    }
  };
  return (
    <Section title="Publications" className="mt-4">
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="Repository publications"
        rows={publications.data?.items ?? null}
        loading={publications.loading && !publications.data}
        error={publications.error}
        rowKey={(p) => p.id}
        empty={{ title: "Nothing published yet" }}
        columns={[
          {
            key: "n",
            header: "#",
            render: (p) => `#${p.number}${p.number === head ? " (live)" : ""}`,
          },
          {
            key: "kind",
            header: "Kind",
            render: (p) =>
              p.rollbackOf
                ? `${humanize(p.kind)} of #${p.rollbackOf}`
                : humanize(p.kind),
          },
          {
            key: "state",
            header: "State",
            render: (p) => (
              <Badge
                tone={
                  p.state === "COMMITTED"
                    ? "success"
                    : p.state === "ABORTED"
                      ? "danger"
                      : "info"
                }
              >
                {humanize(p.state)}
              </Badge>
            ),
          },
          {
            key: "changes",
            header: "Changes",
            render: (p) =>
              `+${p.added} ~${p.updated} −${p.removed} · ${p.fileCount} files`,
          },
          { key: "by", header: "By", render: (p) => p.createdBy ?? "—" },
          {
            key: "at",
            header: "Published",
            render: (p) => formatDateTime(p.finishedAt ?? p.createdAt),
          },
          {
            key: "actions",
            header: "",
            render: (p) =>
              canEdit && p.state === "COMMITTED" && p.number !== head ? (
                <Button
                  size="sm"
                  variant="outline"
                  disabled={action.busy}
                  onClick={() => void rollback(p)}
                >
                  Roll back
                </Button>
              ) : null,
          },
        ]}
        footer={
          publications.data && (
            <Pagination
              page={publications.data.page}
              size={publications.data.size}
              total={publications.data.total}
              onPage={onPage}
            />
          )
        }
      />
    </Section>
  );
}

function QuarantineSection({
  quarantine,
  base,
  canEdit,
  onChanged,
}: {
  quarantine: Loaded<Page<QuarantineEntry>>;
  base: string;
  canEdit: boolean;
  onChanged: () => void;
}) {
  const [open, setOpen] = useState<QuarantineEntry | null>(null);
  const action = useAction();
  const dismiss = async (q: QuarantineEntry) => {
    if (
      await action.run(() =>
        api.post(`${base}/repository/quarantine/${q.id}/dismiss`),
      )
    ) {
      setOpen(null);
      onChanged();
    }
  };
  return (
    <Section
      title={`Quarantine (${quarantine.data?.total ?? 0})`}
      className="mt-4"
    >
      <p className="mb-2 text-xs text-muted">
        Tests that failed validation after the allowed repairs. They were not
        published; their test cases stay unautomated until the scenario or
        evidence is fixed.
      </p>
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="Quarantined tests"
        rows={quarantine.data?.items ?? null}
        loading={quarantine.loading && !quarantine.data}
        error={quarantine.error}
        rowKey={(q) => q.id}
        onRowClick={setOpen}
        empty={{ title: "Nothing in quarantine" }}
        columns={[
          {
            key: "case",
            header: "Test case",
            render: (q) => q.testCaseKey ?? "—",
          },
          {
            key: "path",
            header: "File",
            render: (q) => (
              <span className="font-mono text-xs">{q.path ?? "—"}</span>
            ),
          },
          {
            key: "stage",
            header: "Failed check",
            render: (q) => <Badge tone="warning">{q.stage}</Badge>,
          },
          {
            key: "issues",
            header: "Issues",
            render: (q) => q.diagnostics.length,
          },
          {
            key: "at",
            header: "When",
            render: (q) => relativeTime(q.createdAt),
          },
        ]}
      />
      <Modal
        open={open !== null}
        title={`Quarantined: ${open?.testCaseKey ?? ""}`}
        onClose={() => setOpen(null)}
        wide
      >
        {open && (
          <div className="space-y-3">
            <Diagnostics items={open.diagnostics} />
            {open.content && <Code source={open.content} />}
            {canEdit && (
              <div className="flex justify-end">
                <Button
                  variant="outline"
                  disabled={action.busy}
                  onClick={() => void dismiss(open)}
                >
                  Dismiss
                </Button>
              </div>
            )}
          </div>
        )}
      </Modal>
    </Section>
  );
}
