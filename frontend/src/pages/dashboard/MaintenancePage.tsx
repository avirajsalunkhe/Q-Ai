import { useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable, Pagination } from "@/components/ui/data-table";
import {
  Checkbox,
  ErrorText,
  Input,
  Notice,
  Select,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import { formatDateTime, humanize } from "@/lib/format";
import {
  CLASSIFICATION_TONE,
  analysisLabel,
  flakyDecisions,
  flakyRate,
  isProtectedBranch,
  summarizeCounts,
  type ChangeReport,
  type ChangeReportSummary,
  type FailureAnalysis,
  type FlakyTest,
  type GitExport,
  type GitSettings,
  type LocatorRepair,
  type MaintenancePolicy,
  type Reconciliation,
} from "@/lib/maintenance";
import { api } from "@/lib/session";
import type { Page } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query, Section } from "./common";

export function MaintenancePage() {
  return (
    <ProjectGate permission="exploration.read">
      {(p) => <Maintenance projectId={p.id} />}
    </ProjectGate>
  );
}

const TABS = ["changes", "repairs", "failures", "flaky", "repository"] as const;
type Tab = (typeof TABS)[number];

function Maintenance({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const base = `/api/v1/projects/${projectId}/maintenance`;
  const [tab, setTab] = useState<Tab>("changes");
  const visible = TABS.filter((t) =>
    t === "changes"
      ? permissions.has("exploration.read")
      : t === "failures" || t === "flaky"
        ? permissions.has("execution.read")
        : permissions.has("script.read"),
  );
  return (
    <div className="space-y-4">
      <PageTitle
        title="Maintenance"
        description="Changes between explorations, locator repairs, failure analysis, flaky tests and repository health. Nothing is deleted or disabled automatically."
      />
      <div role="tablist" className="flex gap-1 border-b border-border">
        {visible.map((t) => (
          <button
            key={t}
            role="tab"
            type="button"
            aria-selected={tab === t}
            onClick={() => setTab(t)}
            className={`px-3 py-2 text-sm ${tab === t ? "border-b-2 border-primary font-medium" : "text-muted"}`}
          >
            {t === "repository" ? "Repository & Git" : humanize(t)}
          </button>
        ))}
      </div>
      {tab === "changes" && (
        <Changes base={base} canEdit={permissions.has("project.update")} />
      )}
      {tab === "repairs" && (
        <Repairs base={base} canEdit={permissions.has("script.edit")} />
      )}
      {tab === "failures" && (
        <Failures base={base} canRun={permissions.has("execution.run")} />
      )}
      {tab === "flaky" && (
        <Flaky base={base} canRun={permissions.has("execution.run")} />
      )}
      {tab === "repository" && (
        <RepositoryHealth
          base={base}
          canEdit={permissions.has("script.edit")}
          canConfigure={permissions.has("project.update")}
        />
      )}
    </div>
  );
}

// --- changes ---------------------------------------------------------------------------------------------

function Changes({ base, canEdit }: { base: string; canEdit: boolean }) {
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<string | null>(null);
  const reports = useLoad(
    () =>
      api.get<Page<ChangeReportSummary>>(
        `${base}/change-reports${query({ page, size: 20 })}`,
      ),
    [base, page],
  );
  return (
    <div className="space-y-4">
      <Policy base={base} canEdit={canEdit} />
      <Section title="Change reports">
        <DataTable
          caption="Change reports"
          rows={reports.data?.items ?? null}
          loading={reports.loading}
          error={reports.error}
          rowKey={(r) => r.id}
          selectedKey={selected}
          onRowClick={(r) => setSelected(r.id)}
          empty={{
            title: "No explorations compared yet",
            description:
              "Each completed exploration is compared with the previous one of its environment and role.",
          }}
          columns={[
            {
              key: "created",
              header: "When",
              render: (r) => formatDateTime(r.createdAt),
            },
            {
              key: "state",
              header: "Result",
              render: (r) => (
                <Badge tone={r.state === "CHANGES" ? "warning" : "neutral"}>
                  {humanize(r.state)}
                </Badge>
              ),
            },
            {
              key: "counts",
              header: "Changes",
              render: (r) => summarizeCounts(r.counts),
            },
            {
              key: "regeneration",
              header: "Scripts",
              render: (r) => (
                <span title={r.regenerationNote ?? undefined}>
                  {humanize(r.regeneration)}
                </span>
              ),
            },
            {
              key: "exploration",
              header: "Exploration",
              render: (r) => humanize(r.explorationState),
            },
          ]}
        />
        {reports.data && (
          <Pagination
            page={page}
            size={reports.data.size}
            total={reports.data.total}
            onPage={setPage}
          />
        )}
      </Section>
      {selected && <ReportDetail base={base} id={selected} />}
    </div>
  );
}

function ReportDetail({ base, id }: { base: string; id: string }) {
  const detail = useLoad(
    () => api.get<ChangeReport>(`${base}/change-reports/${id}`),
    [base, id],
  );
  return (
    <Section title="Changes in this exploration">
      <Notice>
        Missing evidence is never treated as a removal: anything not observed
        again is marked uncertain and nothing is deleted.
      </Notice>
      <DataTable
        caption="Change items"
        rows={detail.data?.items ?? null}
        loading={detail.loading}
        error={detail.error}
        rowKey={(i) => i.id}
        empty={{ title: "Nothing changed" }}
        columns={[
          {
            key: "class",
            header: "Change",
            render: (i) => (
              <Badge tone={CLASSIFICATION_TONE[i.classification]}>
                {humanize(i.classification)}
              </Badge>
            ),
          },
          { key: "summary", header: "What", render: (i) => i.summary },
          {
            key: "confidence",
            header: "Confidence",
            render: (i) =>
              `${humanize(i.confidence)}${i.verified ? " · verified" : ""}`,
          },
          {
            key: "impact",
            header: "Impacted cases",
            render: (i) =>
              i.affectsScripts
                ? i.impactedCases.length
                : "none (informational)",
          },
        ]}
      />
    </Section>
  );
}

function Policy({ base, canEdit }: { base: string; canEdit: boolean }) {
  const policy = useLoad(
    () => api.get<MaintenancePolicy>(`${base}/policy`),
    [base],
  );
  const action = useAction();
  const notify = useToast();
  if (!policy.data)
    return policy.error ? <ErrorText>{policy.error}</ErrorText> : null;
  const p = policy.data;
  const save = async (next: MaintenancePolicy) => {
    if (await action.run(() => api.put(`${base}/policy`, next))) {
      notify("success", "Maintenance policy saved");
      policy.reload();
    }
  };
  return (
    <Section title="Policy">
      <div className="flex flex-wrap gap-6 text-sm">
        <Checkbox
          label="Regenerate affected scripts automatically"
          checked={p.autoRegenerate}
          disabled={!canEdit || action.busy}
          onChange={(e) => save({ ...p, autoRegenerate: e.target.checked })}
        />
        <Checkbox
          label="Apply high-confidence locator repairs (still validated)"
          checked={p.autoPublishRepairs}
          disabled={!canEdit || action.busy}
          onChange={(e) => save({ ...p, autoPublishRepairs: e.target.checked })}
        />
        <span className="text-muted">
          Flaky after {p.flakyThreshold} flaky runs in the last {p.flakyWindow};
          restorable after {p.restoreAfterPasses} passes in a row.
        </span>
      </div>
      {action.error && <ErrorText>{action.error}</ErrorText>}
    </Section>
  );
}

// --- repairs ---------------------------------------------------------------------------------------------

function Repairs({ base, canEdit }: { base: string; canEdit: boolean }) {
  const [state, setState] = useState("PROPOSED");
  const repairs = useLoad(
    () => api.get<LocatorRepair[]>(`${base}/repairs${query({ state })}`),
    [base, state],
  );
  const action = useAction();
  const notify = useToast();
  const decide = async (r: LocatorRepair, verb: "approve" | "reject") => {
    if (await action.run(() => api.post(`${base}/repairs/${r.id}/${verb}`))) {
      notify(
        "success",
        verb === "approve"
          ? `Repair applied to ${r.testCaseKey}; publication follows validation`
          : "Repair rejected",
      );
      repairs.reload();
    }
  };
  return (
    <Section
      title="Locator repairs"
      action={
        <Select
          value={state}
          onChange={(e) => setState(e.target.value)}
          aria-label="Repair state"
        >
          {[
            "PROPOSED",
            "APPLIED",
            "PUBLISHED",
            "FAILED",
            "REJECTED",
            "SUPERSEDED",
            "",
          ].map((s) => (
            <option key={s} value={s}>
              {s ? humanize(s) : "All"}
            </option>
          ))}
        </Select>
      }
    >
      <Notice>
        A repair only moves a case's evidence to an equivalent element (same
        page, role, name and rules). Steps and expected results are never
        changed, and the original locator stays in the case history.
      </Notice>
      {action.error && <ErrorText>{action.error}</ErrorText>}
      <DataTable
        caption="Locator repairs"
        rows={repairs.data}
        loading={repairs.loading}
        error={repairs.error}
        rowKey={(r) => r.id}
        empty={{ title: "No repairs" }}
        columns={[
          { key: "case", header: "Case", render: (r) => r.testCaseKey },
          {
            key: "locators",
            header: "Locator",
            render: (r) => (
              <code className="text-xs">
                {r.originalLocator} → {r.candidateLocator}
              </code>
            ),
          },
          {
            key: "confidence",
            header: "Confidence",
            render: (r) => (
              <span title={r.checks.join("\n")}>{humanize(r.confidence)}</span>
            ),
          },
          { key: "state", header: "State", render: (r) => humanize(r.state) },
          {
            key: "actions",
            header: "",
            render: (r) =>
              canEdit && r.state === "PROPOSED" ? (
                <div className="flex gap-2">
                  <Button
                    size="sm"
                    disabled={action.busy}
                    onClick={() => decide(r, "approve")}
                  >
                    Apply
                  </Button>
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={action.busy}
                    onClick={() => decide(r, "reject")}
                  >
                    Reject
                  </Button>
                </div>
              ) : (
                (r.error ?? "")
              ),
          },
        ]}
      />
    </Section>
  );
}

