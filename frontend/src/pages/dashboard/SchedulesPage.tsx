import { useEffect, useState } from "react";
import { Plus } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Modal, useConfirm } from "@/components/ui/dialog";
import { DataTable, Pagination } from "@/components/ui/data-table";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Select,
  Textarea,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import {
  DEVICES,
  ENGINE_LABEL,
  ENGINES,
  listLabel,
  selectionFor,
  START_MODES,
  type BrowserTarget,
  type Device,
  type Engine,
  type ExecutionMode,
  type MissedPolicy,
  type ScheduleInput,
  type ScheduleKind,
  type ScheduleView,
} from "@/lib/executions";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { Environment, Page, ScheduleSummary } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query } from "./common";

export function SchedulesPage() {
  return (
    <ProjectGate permission="schedule.read">
      {(p) => <Schedules projectId={p.id} />}
    </ProjectGate>
  );
}

function Schedules({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const kinds: ScheduleKind[] = [
    ...(permissions.has("execution.run") ? (["EXECUTION"] as const) : []),
    ...(permissions.has("exploration.run") ? (["EXPLORATION"] as const) : []),
  ];
  const canManage = permissions.has("schedule.manage") && kinds.length > 0;
  const notify = useToast();
  const confirm = useConfirm();
  const action = useAction();
  const [page, setPage] = useState(0);
  const [editing, setEditing] = useState<ScheduleView | "new" | null>(null);
  const base = `/api/v1/projects/${projectId}/schedules`;
  const schedules = useLoad(
    () => api.get<Page<ScheduleSummary>>(`${base}${query({ page, size: 25 })}`),
    [projectId, page],
  );
  const open = (s: ScheduleSummary) =>
    action.run(async () =>
      setEditing(await api.get<ScheduleView>(`${base}/${s.id}`)),
    );
  const toggle = async (s: ScheduleSummary) => {
    const verb = s.enabled ? "pause" : "resume";
    if (await action.run(() => api.post(`${base}/${s.id}/${verb}`, {}))) {
      notify("success", s.enabled ? "Schedule paused" : "Schedule resumed");
      schedules.reload();
    }
  };
  const remove = async (s: ScheduleSummary) => {
    if (
      !(await confirm({
        title: `Delete schedule "${s.name}"?`,
        message: "Runs it already started are kept in the execution history.",
        confirmLabel: "Delete",
        destructive: true,
      }))
    )
      return;
    if (await action.run(() => api.del(`${base}/${s.id}`))) {
      notify("success", "Schedule deleted");
      schedules.reload();
    }
  };
  return (
    <>
      <PageTitle
        title="Schedules"
        description="Recurring (cron in a time zone, at most every 5 minutes) or one-time test runs and re-explorations. An occurrence found more than 15 minutes late is missed: run it once, or skip it."
      >
        {canManage && (
          <Button onClick={() => setEditing("new")}>
            <Plus className="size-4" aria-hidden /> New schedule
          </Button>
        )}
      </PageTitle>
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="Schedules"
        rows={schedules.data?.items ?? null}
        loading={schedules.loading}
        error={schedules.error}
        rowKey={(s) => s.id}
        onRowClick={canManage ? (s) => void open(s) : undefined}
        empty={{
          title: "No schedules",
          description: "Schedules start test runs or re-explorations.",
        }}
        columns={[
          {
            key: "name",
            header: "Name",
            sortValue: (s) => s.name,
            render: (s) => s.name,
          },
          {
            key: "kind",
            header: "Kind",
            render: (s) => (
              <Badge tone={s.kind === "EXPLORATION" ? "info" : "neutral"}>
                {s.kind === "EXPLORATION" ? "Re-exploration" : "Test run"}
              </Badge>
            ),
          },
          {
            key: "cron",
            header: "When",
            render: (s) =>
              s.cronExpression ? (
                <code className="text-xs">{s.cronExpression}</code>
              ) : (
                `Once at ${s.runAt ? formatDateTime(s.runAt) : "—"}`
              ),
          },
          { key: "tz", header: "Time zone", render: (s) => s.timezone },
          {
            key: "enabled",
            header: "Enabled",
            render: (s) => (
              <Badge tone={s.enabled ? "success" : "neutral"}>
                {s.enabled ? "Enabled" : "Paused"}
              </Badge>
            ),
          },
          {
            key: "next",
            header: "Next run",
            render: (s) => (
              <>
                {s.nextRunAt ? formatDateTime(s.nextRunAt) : "—"}
                {s.missedCount > 0 && (
                  <span className="ml-2 text-xs text-muted">
                    {s.missedCount} missed
                  </span>
                )}
              </>
            ),
          },
          {
            key: "last",
            header: "Last run",
            render: (s) => relativeTime(s.lastRunAt),
          },
          {
            key: "actions",
            header: "",
            render: (s) =>
              canManage ? (
                <div className="flex gap-1">
                  <Button
                    size="sm"
                    variant="ghost"
                    onClick={(e) => {
                      e.stopPropagation();
                      void toggle(s);
                    }}
                  >
                    {s.enabled ? "Pause" : "Resume"}
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    onClick={(e) => {
                      e.stopPropagation();
                      void remove(s);
                    }}
                  >
                    Delete
                  </Button>
                </div>
              ) : null,
          },
        ]}
        footer={
          schedules.data && (
            <Pagination
              page={schedules.data.page}
              size={schedules.data.size}
              total={schedules.data.total}
              onPage={setPage}
            />
          )
        }
      />
      <ScheduleDialog
        projectId={projectId}
        kinds={kinds}
        editing={editing}
        onClose={() => setEditing(null)}
        onSaved={() => {
          setEditing(null);
          schedules.reload();
        }}
      />
    </>
  );
}

interface Form {
  name: string;
  environmentId: string;
  kind: ScheduleKind;
  recurring: boolean;
  runAt: string;
  missedPolicy: MissedPolicy;
  url: string;
  maxPages: string;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  mode: ExecutionMode;
  list: string;
  targets: BrowserTarget[];
  retries: string;
}

/** ISO instant to the value of a datetime-local input (browser time zone), and back. */
export function toLocalInput(iso: string): string {
  const d = new Date(iso);
  return new Date(d.getTime() - d.getTimezoneOffset() * 60_000)
    .toISOString()
    .slice(0, 16);
}

export function fromLocalInput(local: string): string {
  return new Date(local).toISOString();
}

function initial(s: ScheduleView | "new" | null): Form {
  if (s && s !== "new") {
    const sel = s.selection;
    const list = sel
      ? [
          ...(sel.caseIds ?? []),
          ...(sel.scriptIds ?? []),
          ...(sel.moduleIds ?? []),
          ...(sel.categories ?? []),
          ...(sel.tags ?? []),
        ].join(", ")
      : "";
    return {
      name: s.name,
      environmentId: s.environmentId,
      kind: s.kind,
      recurring: Boolean(s.cronExpression),
      runAt: s.runAt ? toLocalInput(s.runAt) : "",
      missedPolicy: s.missedPolicy,
      url: s.exploration?.url ?? "",
      maxPages: String(s.exploration?.maxPages ?? 25),
      cronExpression: s.cronExpression ?? "0 2 * * *",
      timezone: s.timezone,
      enabled: s.enabled,
      mode: sel?.mode ?? "REGRESSION",
      list,
      targets: s.config?.browsers ?? [
        { engine: "CHROMIUM", device: "DESKTOP" },
      ],
      retries: String(s.config?.retries ?? 1),
    };
  }
  return {
    name: "",
    environmentId: "",
    kind: "EXECUTION",
    recurring: true,
    runAt: "",
    missedPolicy: "RUN_ONCE",
    url: "",
    maxPages: "25",
    cronExpression: "0 2 * * *",
    timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC",
    enabled: true,
    mode: "REGRESSION",
    list: "",
    targets: [{ engine: "CHROMIUM", device: "DESKTOP" }],
    retries: "1",
  };
}

function ScheduleDialog({
  projectId,
  kinds,
  editing,
  onClose,
  onSaved,
}: {
  projectId: string;
  kinds: ScheduleKind[];
  editing: ScheduleView | "new" | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const notify = useToast();
  const action = useAction();
  const [f, setF] = useState<Form>(() => initial(editing));
  const kindsKey = kinds.join(",");
  useEffect(() => {
    const next = initial(editing);
    const allowed = kindsKey.split(",") as ScheduleKind[];
    const first = allowed[0];
    if (editing === "new" && first && !allowed.includes(next.kind))
      next.kind = first;
    setF(next);
  }, [editing, kindsKey]);
  const envs = useLoad(
    () =>
      editing
        ? api.get<Environment[]>(`/api/v1/projects/${projectId}/environments`)
        : Promise.resolve(null),
    [projectId, editing !== null],
  );
  useEffect(() => {
    const first = envs.data?.find((e) => e.isDefault) ?? envs.data?.[0];
    if (!f.environmentId && first)
      setF((x) => ({
        ...x,
        environmentId: first.id,
        url: x.url || first.baseUrl,
      }));
  }, [envs.data, f.environmentId]);
  const set = <K extends keyof Form>(k: K, v: Form[K]) =>
    setF((x) => ({ ...x, [k]: v }));
  const has = (e: Engine, d: Device) =>
    f.targets.some((t) => t.engine === e && t.device === d);
  const label = listLabel(f.mode);
  const save = () =>
    action.run(async () => {
      const body: ScheduleInput = {
        name: f.name.trim(),
        environmentId: f.environmentId,
        kind: f.kind,
        timezone: f.timezone.trim(),
        missedPolicy: f.missedPolicy,
        enabled: f.enabled,
        ...(f.recurring
          ? { cronExpression: f.cronExpression.trim() }
          : { runAt: fromLocalInput(f.runAt) }),
        ...(f.kind === "EXECUTION"
          ? {
              selection: selectionFor(f.mode, f.list),
              config: { browsers: f.targets, retries: Number(f.retries) },
            }
          : {
              exploration: {
                environmentId: f.environmentId,
                url: f.url.trim(),
                maxPages: Number(f.maxPages),
              },
            }),
      };
      const base = `/api/v1/projects/${projectId}/schedules`;
      if (editing && editing !== "new")
        await api.put(`${base}/${editing.id}`, body);
      else await api.post(base, body);
      notify("success", "Schedule saved");
      onSaved();
    });
  return (
    <Modal
      open={editing !== null}
      title={editing === "new" ? "New schedule" : "Edit schedule"}
      onClose={onClose}
      wide
    >
      <form
        className="space-y-4"
        onSubmit={(e) => {
          e.preventDefault();
          void save();
        }}
      >
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Name">
            <Input
              value={f.name}
              onChange={(e) => set("name", e.target.value)}
              required
              maxLength={200}
            />
          </Field>
          <Field label="Environment">
            <Select
              value={f.environmentId}
              onChange={(e) => set("environmentId", e.target.value)}
              required
            >
              {(envs.data ?? []).map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name}
                </option>
              ))}
            </Select>
          </Field>
          <Field label="Kind">
            <Select
              value={f.kind}
              onChange={(e) => set("kind", e.target.value as ScheduleKind)}
              disabled={editing !== "new" && editing !== null}
            >
              {kinds.map((k) => (
                <option key={k} value={k}>
                  {k === "EXPLORATION" ? "Re-exploration" : "Test run"}
                </option>
              ))}
            </Select>
          </Field>
          <Field label="Repeats">
            <Select
              value={f.recurring ? "RECURRING" : "ONCE"}
              onChange={(e) => set("recurring", e.target.value === "RECURRING")}
            >
              <option value="RECURRING">Recurring (cron)</option>
              <option value="ONCE">Once</option>
            </Select>
          </Field>
          {f.recurring ? (
            <Field
              label="Cron"
              hint="minute hour day month weekday, e.g. 0 2 * * 1-5 (02:00 on weekdays)"
            >
              <Input
                value={f.cronExpression}
                onChange={(e) => set("cronExpression", e.target.value)}
                required
                className="font-mono"
              />
            </Field>
          ) : (
            <Field label="Run at" hint="In your browser's time zone">
              <Input
                type="datetime-local"
                value={f.runAt}
                onChange={(e) => set("runAt", e.target.value)}
                required
              />
            </Field>
          )}
          <Field label="Time zone" hint="IANA name, e.g. Europe/Berlin">
            <Input
              value={f.timezone}
              onChange={(e) => set("timezone", e.target.value)}
              required
            />
          </Field>
          <Field
            label="Missed occurrences"
            hint="Found more than 15 minutes late (e.g. the server was down)"
          >
            <Select
              value={f.missedPolicy}
              onChange={(e) =>
                set("missedPolicy", e.target.value as MissedPolicy)
              }
            >
              <option value="RUN_ONCE">Run once when noticed</option>
              <option value="SKIP">Skip</option>
            </Select>
          </Field>
        </div>
        {f.kind === "EXPLORATION" ? (
          <div className="grid gap-3 sm:grid-cols-2">
            <Field
              label="Start URL"
              hint="Must pass the project's network policy"
            >
              <Input
                type="url"
                value={f.url}
                onChange={(e) => set("url", e.target.value)}
                required
              />
            </Field>
            <Field label="Max pages">
              <Input
                type="number"
                min={1}
                max={200}
                value={f.maxPages}
                onChange={(e) => set("maxPages", e.target.value)}
              />
            </Field>
          </div>
        ) : (
          <div className="grid gap-3 sm:grid-cols-2">
            <Field label="What to run">
              <Select
                value={f.mode}
                onChange={(e) => set("mode", e.target.value as ExecutionMode)}
              >
                {START_MODES.map((m) => (
                  <option key={m} value={m}>
                    {humanize(m)}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Retries">
              <Input
                type="number"
                min={0}
                value={f.retries}
                onChange={(e) => set("retries", e.target.value)}
              />
            </Field>
          </div>
        )}
        {f.kind === "EXECUTION" && label && (
          <Field label={label}>
            <Textarea
              value={f.list}
              onChange={(e) => set("list", e.target.value)}
              rows={2}
            />
          </Field>
        )}
        {f.kind === "EXECUTION" && (
          <fieldset>
            <legend className="mb-1 text-sm font-medium">Browsers</legend>
            <div className="flex flex-wrap gap-x-4 gap-y-1">
              {ENGINES.flatMap((e) =>
                DEVICES.map((d) => (
                  <Checkbox
                    key={`${e}-${d}`}
                    label={`${ENGINE_LABEL[e]} · ${humanize(d)}`}
                    checked={has(e, d)}
                    onChange={() =>
                      set(
                        "targets",
                        has(e, d)
                          ? f.targets.filter(
                              (t) => !(t.engine === e && t.device === d),
                            )
                          : [...f.targets, { engine: e, device: d }],
                      )
                    }
                  />
                )),
              )}
            </div>
          </fieldset>
        )}
        <Checkbox
          label="Enabled (unchecked = paused)"
          checked={f.enabled}
          onChange={(e) => set("enabled", e.target.checked)}
        />
        <ErrorText>{action.error}</ErrorText>
        <div className="flex justify-end gap-2">
          <Button type="button" variant="outline" onClick={onClose}>
            Cancel
          </Button>
          <Button
            type="submit"
            disabled={
              action.busy || (f.kind === "EXECUTION" && f.targets.length === 0)
            }
          >
            Save
          </Button>
        </div>
      </form>
    </Modal>
  );
}
