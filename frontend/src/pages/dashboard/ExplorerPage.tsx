import { useMemo, useState, type KeyboardEvent } from "react";
import { ChevronDown, ChevronRight, ExternalLink, Radar } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Link } from "react-router-dom";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText } from "@/components/ui/form";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { ModuleNode, ModuleTree, Page, PageSummary } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { cn } from "@/lib/utils";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query, Section, StatusBadge } from "./common";
import { DiscoveryForm, SignInPrompts } from "./DiscoveryPanel";

export function ExplorerPage() {
  return (
    <ProjectGate permission="exploration.read">
      {(p) => <Explorer projectId={p.id} />}
    </ProjectGate>
  );
}

const CHANGE_TONE = {
  UNKNOWN: "neutral",
  UNCHANGED: "neutral",
  CHANGED: "warning",
  NEW: "info",
  REMOVED: "danger",
} as const;

/** Depth-first flattening of the visible (expanded) part of the tree, for keyboard navigation. */
export function visibleNodes(
  nodes: ModuleNode[],
  expanded: ReadonlySet<string>,
  depth = 0,
): { node: ModuleNode; depth: number }[] {
  return nodes.flatMap((n) => [
    { node: n, depth },
    ...(expanded.has(n.id)
      ? visibleNodes(n.children, expanded, depth + 1)
      : []),
  ]);
}

