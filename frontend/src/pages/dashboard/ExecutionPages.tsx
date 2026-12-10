import { useEffect, useState } from "react";
import { Download, Play, RotateCcw, Square } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import {
  BarList,
  Legend,
  RESULT_LEGEND,
  resultSegments,
  StackedBar,
  StatTile,
  TrendColumns,
} from "@/components/charts";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Modal, useConfirm } from "@/components/ui/dialog";
import { DataTable, Pagination } from "@/components/ui/data-table";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Notice,
  Select,
  Textarea,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import {
  chartCounts,
  DEVICES,
  ENGINE_LABEL,
  ENGINES,
  formatBytes,
  isActive,
  listLabel,
  OUTCOMES,
  passRate,
  RUN_STATES,
  selectionFor,
  START_MODES,
  type ArtifactMode,
  type ArtifactView,
  type BrowserTarget,
  type Device,
  type Engine,
  type ExecutionConfig,
  type ExecutionMode,
  type ExecutionPreview,
  type ExecutionRequest,
  type ExecutionRunState,
  type ExecutionSummary,
  type RunView,
  type ShardState,
  type TestDetail,
  type TestView,
  type TrendPoint,
} from "@/lib/executions";
import {
  formatDateTime,
  formatDuration,
  humanize,
  relativeTime,
} from "@/lib/format";
import { api, errorMessage, session } from "@/lib/session";
import type { Environment, Page } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { LogView } from "./LogView";
import { ProjectGate, query, Section, StatusBadge } from "./common";

type Tone = "success" | "warning" | "danger" | "neutral" | "info";

const RUN_TONES: Record<ExecutionRunState | ShardState, Tone> = {
  QUEUED: "info",
  PREPARING: "info",
  RUNNING: "info",
  CANCELLING: "warning",
  CANCELLED: "neutral",
  COMPLETED: "success",
  PARTIALLY_COMPLETED: "warning",
  FAILED: "danger",
};

export function RunStateBadge({
  state,
}: {
  state: ExecutionRunState | ShardState;
}) {
  return <Badge tone={RUN_TONES[state] ?? "neutral"}>{humanize(state)}</Badge>;
}

function base(projectId: string) {
  return `/api/v1/projects/${projectId}/executions`;
}

async function saveDownload(path: string, fileName: string) {
  const blob = await session.download(path);
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = fileName;
  a.click();
  URL.revokeObjectURL(url);
}

/** Reloads every few seconds while `active` (runs report progress through the backend, not the page). */
function usePolling(active: boolean, reload: () => void, ms = 3000) {
  useEffect(() => {
    if (!active) return;
    const t = setInterval(reload, ms);
    return () => clearInterval(t);
  }, [active, reload, ms]);
}

// --- Test execution -------------------------------------------------------------------------------------------

/** Test Execution: start runs from the published repository and follow them live. */
export function ExecutionPage() {
  return (
    <ProjectGate permission="execution.read">
      {(p) => <Execution projectId={p.id} />}
    </ProjectGate>
  );
}

