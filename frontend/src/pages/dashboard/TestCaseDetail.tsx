import { useState } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { ErrorText, Input, Select, Table, Td } from "@/components/ui/form";
import { formatDateTime, humanize } from "@/lib/format";
import { api } from "@/lib/session";
import {
  TRANSITIONS,
  automationBlockers,
  changeText,
  type EvidenceBasis,
  type EvidenceItem,
  type TestCaseDetail as Detail,
  type TestCaseStatus,
  type TestCaseVersion,
  type VersionComparison,
} from "@/lib/testcases";
import type { ModuleNode } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { TestCaseEditor } from "./TestCaseEditor";

const BASIS_TONE: Record<
  EvidenceBasis,
  "success" | "info" | "warning" | "neutral"
> = {
  OBSERVED: "success",
  DOCUMENTED: "info",
  INFERRED: "warning",
  UNKNOWN: "neutral",
};

export function BasisBadge({ basis }: { basis?: EvidenceBasis }) {
  if (!basis) return null;
  return (
    <Badge tone={BASIS_TONE[basis]}>
      <span
        title={
          basis === "INFERRED" || basis === "UNKNOWN"
            ? "Assumption: never asserted"
            : "Backed by evidence"
        }
      >
        {humanize(basis)}
      </span>
    </Badge>
  );
}

const STATUS_TONE: Record<
  TestCaseStatus,
  "success" | "info" | "warning" | "neutral" | "danger"
> = {
  DRAFT: "neutral",
  VALIDATED: "info",
  READY_FOR_AUTOMATION: "info",
  AUTOMATED: "success",
  BLOCKED: "danger",
  DEPRECATED: "warning",
  ARCHIVED: "neutral",
};

export function CaseStatusBadge({ status }: { status: TestCaseStatus }) {
  return (
    <Badge tone={STATUS_TONE[status] ?? "neutral"}>{humanize(status)}</Badge>
  );
}

type Tab = "content" | "history" | "evidence";

/** A test case: content with evidence basis, lifecycle actions, history and comparison, evidence and duplicates. */
export function TestCaseDetailView({
  projectId,
  caseId,
  modules,
  canEdit,
  onChanged,
}: {
  projectId: string;
  caseId: string;
  modules: ModuleNode[];
  canEdit: boolean;
  onChanged: () => void;
}) {
  const base = `/api/v1/projects/${projectId}/test-cases/${caseId}`;
  const detail = useLoad(() => api.get<Detail>(base), [base]);
  const [tab, setTab] = useState<Tab>("content");
  const [editing, setEditing] = useState(false);
  const c = detail.data;
  if (detail.error) return <ErrorText>{detail.error}</ErrorText>;
  if (!c) return <p className="text-sm text-muted">Loading…</p>;
  const changed = () => {
    detail.reload();
    onChanged();
  };
  if (editing)
    return (
      <TestCaseEditor
        projectId={projectId}
        modules={modules}
        existing={c}
        onCancel={() => setEditing(false)}
        onSaved={() => {
          setEditing(false);
          changed();
        }}
      />
    );
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <span className="font-mono">{c.key}</span>
        <CaseStatusBadge status={c.status} />
        <Badge tone="neutral">v{c.currentVersion}</Badge>
        <Badge tone="neutral">{humanize(c.source)}</Badge>
        <BasisBadge basis={c.basis} />
        {c.modulePath && (
          <span className="text-muted">Module: {c.modulePath}</span>
        )}
        {canEdit && c.status !== "ARCHIVED" && (
          <Button
            size="sm"
            variant="outline"
            className="ml-auto"
            onClick={() => setEditing(true)}
          >
            Edit
          </Button>
        )}
      </div>
      {c.status === "BLOCKED" && c.blockedReason && (
        <p className="rounded-md bg-danger/10 p-2 text-sm">
          Blocked: {c.blockedReason}
        </p>
      )}
      {canEdit && <StatusActions base={base} detail={c} onChanged={changed} />}
      {c.similar.length > 0 && (
        <div className="rounded-md border border-warning/40 p-3 text-sm">
          <p className="mb-2 font-medium">
            Possible duplicates (review; they are never merged automatically)
          </p>
          <ul className="space-y-1">
            {c.similar.map((s) => (
              <li key={s.id} className="flex items-center gap-2">
                <span className="font-mono text-xs">{s.key}</span>
                <span>{s.title}</span>
                <span className="text-muted">
                  {Math.round(s.score * 100)}% similar
                </span>
                {canEdit && (
                  <Button
                    size="sm"
                    variant="ghost"
                    onClick={async () => {
                      await api.post(`${base}/similar/${s.id}/dismiss`);
                      changed();
                    }}
                  >
                    Not a duplicate
                  </Button>
                )}
              </li>
            ))}
          </ul>
        </div>
      )}
      <div role="tablist" className="flex gap-1 border-b border-border">
        {(["content", "history", "evidence"] as Tab[]).map((t) => (
          <button
            key={t}
            role="tab"
            type="button"
            aria-selected={tab === t}
            onClick={() => setTab(t)}
            className={`px-3 py-2 text-sm ${tab === t ? "border-b-2 border-primary font-medium" : "text-muted"}`}
          >
            {humanize(t)}
          </button>
        ))}
      </div>
      {tab === "content" && <ContentView detail={c} />}
      {tab === "history" && <History base={base} current={c.currentVersion} />}
      {tab === "evidence" && <Evidence base={base} />}
    </div>
  );
}