// --- failures --------------------------------------------------------------------------------------------

function Failures({ base, canRun }: { base: string; canRun: boolean }) {
  const failures = useLoad(
    () => api.get<FailureAnalysis[]>(`${base}/failures`),
    [base],
  );
  const action = useAction();
  const notify = useToast();
  const review = async (
    a: FailureAnalysis,
    verdict: "CONFIRMED" | "REJECTED",
  ) => {
    if (
      await action.run(() =>
        api.post(`${base}/failures/${a.id}/review`, { review: verdict }),
      )
    )
      failures.reload();
  };
  const askAi = async (runId: string) => {
    if (await action.run(() => api.post(`${base}/failures/ai`, { runId }))) {
      notify(
        "info",
        "AI analysis queued; its conclusions are inferences until reviewed",
      );
    }
  };
  return (
    <Section title="Failure analysis">
      <Notice>
        Categories are inferences unless the platform observed them (for example
        a test that passed on retry). Confirm or reject them after looking at
        the evidence.
      </Notice>
      {action.error && <ErrorText>{action.error}</ErrorText>}
      <DataTable
        caption="Failure analyses"
        rows={failures.data}
        loading={failures.loading}
        error={failures.error}
        rowKey={(a) => a.id}
        empty={{ title: "No failures analysed" }}
        columns={[
          { key: "title", header: "Test", render: (a) => a.title },
          {
            key: "category",
            header: "Category",
            render: (a) =>
              `${humanize(a.category)} (${humanize(a.confidence)})`,
          },
          {
            key: "basis",
            header: "Status",
            render: (a) => (
              <Badge
                tone={
                  a.review === "CONFIRMED"
                    ? "success"
                    : a.basis === "SIGNAL"
                      ? "info"
                      : "neutral"
                }
              >
                {analysisLabel(a)}
              </Badge>
            ),
          },
          {
            key: "summary",
            header: "Why",
            render: (a) => (
              <span title={a.suggestedAction ?? undefined}>{a.summary}</span>
            ),
          },
          {
            key: "actions",
            header: "",
            render: (a) =>
              canRun ? (
                <div className="flex gap-2">
                  {a.review === "UNREVIEWED" && (
                    <>
                      <Button
                        size="sm"
                        variant="outline"
                        disabled={action.busy}
                        onClick={() => review(a, "CONFIRMED")}
                      >
                        Confirm
                      </Button>
                      <Button
                        size="sm"
                        variant="outline"
                        disabled={action.busy}
                        onClick={() => review(a, "REJECTED")}
                      >
                        Reject
                      </Button>
                    </>
                  )}
                  {a.source === "RULES" && (
                    <Button
                      size="sm"
                      variant="ghost"
                      disabled={action.busy}
                      onClick={() => askAi(a.runId)}
                    >
                      Ask AI
                    </Button>
                  )}
                </div>
              ) : null,
          },
        ]}
      />
    </Section>
  );
}