function Execution({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const canRun = permissions.has("execution.run");
  const [dialog, setDialog] = useState(false);
  const [runId, setRunId] = useState<string | null>(null);
  const [page, setPage] = useState(0);
  const runs = useLoad(
    () =>
      api.get<Page<RunView>>(`${base(projectId)}${query({ page, size: 15 })}`),
    [projectId, page],
  );
  usePolling(
    (runs.data?.items ?? []).some((r) => isActive(r.state)),
    runs.reload,
    5000,
  );
  return (
    <>
      <PageTitle
        title="Test execution"
        description="Runs execute the published repository in real browsers, isolated per run, within the administrator's limits."
      >
        {canRun && (
          <Button onClick={() => setDialog(true)}>
            <Play className="size-4" aria-hidden /> New run
          </Button>
        )}
      </PageTitle>
      <div className="space-y-4">
        <RunsTable
          runs={runs.data?.items ?? null}
          loading={runs.loading}
          error={runs.error}
          selected={runId}
          onSelect={setRunId}
          footer={
            runs.data && (
              <Pagination
                page={runs.data.page}
                size={runs.data.size}
                total={runs.data.total}
                onPage={setPage}
              />
            )
          }
        />
        {runId && (
          <RunDetail
            key={runId}
            projectId={projectId}
            runId={runId}
            canRun={canRun}
            onStarted={(id) => {
              runs.reload();
              setRunId(id);
            }}
            onChanged={runs.reload}
          />
        )}
      </div>
      <RunDialog
        open={dialog}
        projectId={projectId}
        onClose={() => setDialog(false)}
        onStarted={(run) => {
          setDialog(false);
          runs.reload();
          setRunId(run.id);
        }}
      />
    </>
  );
}

function RunsTable({
  runs,
  loading,
  error,
  selected,
  onSelect,
  footer,
}: {
  runs: readonly RunView[] | null;
  loading: boolean;
  error: string | null;
  selected: string | null;
  onSelect: (id: string) => void;
  footer?: React.ReactNode;
}) {
  return (
    <DataTable
      caption="Execution runs"
      rows={runs}
      loading={loading}
      error={error}
      rowKey={(r) => r.id}
      selectedKey={selected ?? undefined}
      onRowClick={(r) => onSelect(r.id)}
      empty={{
        title: "No runs yet",
        description:
          "Start a run from the published repository, a schedule or a CI pipeline.",
      }}
      columns={[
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
          key: "state",
          header: "State",
          render: (r) => <RunStateBadge state={r.state} />,
        },
        {
          key: "mode",
          header: "Selection",
          render: (r) => (
            <span>
              {humanize(r.mode)}
              <span className="ml-1 text-xs text-muted">
                · {humanize(r.trigger)}
              </span>
            </span>
          ),
        },
        {
          key: "env",
          header: "Environment",
          render: (r) => r.environmentName ?? r.environmentId.slice(0, 8),
        },
        {
          key: "results",
          header: "Final outcomes",
          render: (r) =>
            r.counts.selected === 0 ? (
              <span className="text-xs text-muted">no tests yet</span>
            ) : (
              <div className="w-44">
                <StackedBar
                  label="Run outcomes"
                  segments={resultSegments(chartCounts(r.counts))}
                />
              </div>
            ),
        },
        {
          key: "pass",
          header: "Pass rate",
          className: "text-right",
          sortValue: (r) => passRate(r.counts) ?? -1,
          render: (r) => {
            const rate = passRate(r.counts);
            return rate === null ? "—" : `${rate}%`;
          },
        },
        {
          key: "dur",
          header: "Duration",
          render: (r) =>
            r.durationMs !== undefined ? formatDuration(r.durationMs) : "—",
        },
      ]}
      footer={footer}
    />
  );
}

// --- run dialog -----------------------------------------------------------------------------------------------

interface DialogState {
  environmentId: string;
  mode: ExecutionMode;
  list: string;
  targets: BrowserTarget[];
  workers: string;
  shards: string;
  retries: string;
  testTimeoutSec: string;
  runTimeoutMinutes: string;
  screenshots: ArtifactMode;
  video: ArtifactMode;
  trace: ArtifactMode;
  stopAfter: string;
  role: string;
  includeMutations: boolean;
  testDataProfile: string;
}

const INITIAL: DialogState = {
  environmentId: "",
  mode: "PROJECT",
  list: "",
  targets: [{ engine: "CHROMIUM", device: "DESKTOP" }],
  workers: "2",
  shards: "1",
  retries: "1",
  testTimeoutSec: "30",
  runTimeoutMinutes: "60",
  screenshots: "ON_FAILURE",
  video: "OFF",
  trace: "ON_FAILURE",
  stopAfter: "",
  role: "",
  includeMutations: false,
  testDataProfile: "",
};

function toRequest(s: DialogState): ExecutionRequest {
  const num = (v: string) => (v.trim() === "" ? undefined : Number(v));
  const stop = num(s.stopAfter);
  const config: ExecutionConfig = {
    browsers: s.targets,
    workers: num(s.workers),
    shards: num(s.shards),
    retries: num(s.retries),
    testTimeoutMs:
      num(s.testTimeoutSec) === undefined
        ? undefined
        : Number(s.testTimeoutSec) * 1000,
    runTimeoutMinutes: num(s.runTimeoutMinutes),
    screenshots: s.screenshots,
    video: s.video,
    trace: s.trace,
    failureBehavior: stop === undefined ? "CONTINUE" : "STOP_AFTER_FAILURES",
    maxFailures: stop,
    role: s.role.trim() || undefined,
    includeMutations: s.includeMutations,
    testDataProfile: s.testDataProfile.trim() || undefined,
  };
  return {
    environmentId: s.environmentId,
    selection: selectionFor(s.mode, s.list),
    config,
  };
}