function StatusActions({
  base,
  detail,
  onChanged,
}: {
  base: string;
  detail: Detail;
  onChanged: () => void;
}) {
  const [target, setTarget] = useState<TestCaseStatus | "">("");
  const [reason, setReason] = useState("");
  const action = useAction();
  const next = TRANSITIONS[detail.status];
  if (!next.length) return null;
  const blockers = target === "AUTOMATED" ? automationBlockers(detail) : [];
  return (
    <div className="flex flex-wrap items-center gap-2">
      <Select
        aria-label="Change status"
        value={target}
        onChange={(e) => setTarget(e.target.value as TestCaseStatus)}
        className="w-56"
      >
        <option value="">Change status…</option>
        {next.map((s) => (
          <option key={s} value={s}>
            {humanize(s)}
          </option>
        ))}
      </Select>
      {target === "BLOCKED" && (
        <Input
          aria-label="Reason"
          placeholder="Why is it blocked?"
          value={reason}
          onChange={(e) => setReason(e.target.value)}
          className="w-64"
        />
      )}
      <Button
        size="sm"
        disabled={
          !target || action.busy || (target === "BLOCKED" && !reason.trim())
        }
        onClick={async () => {
          const ok = await action.run(() =>
            api.post(`${base}/status`, {
              status: target,
              ...(reason.trim() ? { reason: reason.trim() } : {}),
            }),
          );
          if (ok) {
            setTarget("");
            setReason("");
            onChanged();
          }
        }}
      >
        Apply
      </Button>
      {blockers.length > 0 && (
        <p className="w-full text-xs text-warning">
          Likely refused: {blockers.join("; ")}.
        </p>
      )}
      <ErrorText>{action.error}</ErrorText>
    </div>
  );
}

function ContentView({ detail }: { detail: Detail }) {
  const c = detail.content;
  const list = (items: string[]) =>
    items.length ? (
      <ul className="list-disc space-y-0.5 pl-5">
        {items.map((i, n) => (
          <li key={n}>{i}</li>
        ))}
      </ul>
    ) : (
      <span className="text-muted">—</span>
    );
  return (
    <div className="space-y-4 text-sm">
      <h3 className="text-base font-semibold">{c.title}</h3>
      {c.description && <p>{c.description}</p>}
      <dl className="grid grid-cols-2 gap-x-6 gap-y-1 md:grid-cols-4">
        {(
          [
            ["Category", humanize(c.category)],
            ["Scenario", humanize(c.subcategory)],
            ["Priority", c.priority],
            ["Severity", humanize(c.severity)],
            ["Mutation risk", humanize(c.mutationRisk)],
            ["Automation", humanize(c.automationFeasibility)],
            ["Confidence", humanize(c.confidence)],
            ["Role", c.requiredRole ?? "Any"],
          ] as const
        ).map(([k, v]) => (
          <div key={k}>
            <dt className="text-xs text-muted">{k}</dt>
            <dd>{v}</dd>
          </div>
        ))}
      </dl>
      <div>
        <h4 className="mb-1 font-medium">Preconditions</h4>
        {list(c.preconditions)}
      </div>
      <div>
        <h4 className="mb-1 font-medium">Steps</h4>
        <ol className="list-decimal space-y-1 pl-5">
          {c.steps.map((s, i) => (
            <li key={i}>
              {s.action}
              {s.expected && (
                <span className="ml-1 text-muted">
                  → {s.expected} <BasisBadge basis={s.basis} />
                </span>
              )}
            </li>
          ))}
        </ol>
      </div>
      <div>
        <h4 className="mb-1 font-medium">Expected results</h4>
        <ul className="space-y-1">
          {c.expectedResults.map((e, i) => (
            <li key={i} className="flex flex-wrap items-center gap-2">
              <BasisBadge basis={e.basis} />
              <span>{e.text}</span>
              {!e.executable && (
                <span className="text-xs text-muted">
                  (assumption, not asserted)
                </span>
              )}
            </li>
          ))}
        </ul>
      </div>
      {c.testData.length > 0 && (
        <div>
          <h4 className="mb-1 font-medium">Test data</h4>
          {list(
            c.testData.map(
              (d) =>
                `${d.name}${d.sensitive ? " (sensitive)" : ""}: ${d.description}`,
            ),
          )}
        </div>
      )}
      <div className="grid gap-4 md:grid-cols-2">
        <div>
          <h4 className="mb-1 font-medium">Assumptions</h4>
          {list(c.assumptions)}
        </div>
        <div>
          <h4 className="mb-1 font-medium">Environment restrictions</h4>
          {list(c.environmentRestrictions)}
        </div>
      </div>
      {c.tags.length > 0 && (
        <div className="flex flex-wrap gap-1">
          {c.tags.map((t) => (
            <Badge key={t} tone="neutral">
              {t}
            </Badge>
          ))}
        </div>
      )}
      <p className="text-xs text-muted">
        Created {formatDateTime(detail.createdAt)} · updated{" "}
        {formatDateTime(detail.updatedAt)} · {detail.scriptCount} linked
        script(s)
      </p>
    </div>
  );
}