// --- flaky -----------------------------------------------------------------------------------------------

function Flaky({ base, canRun }: { base: string; canRun: boolean }) {
  const tests = useLoad(() => api.get<FlakyTest[]>(`${base}/flaky`), [base]);
  const action = useAction();
  const notify = useToast();
  const [reason, setReason] = useState("");
  const decide = async (
    t: FlakyTest,
    state: "QUARANTINED" | "INVESTIGATING" | "RESTORED",
  ) => {
    if (
      await action.run(() =>
        api.post(`${base}/flaky/${t.testKey}/decision`, {
          state,
          reason: reason || null,
        }),
      )
    ) {
      notify("success", `${t.title}: ${humanize(state)}`);
      tests.reload();
    }
  };
  const rerun = async (t: FlakyTest) => {
    if (
      await action.run(() =>
        api.post(`${base}/flaky/${t.testKey}/rerun`, { retries: 2 }),
      )
    ) {
      notify("info", "Controlled rerun queued (2 retries, trace on)");
    }
  };
  return (
    <Section
      title="Flaky tests"
      action={
        canRun && (
          <Input
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            placeholder="Reason (required to quarantine)"
            aria-label="Decision reason"
            className="w-72"
          />
        )
      }
    >
      <Notice>
        Quarantined tests keep running and reporting; they are only marked so
        their results don't block a gate. Nothing is disabled automatically.
      </Notice>
      {action.error && <ErrorText>{action.error}</ErrorText>}
      <DataTable
        caption="Flaky tests"
        rows={tests.data}
        loading={tests.loading}
        error={tests.error}
        rowKey={(t) => t.testKey}
        empty={{ title: "No flaky tests observed" }}
        columns={[
          { key: "title", header: "Test", render: (t) => t.title },
          { key: "state", header: "State", render: (t) => humanize(t.state) },
          {
            key: "rate",
            header: "Flaky rate",
            sortValue: (t) => flakyRate(t),
            render: (t) => `${flakyRate(t)}% of ${t.runsObserved} runs`,
          },
          {
            key: "recent",
            header: "Recent",
            render: (t) => (
              <span className="font-mono text-xs" title={t.recent.join(", ")}>
                {t.recent.map((o) => o.charAt(0)).join("")}
              </span>
            ),
          },
          {
            key: "actions",
            header: "",
            render: (t) =>
              canRun ? (
                <div className="flex flex-wrap gap-2">
                  {flakyDecisions(t.state).map((d) => (
                    <Button
                      key={d}
                      size="sm"
                      variant="outline"
                      disabled={action.busy}
                      onClick={() => decide(t, d)}
                    >
                      {d === "QUARANTINED"
                        ? "Quarantine"
                        : d === "INVESTIGATING"
                          ? "Investigate"
                          : "Restore"}
                    </Button>
                  ))}
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={action.busy}
                    onClick={() => rerun(t)}
                  >
                    Rerun
                  </Button>
                </div>
              ) : null,
          },
        ]}
      />
    </Section>
  );
}