function Explorer({ projectId }: { projectId: string }) {
  const { can } = useProject();
  const tree = useLoad(
    () => api.get<ModuleTree>(`/api/v1/projects/${projectId}/modules/tree`),
    [projectId],
  );
  const [expanded, setExpanded] = useState<Set<string>>(new Set());
  const [selected, setSelected] = useState<string | "unassigned" | null>(null);
  const [discovering, setDiscovering] = useState(false);

  const rows = useMemo(
    () => (tree.data ? visibleNodes(tree.data.modules, expanded) : []),
    [tree.data, expanded],
  );
  const byId = useMemo(() => {
    const m = new Map<string, ModuleNode>();
    const walk = (ns: ModuleNode[]) =>
      ns.forEach((n) => (m.set(n.id, n), walk(n.children)));
    if (tree.data) walk(tree.data.modules);
    return m;
  }, [tree.data]);
  const module =
    selected && selected !== "unassigned" ? byId.get(selected) : undefined;

  const toggle = (id: string) =>
    setExpanded((s) => {
      const n = new Set(s);
      if (n.has(id)) n.delete(id);
      else n.add(id);
      return n;
    });

  function onKey(e: KeyboardEvent<HTMLDivElement>, index: number) {
    const row = rows[index];
    if (!row) return;
    const focus = (i: number) =>
      document
        .querySelector<HTMLElement>(
          `[data-tree-index="${Math.max(0, Math.min(rows.length - 1, i))}"]`,
        )
        ?.focus();
    if (e.key === "ArrowDown") focus(index + 1);
    else if (e.key === "ArrowUp") focus(index - 1);
    else if (
      e.key === "ArrowRight" &&
      row.node.children.length &&
      !expanded.has(row.node.id)
    )
      toggle(row.node.id);
    else if (e.key === "ArrowLeft" && expanded.has(row.node.id))
      toggle(row.node.id);
    else if (e.key === "Enter" || e.key === " ") setSelected(row.node.id);
    else return;
    e.preventDefault();
  }

  return (
    <>
      <PageTitle
        title="Application explorer"
        description="Modules and pages discovered in the application under test."
      >
        {can("exploration.run") && (
          <Button variant="outline" size="sm" onClick={() => setDiscovering((d) => !d)} aria-expanded={discovering}>
            <Radar className="size-4" aria-hidden /> Discover application
          </Button>
        )}
      </PageTitle>
      <SignInPrompts projectId={projectId} canRun={can("exploration.run")} />
      {discovering && (
        <Section title="Discover application" className="mb-4">
          <p className="mb-3 text-sm text-muted">
            Maps pages, modules, components and APIs read-only (no AI). Results update this tree; progress appears in Live logs.
          </p>
          <DiscoveryForm
            projectId={projectId}
            onSubmitted={() => {
              setDiscovering(false);
              tree.reload();
            }}
          />
        </Section>
      )}
      {tree.error && <ErrorText>{tree.error}</ErrorText>}
      {tree.data &&
      tree.data.modules.length === 0 &&
      tree.data.unassignedPageCount === 0 ? (
        <EmptyState
          title="Nothing discovered yet"
          description="Modules and pages appear after discovery. Use Discover application above, or AI Studio."
          action={
            can("exploration.run") ? (
              <Link to="/studio" className="text-sm text-primary underline">
                Open AI Studio
              </Link>
            ) : undefined
          }
        />
      ) : (
        <div className="grid gap-4 lg:grid-cols-[minmax(0,22rem)_1fr]">
          <Section title="Modules">
            <div
              role="tree"
              aria-label="Modules"
              className="space-y-0.5 text-sm"
            >
              {rows.map(({ node, depth }, i) => (
                <div
                  key={node.id}
                  role="treeitem"
                  aria-level={depth + 1}
                  aria-expanded={
                    node.children.length ? expanded.has(node.id) : undefined
                  }
                  aria-selected={selected === node.id}
                  tabIndex={i === 0 || selected === node.id ? 0 : -1}
                  data-tree-index={i}
                  onKeyDown={(e) => onKey(e, i)}
                  onClick={() => setSelected(node.id)}
                  className={cn(
                    "flex cursor-pointer items-center gap-1 rounded px-1 py-1 focus-visible:outline-2 focus-visible:outline-primary",
                    selected === node.id
                      ? "bg-primary/10 text-primary"
                      : "hover:bg-border/50",
                  )}
                  style={{ paddingLeft: `${depth * 16 + 4}px` }}
                >
                  {node.children.length ? (
                    <button
                      type="button"
                      tabIndex={-1}
                      aria-hidden
                      onClick={(e) => {
                        e.stopPropagation();
                        toggle(node.id);
                      }}
                      className="text-muted"
                    >
                      {expanded.has(node.id) ? (
                        <ChevronDown className="size-4" />
                      ) : (
                        <ChevronRight className="size-4" />
                      )}
                    </button>
                  ) : (
                    <span className="w-4" />
                  )}
                  <span className="flex-1 truncate">{node.name}</span>
                  {node.changeStatus !== "UNKNOWN" &&
                    node.changeStatus !== "UNCHANGED" && (
                      <Badge tone={CHANGE_TONE[node.changeStatus]}>
                        {humanize(node.changeStatus)}
                      </Badge>
                    )}
                  <span
                    className="text-xs text-muted tabular-nums"
                    title="Pages / test cases / scripts"
                  >
                    {node.pageCount}/{node.testCaseCount}/{node.scriptCount}
                  </span>
                </div>
              ))}
              {tree.data && tree.data.unassignedPageCount > 0 && (
                <button
                  type="button"
                  onClick={() => setSelected("unassigned")}
                  className={cn(
                    "w-full rounded px-2 py-1 text-left text-muted hover:bg-border/50",
                    selected === "unassigned" && "bg-primary/10 text-primary",
                  )}
                >
                  Unassigned pages ({tree.data.unassignedPageCount})
                </button>
              )}
            </div>
            <p className="mt-3 text-xs text-muted">
              Counts: pages / test cases / scripts. Arrow keys navigate.
            </p>
          </Section>
          <div className="space-y-4">
            {module && (
              <ModuleDetail module={module}
                canRun={can("exploration.run")}
              />
            )}
            {selected ? (
              <PagesTable
                projectId={projectId}
                moduleId={module?.id}
                unassigned={selected === "unassigned"}
              />
            ) : (
              <EmptyState
                title="Select a module"
                description="Its pages, status and history appear here."
              />
            )}
          </div>
        </div>
      )}
    </>
  );
}