function History({ base, current }: { base: string; current: number }) {
  const versions = useLoad(
    () => api.get<TestCaseVersion[]>(`${base}/versions`),
    [base],
  );
  const [from, setFrom] = useState(Math.max(1, current - 1));
  const [to, setTo] = useState(current);
  const [diff, setDiff] = useState<VersionComparison | null>(null);
  const compare = useAction();
  const numbers = (versions.data ?? []).map((v) => v.version);
  return (
    <div className="space-y-4 text-sm">
      <Table head={["Version", "Source", "Note", "Saved"]}>
        {(versions.data ?? []).map((v) => (
          <tr key={v.version}>
            <Td>v{v.version}</Td>
            <Td>{v.source ? humanize(v.source) : "—"}</Td>
            <Td>{v.changeNote ?? "—"}</Td>
            <Td>{formatDateTime(v.createdAt)}</Td>
          </tr>
        ))}
      </Table>
      {numbers.length > 1 && (
        <div className="flex flex-wrap items-center gap-2">
          <span>Compare</span>
          <Select
            aria-label="From version"
            value={from}
            onChange={(e) => setFrom(Number(e.target.value))}
            className="w-24"
          >
            {numbers.map((n) => (
              <option key={n} value={n}>
                v{n}
              </option>
            ))}
          </Select>
          <span>with</span>
          <Select
            aria-label="To version"
            value={to}
            onChange={(e) => setTo(Number(e.target.value))}
            className="w-24"
          >
            {numbers.map((n) => (
              <option key={n} value={n}>
                v{n}
              </option>
            ))}
          </Select>
          <Button
            size="sm"
            variant="outline"
            onClick={() =>
              compare.run(async () =>
                setDiff(
                  await api.get<VersionComparison>(
                    `${base}/compare?from=${from}&to=${to}`,
                  ),
                ),
              )
            }
          >
            Compare
          </Button>
        </div>
      )}
      <ErrorText>{compare.error ?? versions.error}</ErrorText>
      {diff &&
        (diff.changes.length === 0 ? (
          <p className="text-muted">No differences.</p>
        ) : (
          <Table head={["Field", `v${diff.from}`, `v${diff.to}`]}>
            {diff.changes.map((ch) => (
              <tr key={ch.field}>
                <Td className="font-medium">{ch.field}</Td>
                <Td className="whitespace-pre-wrap break-all">
                  {changeText(ch.before)}
                </Td>
                <Td className="whitespace-pre-wrap break-all">
                  {changeText(ch.after)}
                </Td>
              </tr>
            ))}
          </Table>
        ))}
    </div>
  );
}

function Evidence({ base }: { base: string }) {
  const items = useLoad(
    () => api.get<EvidenceItem[]>(`${base}/evidence`),
    [base],
  );
  if (items.error) return <ErrorText>{items.error}</ErrorText>;
  if (!items.data) return <p className="text-sm text-muted">Loading…</p>;
  if (!items.data.length)
    return (
      <p className="text-sm text-muted">
        This case cites no evidence; its expectations are documented by its
        author or are assumptions.
      </p>
    );
  return (
    <Table head={["Kind", "Evidence", "Detail"]}>
      {items.data.map((e) => (
        <tr key={`${e.kind}:${e.id}`}>
          <Td>{humanize(e.kind)}</Td>
          <Td>
            {e.missing ? (
              <span className="text-danger">No longer exists</span>
            ) : (
              (e.label ?? e.id)
            )}
            {e.artifactId && (
              <span className="ml-2 text-xs text-muted">
                artifact {e.artifactId.slice(0, 8)}
              </span>
            )}
          </Td>
          <Td className="text-muted">{e.detail ?? ""}</Td>
        </tr>
      ))}
    </Table>
  );
}