// --- repository & git ------------------------------------------------------------------------------------

function RepositoryHealth({
  base,
  canEdit,
  canConfigure,
}: {
  base: string;
  canEdit: boolean;
  canConfigure: boolean;
}) {
  const history = useLoad(
    () => api.get<Reconciliation[]>(`${base}/reconciliations`),
    [base],
  );
  const action = useAction();
  const notify = useToast();
  const [latest, setLatest] = useState<Reconciliation | null>(null);
  const reconcile = (mode: "CHECK" | "REPAIR") =>
    action.run(async () => {
      const result = await api.post<Reconciliation>(`${base}/reconciliations`, {
        mode,
      });
      setLatest(result);
      history.reload();
      notify("info", `Repository ${humanize(result.state).toLowerCase()}`);
    });
  const shown = latest ?? history.data?.[0] ?? null;
  return (
    <div className="space-y-4">
      <Section
        title="Repository reconciliation"
        action={
          canEdit && (
            <div className="flex gap-2">
              <Button
                size="sm"
                variant="outline"
                disabled={action.busy}
                onClick={() => reconcile("CHECK")}
              >
                Check
              </Button>
              <Button
                size="sm"
                disabled={action.busy}
                onClick={() => reconcile("REPAIR")}
              >
                Repair
              </Button>
            </div>
          )
        }
      >
        <Notice>
          A repair never deletes: changed or unknown files are quarantined, the
          files are restored from the trusted version, and database differences
          are left for a person.
        </Notice>
        {action.error && <ErrorText>{action.error}</ErrorText>}
        {shown ? (
          <>
            <p className="mb-2 text-sm">
              Version {shown.publicationNumber}: {humanize(shown.state)} (
              {summarizeCounts(shown.counts)}) ·{" "}
              {formatDateTime(shown.createdAt)}
            </p>
            <DataTable
              caption="Findings"
              rows={shown.findings}
              rowKey={(f) => `${f.kind}:${f.path ?? ""}:${f.detail}`}
              empty={{ title: "No findings" }}
              columns={[
                {
                  key: "kind",
                  header: "Finding",
                  render: (f) => humanize(f.kind),
                },
                { key: "path", header: "Path", render: (f) => f.path ?? "" },
                { key: "detail", header: "Detail", render: (f) => f.detail },
                {
                  key: "action",
                  header: "Action",
                  render: (f) => humanize(f.action),
                },
              ]}
            />
          </>
        ) : (
          <p className="text-sm text-muted">Not checked yet.</p>
        )}
      </Section>
      <Git base={base} canEdit={canEdit} canConfigure={canConfigure} />
    </div>
  );
}