function ModuleDetail({ module,
  canRun,
}: {
  module: ModuleNode;
  canRun: boolean;
}) {
  const facts: [string, string][] = [
    ["Key", module.key],
    ["Source", humanize(module.source)],
    [
      "Last explored",
      module.lastExploredAt ? formatDateTime(module.lastExploredAt) : "never",
    ],
    [
      "Last generated",
      module.lastGeneratedAt ? formatDateTime(module.lastGeneratedAt) : "never",
    ],
    [
      "Last executed",
      module.lastExecutedAt ? formatDateTime(module.lastExecutedAt) : "never",
    ],
  ];
  return (
    <Section
      title={module.name}
      action={
        <div className="flex gap-2">
          <Badge tone={module.status === "ACTIVE" ? "success" : "neutral"}>
            {humanize(module.status)}
          </Badge>
          <Badge tone={CHANGE_TONE[module.changeStatus]}>
            Change: {humanize(module.changeStatus)}
          </Badge>
        </div>
      }
    >
      {module.description && (
        <p className="mb-3 text-sm text-muted">{module.description}</p>
      )}
      <dl className="grid grid-cols-2 gap-x-4 gap-y-1 text-sm md:grid-cols-3">
        {facts.map(([k, v]) => (
          <div key={k}>
            <dt className="text-xs text-muted">{k}</dt>
            <dd>{v}</dd>
          </div>
        ))}
        <div>
          <dt className="text-xs text-muted">Last result</dt>
          <dd>
            {module.lastExecutionStatus ? (
              <StatusBadge status={module.lastExecutionStatus} />
            ) : (
              "—"
            )}
          </dd>
        </div>
      </dl>
      <div className="mt-3 flex flex-wrap gap-1">
        {module.categories.map((c) => (
          <Badge key={c}>{humanize(c)}</Badge>
        ))}
      </div>
      <div className="mt-4 flex flex-wrap gap-3 text-sm">
        {canRun && (
          <Link
            className="text-primary underline"
            to={`/studio?module=${encodeURIComponent(module.name)}`}
          >
            Explore / generate in Studio
          </Link>
        )}
        <Link
          className="text-primary underline"
          to={`/test-cases?moduleId=${module.id}`}
        >
          Test cases ({module.testCaseCount})
        </Link>
      </div>
    </Section>
  );
}

function PagesTable({
  projectId,
  moduleId,
  unassigned,
}: {
  projectId: string;
  moduleId?: string;
  unassigned: boolean;
}) {
  const [page, setPage] = useState(0);
  const pages = useLoad(
    () =>
      api.get<Page<PageSummary>>(
        `/api/v1/projects/${projectId}/pages${query({ moduleId, unassigned: unassigned || undefined, page, size: 20 })}`,
      ),
    [projectId, moduleId, unassigned, page],
  );
  return (
    <Section title="Pages">
      <DataTable
        caption="Pages"
        rows={pages.data?.items ?? null}
        loading={pages.loading}
        error={pages.error}
        rowKey={(p) => p.id}
        empty={{
          title: "No pages",
          description: "No discovered pages belong here.",
        }}
        columns={[
          {
            key: "url",
            header: "Canonical URL",
            sortValue: (p) => p.url,
            render: (p) => (
              <a
                href={p.url}
                target="_blank"
                rel="noreferrer noopener"
                className="inline-flex items-center gap-1 break-all hover:underline"
              >
                {p.url}
                <ExternalLink
                  className="size-3 shrink-0"
                  aria-label="opens in a new tab"
                />
              </a>
            ),
          },
          { key: "title", header: "Title", render: (p) => p.title ?? "—" },
          {
            key: "seen",
            header: "Last seen",
            sortValue: (p) => p.lastSeenAt,
            render: (p) => (
              <span title={formatDateTime(p.lastSeenAt)}>
                {relativeTime(p.lastSeenAt)}
              </span>
            ),
          },
        ]}
        footer={
          pages.data && (
            <Pagination
              page={pages.data.page}
              size={pages.data.size}
              total={pages.data.total}
              onPage={setPage}
            />
          )
        }
      />
    </Section>
  );
}