function RunDialog({
  open,
  projectId,
  onClose,
  onStarted,
}: {
  open: boolean;
  projectId: string;
  onClose: () => void;
  onStarted: (run: RunView) => void;
}) {
  const [s, setS] = useState<DialogState>(INITIAL);
  const [preview, setPreview] = useState<ExecutionPreview | null>(null);
  const action = useAction();
  const envs = useLoad(
    () =>
      open
        ? api.get<Environment[]>(`/api/v1/projects/${projectId}/environments`)
        : Promise.resolve(null),
    [projectId, open],
  );
  useEffect(() => {
    const list = envs.data ?? [];
    if (!s.environmentId && list.length > 0) {
      const env = list.find((e) => e.isDefault) ?? list[0];
      if (env) setS((x) => ({ ...x, environmentId: env.id }));
    }
  }, [envs.data, s.environmentId]);
  const set = <K extends keyof DialogState>(k: K, v: DialogState[K]) => {
    setPreview(null);
    setS((x) => ({ ...x, [k]: v }));
  };
  const has = (e: Engine, d: Device) =>
    s.targets.some((t) => t.engine === e && t.device === d);
  const toggle = (e: Engine, d: Device) =>
    set(
      "targets",
      has(e, d)
        ? s.targets.filter((t) => !(t.engine === e && t.device === d))
        : [...s.targets, { engine: e, device: d }],
    );
  const label = listLabel(s.mode);
  const valid =
    s.environmentId !== "" &&
    s.targets.length > 0 &&
    (label === null || s.list.trim() !== "");

  const doPreview = () =>
    action.run(async () =>
      setPreview(
        await api.post<ExecutionPreview>(
          `${base(projectId)}/preview`,
          toRequest(s),
        ),
      ),
    );
  const start = () =>
    action.run(async () => {
      const run = await api.post<RunView>(base(projectId), toRequest(s), {
        "Idempotency-Key": crypto.randomUUID(),
      });
      setPreview(null);
      onStarted(run);
    });

  return (
    <Modal open={open} title="New test run" onClose={onClose} wide>
      <form
        className="space-y-4"
        onSubmit={(e) => {
          e.preventDefault();
          void start();
        }}
      >
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Environment">
            <Select
              value={s.environmentId}
              onChange={(e) => set("environmentId", e.target.value)}
              required
            >
              {(envs.data ?? []).map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name} ({humanize(e.kind)})
                </option>
              ))}
            </Select>
          </Field>
          <Field label="What to run">
            <Select
              value={s.mode}
              onChange={(e) => set("mode", e.target.value as ExecutionMode)}
            >
              {START_MODES.map((m) => (
                <option key={m} value={m}>
                  {humanize(m)}
                </option>
              ))}
            </Select>
          </Field>
        </div>
        {label && (
          <Field label={label} hint="Separate values with commas or spaces.">
            <Textarea
              value={s.list}
              onChange={(e) => set("list", e.target.value)}
              rows={2}
            />
          </Field>
        )}
        <fieldset className="space-y-2">
          <legend className="text-sm font-medium">Browsers and devices</legend>
          <div className="overflow-x-auto">
            <table className="text-sm">
              <thead>
                <tr>
                  <th className="pr-4 text-left font-normal text-muted">
                    Engine
                  </th>
                  {DEVICES.map((d) => (
                    <th key={d} className="px-3 font-normal text-muted">
                      {humanize(d)}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {ENGINES.map((e) => (
                  <tr key={e}>
                    <td className="pr-4">{ENGINE_LABEL[e]}</td>
                    {DEVICES.map((d) => (
                      <td key={d} className="px-3 text-center">
                        <input
                          type="checkbox"
                          className="size-4"
                          aria-label={`${ENGINE_LABEL[e]} ${humanize(d)}`}
                          checked={has(e, d)}
                          onChange={() => toggle(e, d)}
                        />
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="text-xs text-muted">
            Mobile and tablet use device emulation. WebKit approximates Safari's
            engine; it is not Safari. Chrome and Edge need the branded browser
            installed on the worker and are reported unavailable otherwise.
          </p>
        </fieldset>
        <div className="grid gap-3 sm:grid-cols-4">
          <Field label="Workers per shard">
            <Input
              type="number"
              min={1}
              value={s.workers}
              onChange={(e) => set("workers", e.target.value)}
            />
          </Field>
          <Field label="Shards">
            <Input
              type="number"
              min={1}
              value={s.shards}
              onChange={(e) => set("shards", e.target.value)}
            />
          </Field>
          <Field label="Retries">
            <Input
              type="number"
              min={0}
              value={s.retries}
              onChange={(e) => set("retries", e.target.value)}
            />
          </Field>
          <Field label="Stop after N failures" hint="Blank = run everything">
            <Input
              type="number"
              min={1}
              value={s.stopAfter}
              onChange={(e) => set("stopAfter", e.target.value)}
            />
          </Field>
          <Field label="Test timeout (s)">
            <Input
              type="number"
              min={1}
              value={s.testTimeoutSec}
              onChange={(e) => set("testTimeoutSec", e.target.value)}
            />
          </Field>
          <Field label="Run timeout (min)">
            <Input
              type="number"
              min={1}
              value={s.runTimeoutMinutes}
              onChange={(e) => set("runTimeoutMinutes", e.target.value)}
            />
          </Field>
          {(["screenshots", "video", "trace"] as const).map((k) => (
            <Field key={k} label={humanize(k)}>
              <Select
                value={s[k]}
                onChange={(e) => set(k, e.target.value as ArtifactMode)}
              >
                {(["ON_FAILURE", "ON", "OFF"] as const).map((m) => (
                  <option key={m} value={m}>
                    {humanize(m)}
                  </option>
                ))}
              </Select>
            </Field>
          ))}
        </div>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Only tests of role" hint="Optional application role">
            <Input
              value={s.role}
              onChange={(e) => set("role", e.target.value)}
            />
          </Field>
          <Field
            label="Test data profile"
            hint="Required when create/update/delete scenarios run"
          >
            <Input
              value={s.testDataProfile}
              onChange={(e) => set("testDataProfile", e.target.value)}
            />
          </Field>
        </div>
        <Checkbox
          label="Include create/update/delete scenarios (only in environments approved for mutation testing; they run one at a time)"
          checked={s.includeMutations}
          onChange={(e) => set("includeMutations", e.target.checked)}
        />
        {preview && <PreviewPanel preview={preview} />}
        <ErrorText>{action.error}</ErrorText>
        <div className="flex justify-end gap-2">
          <Button
            type="button"
            variant="outline"
            disabled={!valid || action.busy}
            onClick={() => void doPreview()}
          >
            Preview
          </Button>
          <Button type="submit" disabled={!valid || action.busy}>
            <Play className="size-4" aria-hidden /> Start run
          </Button>
        </div>
      </form>
    </Modal>
  );
}

function PreviewPanel({ preview }: { preview: ExecutionPreview }) {
  return (
    <div className="space-y-2 rounded-md border border-border p-3 text-sm">
      <p>
        Publication <strong>#{preview.publicationNumber}</strong> ·{" "}
        <strong>{preview.files.length}</strong> spec file
        {preview.files.length === 1 ? "" : "s"} ·{" "}
        <strong>{preview.cases}</strong> mapped test case
        {preview.cases === 1 ? "" : "s"}
        {preview.serialTags.length > 0 &&
          ` · ${preview.serialTags.length} run one at a time (mutations)`}
      </p>
      {preview.files.length > 0 && (
        <ul className="max-h-32 overflow-y-auto font-mono text-xs text-muted">
          {preview.files.map((f) => (
            <li key={f}>{f}</li>
          ))}
        </ul>
      )}
      {preview.roles.length > 0 && (
        <p className="text-xs">
          Signs in as: {preview.roles.join(", ")}
          {preview.rolesWithoutProfile.length > 0 &&
            ` (no auth profile: ${preview.rolesWithoutProfile.join(", ")}; their tests will not run)`}
        </p>
      )}
      {preview.blockedTests > 0 && (
        <Notice>
          {preview.blockedTests} test(s) will not run:{" "}
          {preview.blocked.join("; ")}
        </Notice>
      )}
      {preview.files.length === 0 && (
        <Notice>Nothing in the published repository matches.</Notice>
      )}
    </div>
  );
}

// --- run detail -----------------------------------------------------------------------------------------------

function RunDetail({
  projectId,
  runId,
  canRun,
  onStarted,
  onChanged,
}: {
  projectId: string;
  runId: string;
  canRun: boolean;
  onStarted: (runId: string) => void;
  onChanged: () => void;
}) {
  const notify = useToast();
  const confirm = useConfirm();
  const action = useAction();
  const [shardLog, setShardLog] = useState<string | null>(null);
  const run = useLoad(
    () => api.get<RunView>(`${base(projectId)}/${runId}`),
    [projectId, runId],
  );
  const summary = useLoad(
    () => api.get<ExecutionSummary>(`${base(projectId)}/${runId}/summary`),
    [projectId, runId],
  );
  const active = run.data ? isActive(run.data.state) : false;
  usePolling(active, run.reload);
  usePolling(active, summary.reload, 6000);
  // Pick up the final summary and report once the run ends.
  useEffect(() => {
    if (run.data && !active) summary.reload();
  }, [active, run.data?.reportState, summary.reload]);

  if (run.error) return <ErrorText>{run.error}</ErrorText>;
  if (!run.data) return <p className="text-sm text-muted">Loading run…</p>;
  const r = run.data;
  const c = r.counts;
  const rate = passRate(c);
  const shardJob = shardLog ?? r.shards?.find((s) => s.jobId)?.jobId ?? null;

  const cancel = async () => {
    if (
      !(await confirm({
        title: "Cancel this run?",
        message:
          "No new tests start. Running tests get a short grace period, then their browsers are stopped; results so far are kept.",
        confirmLabel: "Cancel run",
        destructive: true,
      }))
    )
      return;
    if (
      await action.run(() => api.post(`${base(projectId)}/${runId}/cancel`))
    ) {
      notify("info", "Cancelling the run");
      run.reload();
      onChanged();
    }
  };
  const rerun = () =>
    action.run(async () => {
      const started = await api.post<RunView>(
        `${base(projectId)}/${runId}/rerun-failed`,
      );
      notify("success", "Re-running the failed tests");
      onStarted(started.id);
    });
  const report = () =>
    saveDownload(
      `${base(projectId)}/${runId}/report.zip`,
      `playwright-report-${runId.slice(0, 8)}.zip`,
    ).catch((e: unknown) =>
      notify("error", `Download failed: ${errorMessage(e)}`),
    );

  return (
    <div className="space-y-4">
      <Section
        title={`Run ${r.id.slice(0, 8)} · publication #${r.publicationNumber}`}
        action={
          <div className="flex items-center gap-2">
            <RunStateBadge state={r.state} />
            {canRun && active && r.state !== "CANCELLING" && (
              <Button
                size="sm"
                variant="outline"
                onClick={() => void cancel()}
                disabled={action.busy}
              >
                <Square className="size-3.5" aria-hidden /> Cancel
              </Button>
            )}
            {canRun && !active && c.failed + c.timedOut + c.interrupted > 0 && (
              <Button
                size="sm"
                variant="outline"
                onClick={() => void rerun()}
                disabled={action.busy}
              >
                <RotateCcw className="size-3.5" aria-hidden /> Re-run failed
              </Button>
            )}
            {r.reportState === "READY" && (
              <Button size="sm" variant="outline" onClick={() => void report()}>
                <Download className="size-3.5" aria-hidden /> HTML report
              </Button>
            )}
          </div>
        }
      >
        <ErrorText>{action.error}</ErrorText>
        <div className="grid gap-3 sm:grid-cols-3 lg:grid-cols-6">
          <StatTile label="Selected" value={c.selected} />
          <StatTile
            label="Pass rate"
            value={rate === null ? "—" : `${rate}%`}
            detail="flaky counts as passed"
          />
          <StatTile
            label="Failed"
            value={c.failed + c.timedOut + c.interrupted}
          />
          <StatTile label="Flaky" value={c.flaky} detail="passed on retry" />
          <StatTile
            label="Retries"
            value={c.retries}
            detail="extra attempts, not outcomes"
          />
          <StatTile
            label="Duration"
            value={
              r.durationMs !== undefined ? formatDuration(r.durationMs) : "—"
            }
            detail={`${humanize(r.trigger)} · ${r.environmentName ?? ""}`}
          />
        </div>
        {c.selected > 0 && (
          <div className="mt-3 space-y-1">
            <StackedBar
              label="Final outcomes"
              segments={resultSegments(chartCounts(c))}
            />
            <Legend items={RESULT_LEGEND} />
          </div>
        )}
        {r.error && (
          <p className="mt-2 text-sm text-danger" role="alert">
            {r.error}
          </p>
        )}
        {r.blocked && r.blocked.length > 0 && (
          <Notice>Not run: {r.blocked.join("; ")}</Notice>
        )}
        {r.reportState === "FAILED" && (
          <Notice>
            The merged HTML report could not be produced; test results and
            artifacts are unaffected.
          </Notice>
        )}
        <dl className="mt-3 grid gap-x-6 gap-y-1 text-xs text-muted sm:grid-cols-3">
          <div>
            <dt className="inline">Isolation: </dt>
            <dd className="inline">{humanize(r.isolation ?? "PROCESS")}</dd>
          </div>
          <div>
            <dt className="inline">Workers × shards: </dt>
            <dd className="inline">
              {r.config.workers ?? "—"} × {r.config.shards ?? 1}
            </dd>
          </div>
          <div>
            <dt className="inline">Requested by: </dt>
            <dd className="inline">{r.requestedBy ?? "—"}</dd>
          </div>
        </dl>
      </Section>

      <div className="grid gap-4 lg:grid-cols-2">
        <Section title="Browsers">
          {(r.browsers ?? []).length === 0 ? (
            <p className="text-sm text-muted">
              Browsers are checked by the worker before tests start.
            </p>
          ) : (
            <ul className="space-y-1 text-sm">
              {(r.browsers ?? []).map((b) => (
                <li key={b.project} className="flex items-center gap-2">
                  <Badge tone={b.available ? "success" : "danger"}>
                    {b.available ? "Ready" : "Unavailable"}
                  </Badge>
                  <span>
                    {ENGINE_LABEL[b.engine]} · {humanize(b.device)}
                  </span>
                  <span className="text-xs text-muted">
                    {b.version ?? b.reason ?? ""}
                  </span>
                </li>
              ))}
            </ul>
          )}
          {summary.data && summary.data.browsers.length > 0 && (
            <div className="mt-3">
              <GroupBars
                caption="Failed tests by browser"
                groups={summary.data.browsers}
              />
            </div>
          )}
        </Section>
        <Section title="Shards">
          <DataTable
            caption="Shards"
            rows={r.shards ?? []}
            rowKey={(s) => String(s.index)}
            selectedKey={
              r.shards?.find((s) => s.jobId === shardJob)?.index.toString() ??
              undefined
            }
            onRowClick={(s) => s.jobId && setShardLog(s.jobId)}
            empty={{ title: "No shards", description: "" }}
            columns={[
              {
                key: "i",
                header: "Shard",
                render: (s) => `${s.index + 1}/${s.total}`,
              },
              {
                key: "state",
                header: "State",
                render: (s) => <RunStateBadge state={s.state} />,
              },
              { key: "tests", header: "Tests", render: (s) => s.tests ?? "—" },
              {
                key: "attempt",
                header: "Attempt",
                render: (s) => s.attempt,
              },
              {
                key: "hb",
                header: "Heartbeat",
                render: (s) =>
                  s.heartbeatAt ? relativeTime(s.heartbeatAt) : "—",
              },
              {
                key: "err",
                header: "Note",
                render: (s) => (
                  <span className="text-xs text-muted">{s.error ?? ""}</span>
                ),
              },
            ]}
          />
        </Section>
      </div>

      {summary.data &&
        (summary.data.modules.length > 0 ||
          summary.data.categories.length > 0) && (
          <div className="grid gap-4 lg:grid-cols-2">
            <Section title="Failures by module">
              <GroupBars
                caption="Failed tests by module"
                groups={summary.data.modules}
              />
            </Section>
            <Section title="Failures by category">
              <GroupBars
                caption="Failed tests by category"
                groups={summary.data.categories}
              />
            </Section>
          </div>
        )}

      <TestsSection projectId={projectId} run={r} />

      {shardJob && (
        <Section title={`Live log · shard job ${shardJob.slice(0, 8)}`}>
          <LogView
            key={shardJob}
            projectId={projectId}
            jobId={shardJob}
            compact
          />
        </Section>
      )}
    </div>
  );
}

function GroupBars({
  caption,
  groups,
}: {
  caption: string;
  groups: ExecutionSummary["browsers"];
}) {
  return (
    <BarList
      caption={caption}
      items={groups.slice(0, 12).map((g) => ({
        key: g.key,
        label: g.label ?? g.key,
        value: g.counts.failed + g.counts.timedOut + g.counts.interrupted,
      }))}
    />
  );
}

function TestsSection({ projectId, run }: { projectId: string; run: RunView }) {
  const [outcome, setOutcome] = useState("");
  const [q, setQ] = useState("");
  const [page, setPage] = useState(0);
  const [testId, setTestId] = useState<string | null>(null);
  const tests = useLoad(
    () =>
      api.get<Page<TestView>>(
        `${base(projectId)}/${run.id}/tests${query({ outcome, q, page, size: 25 })}`,
      ),
    [projectId, run.id, outcome, q, page, run.updatedAt],
  );
  return (
    <Section
      title="Tests"
      action={
        <div className="flex gap-2">
          <Input
            aria-label="Search tests"
            placeholder="Search title or path"
            value={q}
            onChange={(e) => {
              setPage(0);
              setQ(e.target.value);
            }}
            className="w-56"
          />
          <Select
            aria-label="Outcome"
            value={outcome}
            onChange={(e) => {
              setPage(0);
              setOutcome(e.target.value);
            }}
          >
            <option value="">All outcomes</option>
            {OUTCOMES.map((o) => (
              <option key={o} value={o}>
                {humanize(o)}
              </option>
            ))}
          </Select>
        </div>
      }
    >
      <DataTable
        caption="Tests of the run"
        rows={tests.data?.items ?? null}
        loading={tests.loading}
        error={tests.error}
        rowKey={(t) => t.id}
        onRowClick={(t) => setTestId(t.id)}
        empty={{
          title: "No tests",
          description: "Tests appear once the worker has listed them.",
        }}
        columns={[
          {
            key: "outcome",
            header: "Outcome",
            render: (t) => <StatusBadge status={t.outcome} />,
          },
          {
            key: "title",
            header: "Test",
            render: (t) => (
              <div>
                <div className="font-medium">{t.title}</div>
                <div className="font-mono text-xs text-muted">{t.path}</div>
              </div>
            ),
          },
          {
            key: "project",
            header: "Browser",
            render: (t) => (
              <span className="text-xs">
                {t.engine ? ENGINE_LABEL[t.engine] : t.project}
                {t.device ? ` · ${humanize(t.device)}` : ""}
              </span>
            ),
          },
          {
            key: "attempts",
            header: "Attempts",
            className: "text-right",
            render: (t) => t.attempts,
          },
          {
            key: "dur",
            header: "Duration",
            sortValue: (t) => t.durationMs ?? 0,
            render: (t) =>
              t.durationMs !== undefined ? formatDuration(t.durationMs) : "—",
          },
        ]}
        footer={
          tests.data && (
            <Pagination
              page={tests.data.page}
              size={tests.data.size}
              total={tests.data.total}
              onPage={setPage}
            />
          )
        }
      />
      <TestDialog
        projectId={projectId}
        runId={run.id}
        testId={testId}
        onClose={() => setTestId(null)}
      />
    </Section>
  );
}

function TestDialog({
  projectId,
  runId,
  testId,
  onClose,
}: {
  projectId: string;
  runId: string;
  testId: string | null;
  onClose: () => void;
}) {
  const notify = useToast();
  const detail = useLoad(
    () =>
      testId
        ? api.get<TestDetail>(`${base(projectId)}/${runId}/tests/${testId}`)
        : Promise.resolve(null),
    [projectId, runId, testId],
  );
  const download = (a: ArtifactView) =>
    saveDownload(
      `${base(projectId)}/${runId}/artifacts/${a.id}`,
      a.name.split("/").pop() ?? a.name,
    ).catch((e: unknown) =>
      notify("error", `Download failed: ${errorMessage(e)}`),
    );
  const d = detail.data;
  return (
    <Modal
      open={testId !== null}
      title={d ? d.test.title : "Test"}
      onClose={onClose}
      wide
    >
      {detail.error && <ErrorText>{detail.error}</ErrorText>}
      {!d ? (
        <p className="text-sm text-muted">Loading…</p>
      ) : (
        <div className="space-y-4 text-sm">
          <p className="flex flex-wrap items-center gap-2">
            <StatusBadge status={d.test.outcome} />
            <span className="font-mono text-xs">{d.test.path}</span>
            <span className="text-xs text-muted">
              {d.test.project}
              {d.test.testCaseKey ? ` · ${d.test.testCaseKey}` : ""}
            </span>
          </p>
          {d.attempts.length === 0 && (
            <p className="text-muted">This test did not run.</p>
          )}
          <ol className="space-y-3">
            {d.attempts.map((a) => (
              <li key={a.id} className="rounded-md border border-border p-3">
                <div className="flex items-center gap-2">
                  <span className="font-medium">
                    {a.retry === 0 ? "First attempt" : `Retry ${a.retry}`}
                  </span>
                  <StatusBadge status={a.status} />
                  <span className="text-xs text-muted">
                    {a.durationMs !== undefined
                      ? formatDuration(a.durationMs)
                      : ""}
                  </span>
                </div>
                {a.error && (
                  <pre className="mt-2 max-h-48 overflow-auto whitespace-pre-wrap rounded bg-background p-2 text-xs">
                    {a.error.message}
                    {a.error.location ? `\n  at ${a.error.location}` : ""}
                  </pre>
                )}
                {(a.artifacts ?? []).length > 0 && (
                  <ul className="mt-2 flex flex-wrap gap-2">
                    {(a.artifacts ?? []).map((x) => (
                      <li key={x.id}>
                        <Button
                          size="sm"
                          variant="outline"
                          onClick={() => void download(x)}
                        >
                          <Download className="size-3.5" aria-hidden />
                          {humanize(x.kind)} · {formatBytes(x.sizeBytes)}
                        </Button>
                      </li>
                    ))}
                  </ul>
                )}
              </li>
            ))}
          </ol>
          <p className="text-xs text-muted">
            Traces open in Playwright's trace viewer (npx playwright
            show-trace). Artifacts expire with the project's retention.
          </p>
        </div>
      )}
    </Modal>
  );
}

// --- history ----------------------------------------------------------------------------------------------------

/** Execution History: every run with outcome trends (final outcomes; retries shown separately). */
export function HistoryPage() {
  return (
    <ProjectGate permission="execution.read">
      {(p) => <History projectId={p.id} />}
    </ProjectGate>
  );
}

function History({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const [state, setState] = useState("");
  const [page, setPage] = useState(0);
  const [runId, setRunId] = useState<string | null>(null);
  const runs = useLoad(
    () =>
      api.get<Page<RunView>>(
        `${base(projectId)}${query({ state, page, size: 20 })}`,
      ),
    [projectId, state, page],
  );
  const trends = useLoad(
    () =>
      api.get<TrendPoint[]>(`${base(projectId)}/trends${query({ limit: 30 })}`),
    [projectId],
  );
  const points = trends.data ?? [];
  const retries = points.reduce((a, p) => a + p.counts.retries, 0);
  return (
    <>
      <PageTitle title="Execution history">
        <Select
          aria-label="Run state"
          value={state}
          onChange={(e) => {
            setPage(0);
            setState(e.target.value);
          }}
        >
          <option value="">All states</option>
          {RUN_STATES.map((s) => (
            <option key={s} value={s}>
              {humanize(s)}
            </option>
          ))}
        </Select>
      </PageTitle>
      <div className="space-y-4">
        <Section title="Final outcomes of the last runs">
          {trends.error && <ErrorText>{trends.error}</ErrorText>}
          {points.length === 0 ? (
            <p className="text-sm text-muted">No finished runs yet.</p>
          ) : (
            <>
              <TrendColumns
                days={points.map((p) => ({
                  date: `${formatDateTime(p.createdAt)}`,
                  passed: p.counts.passed,
                  failed:
                    p.counts.failed + p.counts.timedOut + p.counts.interrupted,
                  skipped: p.counts.skipped + p.counts.notRun,
                  flaky: p.counts.flaky,
                  otherResults: 0,
                  jobsCreated: 0,
                  jobsFailed: 0,
                  totalTokens: 0,
                  estimatedCostUsd: 0,
                }))}
              />
              <p className="mt-2 text-xs text-muted">
                One column per run, oldest first. {retries} retr
                {retries === 1 ? "y" : "ies"} in these runs are not counted as
                outcomes.
              </p>
            </>
          )}
        </Section>
        <RunsTable
          runs={runs.data?.items ?? null}
          loading={runs.loading}
          error={runs.error}
          selected={runId}
          onSelect={setRunId}
          footer={
            runs.data && (
              <Pagination
                page={runs.data.page}
                size={runs.data.size}
                total={runs.data.total}
                onPage={setPage}
              />
            )
          }
        />
        {runId && (
          <RunDetail
            key={runId}
            projectId={projectId}
            runId={runId}
            canRun={permissions.has("execution.run")}
            onStarted={(id) => {
              runs.reload();
              setRunId(id);
            }}
            onChanged={runs.reload}
          />
        )}
      </div>
    </>
  );
}