function Git({
  base,
  canEdit,
  canConfigure,
}: {
  base: string;
  canEdit: boolean;
  canConfigure: boolean;
}) {
  const settings = useLoad(() => api.get<GitSettings>(`${base}/git`), [base]);
  const exports = useLoad(
    () => api.get<GitExport[]>(`${base}/git/exports`),
    [base],
  );
  const action = useAction();
  const notify = useToast();
  const [branch, setBranch] = useState<string | null>(null);
  if (!settings.data)
    return settings.error ? <ErrorText>{settings.error}</ErrorText> : null;
  const s = settings.data;
  const target = branch ?? s.branch;
  const blocked = isProtectedBranch(target, s.protectedBranches);
  const save = async (enabled: boolean) => {
    if (
      await action.run(() =>
        api.put(`${base}/git`, { enabled, branch: target }),
      )
    ) {
      settings.reload();
      notify(
        "success",
        enabled ? `Git export to ${target} enabled` : "Git export disabled",
      );
    }
  };
  const exportNow = async () => {
    if (await action.run(() => api.post(`${base}/git/export`))) {
      settings.reload();
      exports.reload();
    }
  };
  return (
    <Section title="Git (local, never pushed)">
      {!s.gitAvailable && <Notice>Git is not installed on the server.</Notice>}
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <Input
          value={target}
          onChange={(e) => setBranch(e.target.value)}
          disabled={!canConfigure}
          aria-label="Branch"
          className="w-56"
        />
        {canConfigure && (
          <Button
            size="sm"
            disabled={action.busy || blocked}
            onClick={() => save(!s.enabled || branch !== null)}
          >
            {s.enabled && branch === null ? "Saved" : "Enable"}
          </Button>
        )}
        {canConfigure && s.enabled && (
          <Button
            size="sm"
            variant="outline"
            disabled={action.busy}
            onClick={() => save(false)}
          >
            Disable
          </Button>
        )}
        {canEdit && s.enabled && (
          <Button
            size="sm"
            variant="outline"
            disabled={action.busy}
            onClick={exportNow}
          >
            Commit current version
          </Button>
        )}
      </div>
      {blocked && (
        <ErrorText>{target} is protected; Q-AI never writes to it.</ErrorText>
      )}
      {s.lastError && <ErrorText>{s.lastError}</ErrorText>}
      {action.error && <ErrorText>{action.error}</ErrorText>}
      <DataTable
        caption="Git exports"
        rows={exports.data}
        loading={exports.loading}
        error={exports.error}
        rowKey={(e) => e.id}
        empty={{ title: "Nothing committed yet" }}
        columns={[
          {
            key: "version",
            header: "Version",
            render: (e) => e.publicationNumber,
          },
          { key: "state", header: "Result", render: (e) => humanize(e.state) },
          {
            key: "commit",
            header: "Commit",
            render: (e) => (e.commit ? e.commit.slice(0, 12) : ""),
          },
          {
            key: "when",
            header: "When",
            render: (e) => formatDateTime(e.createdAt),
          },
        ]}
      />
    </Section>
  );
}
