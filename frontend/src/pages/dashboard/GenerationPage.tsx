import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Modal } from "@/components/ui/dialog";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Notice,
  Textarea,
} from "@/components/ui/form";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import {
  GENERATION_AGENTS,
  SCENARIO_TYPES,
  type GenerationPolicy,
  type GenerationResult,
  type GenerationRun,
} from "@/lib/testcases";
import { TEST_CATEGORIES, type JobState, type Page } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { JobStateBadge, ProjectGate, Section, query } from "./common";
import { BasisBadge } from "./TestCaseDetail";
import { TestCaseTabs } from "./TestCasesPage";

export function GenerationPage() {
  return (
    <ProjectGate permission="generation.read">
      {(p) => <Generation projectId={p.id} />}
    </ProjectGate>
  );
}

function Generation({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const base = `/api/v1/projects/${projectId}`;
  const [runPage, setRunPage] = useState(0);
  const [review, setReview] = useState<GenerationResult | null>(null);
  const runs = useLoad(
    () =>
      api.get<Page<GenerationRun>>(
        `${base}/generation/runs${query({ page: runPage, size: 10 })}`,
      ),
    [base, runPage],
  );
  const held = useLoad(
    () =>
      api.get<Page<GenerationResult>>(
        `${base}/generation/results?status=PROPOSED&size=50`,
      ),
    [base],
  );
  const reload = () => {
    runs.reload();
    held.reload();
  };
  return (
    <>
      <PageTitle
        title="Test case generation"
        description="Evidence-based generation from exploration results, requirements and prompts. Generated cases start as drafts; nothing is invented or marked automated without evidence."
      />
      <TestCaseTabs />
      <div className="grid gap-4 xl:grid-cols-2">
        {permissions.has("generation.run") && (
          <StartRun base={base} onStarted={reload} />
        )}
        <PolicyPanel base={base} canEdit={permissions.has("project.update")} />
      </div>
      <Section
        title={`Held for approval (${held.data?.total ?? 0})`}
        className="mt-4"
      >
        <DataTable
          caption="Drafts held for approval"
          rows={held.data?.items ?? null}
          loading={held.loading}
          error={held.error}
          rowKey={(r) => r.id}
          onRowClick={setReview}
          empty={{
            title: "Nothing to review",
            description:
              "High-risk, low-confidence and near-duplicate drafts appear here when the policy holds them.",
          }}
          columns={[
            { key: "title", header: "Draft", render: (r) => r.content.title },
            {
              key: "reason",
              header: "Why held",
              render: (r) => humanize(r.reasonCode ?? ""),
            },
            {
              key: "target",
              header: "Updates",
              render: (r) => r.testCaseKey ?? "New case",
            },
            {
              key: "agent",
              header: "Proposed by",
              render: (r) => r.agent ?? "—",
            },
            {
              key: "at",
              header: "When",
              render: (r) => relativeTime(r.createdAt),
            },
          ]}
        />
      </Section>
      <Section title="Runs" className="mt-4">
        <DataTable
          caption="Generation runs"
          rows={runs.data?.items ?? null}
          loading={runs.loading}
          error={runs.error}
          rowKey={(r) => r.id}
          empty={{ title: "No generation runs yet" }}
          columns={[
            {
              key: "state",
              header: "State",
              render: (r) => <JobStateBadge state={r.state as JobState} />,
            },
            {
              key: "started",
              header: "Started",
              render: (r) => (
                <span title={formatDateTime(r.createdAt)}>
                  {relativeTime(r.createdAt)}
                </span>
              ),
            },
            {
              key: "totals",
              header: "Outcome",
              render: (r) =>
                r.totals ? (
                  <span className="text-xs">
                    {r.totals.created} created · {r.totals.updated} updated ·{" "}
                    {r.totals.unchanged} unchanged · {r.totals.duplicate}{" "}
                    duplicates · {r.totals.proposed} held · {r.totals.invalid}{" "}
                    invalid
                  </span>
                ) : (
                  "—"
                ),
            },
            {
              key: "ai",
              header: "AI",
              render: (r) =>
                r.input["useAi"] === false
                  ? "Evidence rules only"
                  : "Rules + agents",
            },
          ]}
          footer={
            runs.data && (
              <Pagination
                page={runs.data.page}
                size={runs.data.size}
                total={runs.data.total}
                onPage={setRunPage}
              />
            )
          }
        />
      </Section>
      <Modal
        open={!!review}
        title="Review generated draft"
        wide
        onClose={() => setReview(null)}
      >
        {review && (
          <ReviewPanel
            base={base}
            result={review}
            canDecide={permissions.has("script.edit")}
            onDone={() => {
              setReview(null);
              reload();
            }}
          />
        )}
      </Modal>
    </>
  );
}

function StartRun({
  base,
  onStarted,
}: {
  base: string;
  onStarted: () => void;
}) {
  const [exploration, setExploration] = useState(true);
  const [allRequirements, setAllRequirements] = useState(true);
  const [existing, setExisting] = useState(true);
  const [useAi, setUseAi] = useState(true);
  const [prompt, setPrompt] = useState("");
  const [categories, setCategories] = useState<string[]>([]);
  const [scenarios, setScenarios] = useState<string[]>([]);
  const [agents, setAgents] = useState<string[]>([]);
  const [maxCases, setMaxCases] = useState(100);
  const [started, setStarted] = useState<string | null>(null);
  const run = useAction();
  const toggle = (list: string[], set: (v: string[]) => void, v: string) =>
    set(list.includes(v) ? list.filter((x) => x !== v) : [...list, v]);

  async function submit(e: FormEvent) {
    e.preventDefault();
    const ok = await run.run(() =>
      api.post(
        `${base}/generation/runs`,
        {
          sources: {
            exploration,
            allRequirements,
            existingTestCases: existing,
            ...(prompt.trim() ? { prompt: prompt.trim() } : {}),
          },
          ...(categories.length ? { categories } : {}),
          ...(scenarios.length ? { scenarioTypes: scenarios } : {}),
          ...(agents.length ? { agents } : {}),
          useAi,
          maxCases,
        },
        { "Idempotency-Key": `gen-${Date.now()}` },
      ),
    );
    if (ok) {
      setStarted(
        "Generation started; follow it in Live Logs or the runs below.",
      );
      onStarted();
    }
  }
  const chips = (
    values: readonly string[],
    list: string[],
    set: (v: string[]) => void,
  ) => (
    <div className="flex flex-wrap gap-1">
      {values.map((v) => (
        <button
          type="button"
          key={v}
          aria-pressed={list.includes(v)}
          onClick={() => toggle(list, set, v)}
          className={`rounded-full border px-2 py-0.5 text-xs ${list.includes(v) ? "border-primary bg-primary/10" : "border-border"}`}
        >
          {humanize(v)}
        </button>
      ))}
    </div>
  );
  return (
    <Section title="Generate test cases">
      <form onSubmit={submit} className="space-y-3 text-sm">
        <div className="grid gap-1 sm:grid-cols-2">
          <Checkbox
            label="Exploration evidence"
            checked={exploration}
            onChange={(e) => setExploration(e.target.checked)}
          />
          <Checkbox
            label="Approved requirements"
            checked={allRequirements}
            onChange={(e) => setAllRequirements(e.target.checked)}
          />
          <Checkbox
            label="Avoid existing cases"
            checked={existing}
            onChange={(e) => setExisting(e.target.checked)}
          />
          <Checkbox
            label="Use AI design agents"
            checked={useAi}
            onChange={(e) => setUseAi(e.target.checked)}
          />
        </div>
        <Field
          label="Instruction (optional)"
          hint="Natural-language focus for the design agents, e.g. checkout edge cases."
        >
          <Textarea
            maxLength={8000}
            value={prompt}
            onChange={(e) => setPrompt(e.target.value)}
          />
        </Field>
        <Field label="Categories (all when none is selected)">
          {chips(TEST_CATEGORIES, categories, setCategories)}
        </Field>
        <Field label="Scenario types">
          {chips(SCENARIO_TYPES, scenarios, setScenarios)}
        </Field>
        {useAi && (
          <Field label="Design agents (chosen from the categories when none is selected)">
            {chips(GENERATION_AGENTS, agents, setAgents)}
          </Field>
        )}
        <Field label="Maximum new cases">
          <Input
            type="number"
            min={1}
            max={1000}
            value={maxCases}
            onChange={(e) => setMaxCases(Number(e.target.value))}
            className="w-32"
          />
        </Field>
        <ErrorText>{run.error}</ErrorText>
        <Notice>{started}</Notice>
        <Button type="submit" disabled={run.busy}>
          Generate
        </Button>
      </form>
    </Section>
  );
}

function PolicyPanel({ base, canEdit }: { base: string; canEdit: boolean }) {
  const policy = useLoad(
    () => api.get<GenerationPolicy>(`${base}/generation/policy`),
    [base],
  );
  const [draft, setDraft] = useState<GenerationPolicy | null>(null);
  const save = useAction();
  const p = draft ?? policy.data;
  if (!p)
    return (
      <Section title="Approval policy">
        {policy.error ? <ErrorText>{policy.error}</ErrorText> : "Loading…"}
      </Section>
    );
  const set = (k: keyof GenerationPolicy, v: boolean | number) =>
    setDraft({ ...p, [k]: v });
  return (
    <Section title="Approval policy">
      <div className="space-y-2 text-sm">
        <p className="text-muted">
          Drafts that pass evidence validation become test cases automatically
          unless a rule below holds them for review.
        </p>
        <Checkbox
          label="Accept generated drafts automatically"
          disabled={!canEdit}
          checked={p.autoAccept}
          onChange={(e) => set("autoAccept", e.target.checked)}
        />
        <Checkbox
          label="Hold high-risk and destructive scenarios"
          disabled={!canEdit}
          checked={p.approveHighRisk}
          onChange={(e) => set("approveHighRisk", e.target.checked)}
        />
        <Checkbox
          label="Hold low-confidence drafts"
          disabled={!canEdit}
          checked={p.approveLowConfidence}
          onChange={(e) => set("approveLowConfidence", e.target.checked)}
        />
        <Checkbox
          label="Hold drafts with only inferred expectations"
          disabled={!canEdit}
          checked={p.approveUnverified}
          onChange={(e) => set("approveUnverified", e.target.checked)}
        />
        <Field label="Maximum cases per run">
          <Input
            type="number"
            min={1}
            max={1000}
            disabled={!canEdit}
            value={p.maxCasesPerRun}
            onChange={(e) => set("maxCasesPerRun", Number(e.target.value))}
            className="w-32"
          />
        </Field>
        <p className="text-xs text-muted">
          Near-duplicates and changes to reviewed cases are always held.
        </p>
        <ErrorText>{save.error}</ErrorText>
        {canEdit && (
          <Button
            size="sm"
            disabled={!draft || save.busy}
            onClick={async () => {
              if (
                await save.run(() => api.put(`${base}/generation/policy`, p))
              ) {
                setDraft(null);
                policy.reload();
              }
            }}
          >
            Save policy
          </Button>
        )}
      </div>
    </Section>
  );
}

function ReviewPanel({
  base,
  result,
  canDecide,
  onDone,
}: {
  base: string;
  result: GenerationResult;
  canDecide: boolean;
  onDone: () => void;
}) {
  const [reason, setReason] = useState("");
  const act = useAction();
  const c = result.content;
  return (
    <div className="space-y-3 text-sm">
      <div className="flex flex-wrap gap-2">
        <Badge tone="warning">{humanize(result.reasonCode ?? "Held")}</Badge>
        <Badge tone="neutral">{humanize(c.category)}</Badge>
        <Badge tone="neutral">{humanize(c.subcategory)}</Badge>
        <Badge tone="neutral">Risk: {humanize(c.mutationRisk)}</Badge>
        <Badge tone="neutral">Confidence: {humanize(c.confidence)}</Badge>
        {result.testCaseKey && (
          <Badge tone="info">Updates {result.testCaseKey}</Badge>
        )}
      </div>
      <h3 className="text-base font-semibold">{c.title}</h3>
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
      <ul className="space-y-1">
        {c.expectedResults.map((e, i) => (
          <li key={i} className="flex gap-2">
            <BasisBadge basis={e.basis} /> {e.text}
          </li>
        ))}
      </ul>
      {c.assumptions.length > 0 && (
        <div>
          <p className="font-medium">Assumptions</p>
          <ul className="list-disc pl-5">
            {c.assumptions.map((a, i) => (
              <li key={i}>{a}</li>
            ))}
          </ul>
        </div>
      )}
      {canDecide ? (
        <div className="space-y-2 border-t border-border pt-3">
          <Input
            aria-label="Rejection reason"
            placeholder="Reason (for rejecting)"
            value={reason}
            onChange={(e) => setReason(e.target.value)}
          />
          <ErrorText>{act.error}</ErrorText>
          <div className="flex gap-2">
            <Button
              disabled={act.busy}
              onClick={async () =>
                (await act.run(() =>
                  api.post(`${base}/generation/results/${result.id}/approve`),
                )) && onDone()
              }
            >
              Approve
            </Button>
            <Button
              variant="outline"
              disabled={act.busy}
              onClick={async () =>
                (await act.run(() =>
                  api.post(`${base}/generation/results/${result.id}/reject`, {
                    reason,
                  }),
                )) && onDone()
              }
            >
              Reject
            </Button>
          </div>
        </div>
      ) : (
        <p className="text-muted">
          Approving generated drafts needs the script.edit permission.
        </p>
      )}
    </div>
  );
}
